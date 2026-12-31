/**
 * 用隔离 Firefox 和合成响应验证版本冲突、网络中断、回执核对以及撤权后的可见范围。
 * 浏览器不访问真实服务。这里只保存请求的业务编号，数据库唯一性与事务另由 MySQL 测试核对。
 */
import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const dist = process.env.MIYU_UI_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
assert(process.env.MIYU_PLAYWRIGHT_DIR, '请提供现有 Playwright 依赖目录')
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const origin = 'https://share-confirmation.test'
const owner = { id: randomUUID(), name: '合成所有者' }
const member = { id: randomUUID(), name: '合成收件人' }
const versions = [randomUUID(), randomUUID()]
const source = { id: randomUUID().slice(0, -8) + 'a1BCd2eF', owner, name: '合成邀请' + 'X'.repeat(96) + '.txt',
  requestApplicant: member, requestApplicantId: member.id, permissions: ['VIEW', 'SHARE', 'DOWNLOAD', 'MANAGE_ACL'],
  sizeBytes: 24, previewAvailable: true, securityLevel: 'INTERNAL', versionNumber: 1, currentVersionId: versions[0] }
const file = '/files/' + source.id
const createdAt = new Date().toISOString()
const expiresAt = new Date(Date.now() + 3600000).toISOString()
const share = { id: randomUUID(), fileId: source.id, fileName: source.name, permission: 'PREVIEW',
  expiresAt, usedAccessCount: 0, maxAccessCount: null, status: 'ACTIVE', invitations: [{ inviteeId: member.id, revokedAt: null }] }
const grants = ['VIEW', 'DOWNLOAD'].map(action => ({ id: randomUUID(), subjectId: member.id,
  subjectName: member.name, permissions: [action], status: 'ACTIVE', accessRequestId: null, createdAt, expiresAt }))
const invitations = [
  { shareId: randomUUID(), permission: 'PREVIEW', expiresAt, canRedeem: false, ticketUntil: expiresAt },
  { shareId: randomUUID(), permission: 'DOWNLOAD', expiresAt, canRedeem: true, ticketUntil: null },
]
const posts = [], lookups = [], deleted = []
let summaries = 0, unexpected = 0, errors = 0
let grantStatus = 202, invitationStatus = 202, directDeletes = 0, invitationDeletes = 0
let scenario = 'stale', renewal, crossover
const browser = await firefox.launch()
try {
  const page = await browser.newPage({ locale: 'zh-CN', timezoneId: 'Asia/Shanghai', reducedMotion: 'reduce' })
  page.setDefaultTimeout(8000)
  page.on('pageerror', () => { errors++ })
  await page.route('**/*', async route => {
    const req = route.request()
    const url = new URL(req.url())
    if (url.origin !== origin) { unexpected++; return route.abort() }
    if (/^\/assets\/[\w.-]+$/.test(url.pathname)) return route.fulfill({ path: resolve(dist, '.' + url.pathname) })
    if (req.isNavigationRequest()) return route.fulfill({ contentType: 'text/html', body: await readFile(resolve(dist, 'index.html')) })
    const path = url.pathname.slice('/api/v1'.length)
    const send = (json, status = 200) => route.fulfill({ status, json })
    const pageOf = items => send({ items, total: items.length, size: 20, page: 1 })
    if (path === '/auth/refresh') {
      if (renewal) {
        renewal.events.push('刷新')
        if (renewal.wait) await renewal.wait
        return send({ accessToken: renewal.candidate, mustChangePassword: false })
      }
      return send({ accessToken: 'synthetic', mustChangePassword: false })
    }
    if (path === '/me') {
      const candidate = renewal && req.headers().authorization === 'Bearer ' + renewal.candidate
      if (candidate) renewal.events.push('核对账号')
      return send({ ...(candidate && renewal.changed ? member : owner), roleCodes: ['EMPLOYEE'], roleNames: ['员工'],
        permissions: ['MANAGE_FILES', 'UPLOAD_FILES', 'REQUEST_ACCESS'], menus: ['FILES', 'SHARES'] })
    }
    // 账号变化后仅观察回到登录页，不提交任何登录资料。
    if (path === '/auth/captcha') return send({ message: '合成验证码暂不可用' }, 503)
    if (path === '/dashboard') return send({ asOf: createdAt, availableRequests: 0, pendingReviews: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
    if (path === '/file-capabilities') return send({ shareMaxDays: 7, attachmentOnlyExtensions: [] })
    if (path === '/directory/users') return send([member])
    if (path === '/access-requests') return pageOf([])
    if (path === file) return send(source)
    if (path === file + '/acl') return send(grants)
    if (path === file + '/acl/' + grants[0].id && req.method() === 'DELETE') {
      directDeletes++
      if (grantStatus !== 204) return route.fulfill({ status: grantStatus })
      grants[0].status = 'REVOKED'
      return route.fulfill({ status: 204 })
    }
    if (path === file + '/access-summary' && url.searchParams.get('subjectId') === member.id) {
      summaries++
      return send({ subjectId: member.id, scope: 'OWN_INVITATIONS_ONLY',
        directGrants: grants.filter(row => row.status === 'ACTIVE'), invitations })
    }
    // 跨密级的第一次请求未落库，第二次由用户重新填写并已落库，两次浏览器都没收到回执。
    // 只保留路径、文件、版本和操作编号。错配响应及单边查询失败均不代表可以重提。
    if (crossover && (path === '/shares' || path === '/share-reviews' || path === '/file-reviews')) {
      if (req.method() === 'POST') {
        const body = req.postDataJSON()
        const { fileId, operationId, expectedCurrentVersionId } = path === '/share-reviews' ? body.share : body
        crossover.writes.push({ path, fileId, operationId, version: expectedCurrentVersionId })
        return route.abort('timedout')
      }
      if (req.method() !== 'GET' || req.headers().authorization !== 'Bearer synthetic'
        || (path === '/file-reviews' && url.searchParams.get('scope') !== 'MINE')) {
        unexpected++
        return route.abort()
      }
      crossover.reads.push({ path, operationId: url.searchParams.get('operationId') })
      const second = crossover.writes[1]
      const lookup = crossover.lookup
      if (path === '/file-reviews') {
        const items = second?.path === '/share-reviews' ? [{
          id: crossover.reviewId, kind: 'SHARE', status: 'PENDING', fileId: source.id, fileName: source.name,
          versionId: second.version, versionNumber: 2, securityLevel: 'CONFIDENTIAL', targetLevel: null,
          applicant: lookup === 'wrong' ? { ...owner, id: randomUUID() } : owner, reason: '合成工作交接',
          permission: 'PREVIEW', invitees: [member], expiresAt, maxAccessCount: null, watermark: true,
          passwordRequired: false, createdAt, decidedAt: null, comment: null, shareId: null,
        }] : []
        return send({ page: 1, size: 5, total: items.length, items })
      }
      if (lookup === 'unavailable') return route.abort('timedout')
      if (lookup === 'incomplete') return send({ items: [], total: 0 })
      if (lookup === 'invalid') return pageOf([{ ...share, id: [share.id] }])
      return pageOf(second?.path === '/shares'
        ? [{ ...share, fileId: lookup === 'wrong' ? randomUUID() : source.id, status: 'REVOKED' }] : [])
    }
    if (path === '/shares' && req.method() === 'POST') {
      const { expectedCurrentVersionId, operationId } = req.postDataJSON()
      posts.push({ version: expectedCurrentVersionId, operationId })
      if (renewal) {
        if (!renewal.events.length) {
          renewal.events.push('原请求')
          return send({ code: 'UNAUTHENTICATED', message: '会话需刷新' }, 401)
        }
        renewal.events.push(req.headers().authorization === 'Bearer ' + renewal.candidate ? '使用新身份重试' : '使用旧身份重试')
      }
      if (scenario === 'stale') {
        source.currentVersionId = versions[1]
        source.versionNumber = 2
        return send({ code: 'VERSION_CHANGED', message: '版本已变更' }, 409)
      }
      if (scenario === 'incomplete') return send({ id: share.id, fileId: source.id }, 201)
      if (scenario === 'duplicate') return send({ code: 'SHARE_ALREADY_CREATED', details: { shareId: share.id } }, 409)
      if (scenario === 'lost') return route.abort('timedout')
      return send({ ...share, id: randomUUID(), status: 'ACTIVE', url: origin + '/s#' + 'A'.repeat(43) }, 201)
    }
    if (path === '/shares' && req.method() === 'GET') {
      if (!url.searchParams.has('operationId')) return pageOf([share])
      lookups.push(url.searchParams.get('operationId'))
      if (scenario === 'incomplete') return pageOf([])
      if (scenario === 'wrong') return pageOf([{ ...share, fileId: randomUUID() }])
      return pageOf([share])
    }
    if (path === '/shares/' + share.id && req.method() === 'GET') return send(share)
    if (path === '/shares/' + share.id && req.method() === 'DELETE') {
      deleted.push(share.id)
      if (scenario === 'accepted') return route.fulfill({ status: 202 })
      share.status = 'REVOKED'
      return route.fulfill({ status: 204 })
    }
    if (path === '/shares/' + invitations[0]?.shareId + '/invitees/' + member.id && req.method() === 'DELETE') {
      invitationDeletes++
      if (invitationStatus !== 204) return route.fulfill({ status: invitationStatus })
      invitations.shift()
      return route.fulfill({ status: 204 })
    }
    unexpected++
    return route.abort()
  })

  const form = page.getByRole('region', { name: '创建指定收件人分享' })
  const button = (name, root = form) => root.getByRole('button', { name, exact: true })
  const pending = form.getByText('分享创建结果待核对', { exact: true })
  const open = async version => {
    await button('设置限时邀请').click()
    await form.getByText('分享版本为第 ' + version + ' 版。', { exact: false }).waitFor()
    await form.getByRole('checkbox', { name: member.name }).check()
  }
  const submit = () => button('创建分享').click()
  const check = () => button('核对创建结果').click()
  // 链接输入框允许内部横向移动以完整复制，页面、按钮和表单分组本身不能裁字或溢出。
  const fits = async () => {
    const result = await page.evaluate(() => ({
      page: document.documentElement.scrollWidth <= innerWidth + 1,
      clipped: [...document.querySelectorAll('main button, main fieldset, main details, main [role="status"]')]
        .filter(el => el.clientWidth > 0 && el.scrollWidth > el.clientWidth + 1).map(el => el.tagName),
    }))
    assert.deepEqual(result, { page: true, clipped: [] })
  }
  const hasOnlyOperation = operation => page.evaluate(id => {
    const keys = Object.keys(sessionStorage).filter(key => key.startsWith('miyu.pendingShare'))
    return id ? keys.length === 1 && sessionStorage.getItem(keys[0]) === id : keys.length === 0
  }, operation)

  await page.setViewportSize({ width: 320, height: 844 })
  // 机密降级后从申请改为直发，普通文件换版升密后从直发改为申请。即使刷新两次，
  // 也只有两次明确点击能发起写入。任一路结果存疑时，不能暗示未提交或提供撤销入口。
  const delivery = page.locator('#share-create')
  const verifyReceipt = delivery.getByRole('button', { name: /^核对.*结果$/ })
  const checkBoth = button('核对分享结果', delivery)
  const refill = button('按当前密级重新设置', delivery)
  const sendOnce = async review => {
    await delivery.getByRole('checkbox', { name: member.name }).check()
    if (review) await delivery.getByLabel('分享用途（必填）').fill('合成工作交接')
    await button(review ? '提交分享申请' : '创建分享', delivery).click()
    await verifyReceipt.waitFor()
  }
  for (const firstReview of [true, false]) {
    crossover = { writes: [], reads: [], reviewId: randomUUID(), lookup: 'empty' }
    const { writes, reads } = crossover
    source.securityLevel = firstReview ? 'CONFIDENTIAL' : 'INTERNAL'
    await page.goto(origin + file)
    await button(firstReview ? '填写分享申请' : '设置限时邀请', delivery).click()
    await sendOnce(firstReview)
    const operationId = writes[0].operationId
    assert.match(operationId, /^[a-f0-9-]{36}$/)
    assert(await hasOnlyOperation(operationId))
    source.securityLevel = firstReview ? 'INTERNAL' : 'CONFIDENTIAL'
    if (!firstReview) { source.currentVersionId = versions[1]; source.versionNumber = 2 }
    await page.reload()
    await checkBoth.click()
    await refill.waitFor()
    assert.deepEqual(reads.map(read => read.path), ['/file-reviews', '/shares'])
    assert.equal(writes.length, 1)
    await refill.click()
    await delivery.getByText(/这次不会重复创建/).waitFor()
    await sendOnce(!firstReview)
    assert(await hasOnlyOperation(operationId))
    // 降密直发后文件又升密，旧邀请已关闭。仅凭当前密级或首次提交类型都会漏掉这条记录。
    if (firstReview) { source.securityLevel = 'CONFIDENTIAL'; source.currentVersionId = versions[1]; source.versionNumber = 2 }
    await page.reload()
    await checkBoth.waitFor()
    assert.equal(writes.length, 2)
    assert.equal(reads.length, 2)
    for (const lookup of firstReview ? ['unavailable', 'incomplete', 'invalid', 'wrong'] : ['wrong']) {
      crossover.lookup = lookup
      const before = reads.length
      await checkBoth.click()
      const feedback = lookup === 'unavailable' ? /请稍后再核对，无需重新提交/
        : firstReview ? /无法确认这次操作对应的分享/ : /无法确认这次操作对应的申请/
      await delivery.getByRole('alert').filter({ hasText: feedback }).waitFor()
      assert.deepEqual(reads.slice(before).map(read => read.path), firstReview ? ['/file-reviews', '/shares'] : ['/file-reviews'])
      assert.equal(await refill.count(), 0)
      assert.equal(await button('撤销这条分享', delivery).count(), 0)
      assert.doesNotMatch(await delivery.innerText(), /暂未查到|已查到这条分享|分享申请待审批/)
      assert(await hasOnlyOperation(operationId))
    }
    crossover.lookup = 'found'
    await checkBoth.click()
    await delivery.getByText(firstReview ? /这条分享已撤销/ : '分享申请待审批').waitFor()
    assert.equal(await delivery.getByLabel('一次性显示的分享链接').count(), 0)
    assert(await delivery.locator('.share-delivery').evaluate(el => el === document.activeElement))
    assert.deepEqual(writes, [
      { path: firstReview ? '/share-reviews' : '/shares', fileId: source.id, version: versions[0], operationId },
      { path: firstReview ? '/shares' : '/share-reviews', fileId: source.id, version: versions[firstReview ? 0 : 1], operationId },
    ])
    assert(reads.every(read => read.operationId === operationId))
    await fits()
    await button(firstReview ? '完成核对' : '完成', delivery).click()
    assert(await hasOnlyOperation(null))
    source.currentVersionId = versions[0]
    source.versionNumber = 1
  }
  crossover = undefined
  source.securityLevel = 'INTERNAL'
  await page.goto(origin + file)
  const handoff = page.locator('.designated')
  await handoff.getByText('交接号 a1BCd2eF', { exact: true }).waitFor()
  await handoff.getByText(/由主管审批/).waitFor()
  assert.doesNotMatch(await handoff.innerText(), /已发送|已提醒|已读/)
  assert.equal(await handoff.getByLabel('申请入口链接').inputValue(), origin + file)
  await form.getByText(/请收件人先查“收到的邀请”。如果没有这个入口，请单独转交分享链接/).waitFor()
  await page.getByText(/从“授权给我的”打开文件/).waitFor()
  await open(1)
  assert.equal(await form.getByLabel('分享权限').inputValue(), 'PREVIEW')
  await fits()
  await submit()
  await page.getByRole('alert').filter({ hasText: /文件版本或密级已改变，请核对后重新设置分享。/ }).waitFor()
  assert.equal(posts.length, 1)
  assert.equal(posts[0].version, versions[0])
  assert(await hasOnlyOperation(null))

  // 即便返回了 201，回执不完整时也只能先核对。刷新标签页不能遗失操作号或重新提交。
  scenario = 'incomplete'
  await open(2)
  await form.getByLabel('分享口令（可选）').fill(randomUUID())
  await submit()
  await pending.waitFor()
  await form.getByText(/暂时无法确认分享是否已创建/).waitFor()
  assert.doesNotMatch(await form.innerText(), /回执|操作号|指定收件人分享已创建/)
  assert.equal(await form.locator('.success-notice').count(), 0)
  assert.equal(await form.locator('.share-delivery').evaluate(el => el === document.activeElement), true)
  await fits()
  assert.equal(posts.length, 2)
  assert.equal(posts[1].version, versions[1])
  const operation = posts[1].operationId
  assert.match(operation, /^[a-f0-9-]{36}$/)
  assert.notEqual(operation, posts[0].operationId)
  assert(await hasOnlyOperation(operation))
  assert.equal((await form.getByLabel('分享口令（可选）').inputValue()).length, 0)
  await page.reload()
  await pending.waitFor()
  await check()
  await form.getByText(/暂未查到记录/).waitFor()
  assert.deepEqual(lookups, [operation])
  assert.equal(posts.length, 2)

  // 手动重填仍沿用同次操作号，服务端已创建则只能核对。编号或文件不符不提供撤销入口。
  scenario = 'duplicate'
  await button('重新填写同一份邀请').click()
  await form.getByText(/这次不会重复创建/).waitFor()
  await form.getByRole('checkbox', { name: member.name }).check()
  await submit()
  await form.getByText('原链接无法补发。').waitFor()
  assert.equal((await form.innerText()).includes(share.id), false)
  await form.getByText('技术详情').click()
  await form.getByText(share.id, { exact: true }).waitFor()
  await fits()
  assert.equal(posts[2].operationId, operation)
  scenario = 'wrong'
  await check()
  await form.getByText(/无法确认这次操作对应的分享/).waitFor()
  assert.equal(await button('撤销这条分享').count(), 0)
  scenario = 'duplicate'
  await check()
  await button('撤销这条分享').click()
  assert.deepEqual(deleted, [])
  // 收到 202 只能证明已受理。操作号和只读核对入口保留，不能直接宣称撤销成功。
  scenario = 'accepted'
  await button('确认撤销这条分享').click()
  await form.getByText(/撤销结果尚未确认/).waitFor()
  assert(await hasOnlyOperation(operation))
  assert.deepEqual(deleted, [share.id])
  assert.equal(await button('设置限时邀请').count(), 0)
  scenario = 'duplicate'
  await check()
  await button('撤销这条分享').click()
  await button('确认撤销这条分享').click()
  await form.getByText(/这条分享已撤销。如需新链接/).waitFor()
  assert.deepEqual(deleted, [share.id, share.id])
  assert.deepEqual(lookups, [operation, operation, operation, operation])
  assert(await hasOnlyOperation(null))

  // 另一笔操作遇到网络中断，重新读取已关闭的记录后才可主动开始新交付。
  scenario = 'lost'
  share.id = randomUUID()
  await open(2)
  await submit()
  await pending.waitFor()
  await check()
  await button('完成核对').click()
  assert.equal(posts.length, 4)
  assert.notEqual(posts[3].operationId, operation)
  assert.equal(lookups.at(-1), posts[3].operationId)
  scenario = 'success'
  await open(2)
  await submit()
  await form.getByText('指定收件人分享已创建。').waitFor()
  const link = form.getByLabel('一次性显示的分享链接')
  await link.focus()
  assert(await link.evaluate(input => input.selectionStart === 0 && input.selectionEnd === input.value.length))
  await fits()
  await page.setViewportSize({ width: 390, height: 844 })
  await fits()
  assert.equal(posts.length, 5)
  assert.notEqual(posts[4].operationId, posts[3].operationId)
  assert(await hasOnlyOperation(null))

  // 直接授权和个人邀请分别撤销。已领完但仍持票的邀请要计入汇总，切换到管理页后只读。
  const acl = page.getByRole('region', { name: '文件授权' })
  const summary = page.getByRole('region', { name: '成员访问详情' })
  // 两种撤销都可能只收到“已受理”。先读回未变化的授权与邀请，不显示成功，也不自动重发。
  await button('撤销授权', acl).first().click()
  await button('确认撤销授权', acl).click()
  await acl.getByRole('alert').filter({ hasText: '撤销结果待核对' }).waitFor()
  await summary.getByText('有效直接授权 2 笔', { exact: true }).waitFor()
  assert.equal(await acl.getByRole('status').filter({ hasText: '已撤销' }).count(), 0)
  assert.equal(directDeletes, 1)
  assert.equal(summaries, 1)
  grantStatus = 204
  await button('撤销授权', acl).first().click()
  await button('确认撤销授权', acl).click()
  await acl.getByRole('status').filter({ hasText: /已撤销.*的这项授权/ }).waitFor()
  await summary.getByText('有效直接授权 1 笔', { exact: true }).waitFor()
  await summary.getByText('你发出的有效邀请 2 份', { exact: true }).waitFor()
  await summary.getByText('其中 1 份可领取，1 份已领取且仍有效。', { exact: true }).waitFor()
  await summary.getByText(/其他人发出的邀请不在查阅范围内/).waitFor()
  await summary.getByText(/仅余下载授权，缺少查看权/).waitFor()
  await summary.getByText('预览邀请 · 不能再领取').waitFor()
  await summary.getByText(/已领取，最晚可用至/).waitFor()
  assert.equal(directDeletes, 2)
  assert.equal(summaries, 2)
  await page.setViewportSize({ width: 320, height: 844 })
  const firstInvitation = summary.getByRole('list', { name: '我的有效邀请' }).getByRole('listitem').first()
  assert.equal((await firstInvitation.innerText()).includes(invitations[0].shareId), false)
  await firstInvitation.getByText('技术详情').click()
  await firstInvitation.getByText(invitations[0].shareId, { exact: true }).waitFor()
  await fits()
  await button('撤销这份邀请', summary).first().click()
  await button('确认撤销这份邀请', summary).click()
  await summary.getByRole('alert').filter({ hasText: '撤销结果待核对' }).waitFor()
  await summary.getByText('你发出的有效邀请 2 份', { exact: true }).waitFor()
  assert.equal(await summary.getByRole('status').filter({ hasText: '已撤销' }).count(), 0)
  assert.equal(invitationDeletes, 1)
  assert.equal(summaries, 3)
  invitationStatus = 204
  await button('撤销这份邀请', summary).first().click()
  await button('确认撤销这份邀请', summary).click()
  await summary.getByRole('status').filter({ hasText: '已撤销这份邀请' }).waitFor()
  await summary.getByText('你发出的有效邀请 1 份', { exact: true }).waitFor()
  await summary.getByText('其中 1 份可领取，0 份已领取且仍有效。', { exact: true }).waitFor()
  assert.equal(invitationDeletes, 2)
  assert.equal(summaries, 4)
  await page.goto(origin + '/shares')
  await page.getByRole('button', { name: /^管理分享/ }).click()
  await page.getByRole('button', { name: /^核对其余访问方式/ }).click()
  await summary.getByText(/有效邀请 1 份/).waitFor()
  assert.equal(await button('撤销这份邀请', summary).count(), 0)
  assert.equal(summaries, 5)
  await fits()
  await page.setViewportSize({ width: 1280, height: 720 })

  // 原账号刷新成功时，先用候选访问身份读取 /me，随后只重试一次，操作编号及核对版本不变。
  await page.goto(origin + file)
  await open(2)
  renewal = { candidate: randomUUID(), events: [] }
  await submit()
  await form.getByText('指定收件人分享已创建。').waitFor()
  assert.deepEqual(renewal.events, ['原请求', '刷新', '核对账号', '使用新身份重试'])
  assert.equal(posts.length, 7)
  assert.deepEqual(posts[5], posts[6])
  assert(await hasOnlyOperation(null))

  // 保持刷新在途，真实等待本次创建的 15 秒期限。迟到的刷新应能结束，但不能重发已超时的表单。
  renewal = undefined
  await page.goto(origin + file)
  await open(2)
  let release, identityChecked
  renewal = { candidate: randomUUID(), events: [], wait: new Promise(resolve => { release = resolve }) }
  await submit()
  try {
    await pending.waitFor({ timeout: 22_000 })
    assert.deepEqual(renewal.events, ['原请求', '刷新'])
    assert(await hasOnlyOperation(posts[7].operationId))
    assert.equal(await button('核对创建结果').isEnabled(), true)
    identityChecked = page.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/me')
  } finally { release() }
  // 核对原操作使用已关闭的合成记录。等候候选身份查询，确认没有并发的第二份写入。
  await identityChecked
  await check()
  await button('完成核对').click()
  assert.deepEqual(renewal.events, ['原请求', '刷新', '核对账号'])
  assert.equal(posts.length, 8)
  assert(await hasOnlyOperation(null))

  // 模拟同源另一标签页登录其他账号。候选身份仅可用于核对，不能代原账号提交已填好的邀请。
  await open(2)
  renewal = { candidate: randomUUID(), events: [], changed: true }
  await submit()
  await page.getByRole('heading', { name: '登录工作台' }).waitFor()
  await page.getByText('会话已失效，请重新登录。').waitFor()
  assert.deepEqual(renewal.events, ['原请求', '刷新', '核对账号'])
  assert.equal(posts.length, 9)
  assert.equal(await form.count(), 0)
  assert.equal(unexpected, 0)
  assert.equal(errors, 0)
  console.log('分享版本与回执核对通过')
} finally {
  await browser.close()
}
