/**
 * 仅在隔离 Firefox 中加载当前构建，拦截全部网络请求并用合成响应检查真实组件。
 * 服务端审批、授权连续性及事务由独立后端用例验证。本脚本不保存截图、地址、口令或访问凭证。
 */
import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

assert(process.env.MIYU_PLAYWRIGHT_DIR, '请提供现有 Playwright 依赖目录')
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const dist = process.env.MIYU_UI_DIST ?? process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const origin = 'https://invitations.test'
const sender = { id: randomUUID(), name: '合成资料员', memberCode: 'M000103' }
const member = { id: randomUUID(), name: '合成收件人', memberCode: 'M000108' }
const other = { id: randomUUID(), name: member.name, memberCode: 'M000109' }
const now = new Date().toISOString()
const end = new Date(Date.now() + 3600_000).toISOString()
const file = { id: randomUUID(), name: '合成采购说明' + 'A'.repeat(60) + '.txt', owner: sender,
  versionNumber: 2, currentVersionId: randomUUID(), securityLevel: 'CONFIDENTIAL', sizeBytes: 42,
  permissions: ['VIEW', 'SHARE', 'DOWNLOAD'], previewAvailable: true, requestApplicantId: null, createdAt: now }
const filePath = '/files/' + file.id
const purpose = '合成财务核对用途'
const review = { id: randomUUID(), kind: 'SHARE', status: 'PENDING', fileId: file.id, fileName: file.name, versionId: file.currentVersionId,
  versionNumber: 2, applicant: sender, reason: purpose, securityLevel: 'CONFIDENTIAL', targetLevel: null, permission: 'PREVIEW',
  invitees: [member], expiresAt: end, maxAccessCount: 2, watermark: true, passwordRequired: true,
  createdAt: now, decidedAt: null, comment: null, shareId: null }
const downgrade = { ...review, id: randomUUID(), kind: 'DOWNGRADE', permission: null, targetLevel: 'INTERNAL', invitees: [],
  expiresAt: null, passwordRequired: false, maxAccessCount: null, watermark: false, reason: '合成用途已核实' }
const reviews = [review, { ...downgrade, id: randomUUID(), status: 'REJECTED', decidedAt: now, comment: '请先去掉客户信息。' },
  { ...review, id: randomUUID(), status: 'CLOSED', decidedAt: now, comment: 'LEVEL_RAISED' },
  { ...review, id: randomUUID(), status: 'APPROVED', decidedAt: now, shareId: randomUUID() },
  { ...review, id: randomUUID(), status: 'EXPIRED' }, downgrade]
const invitations = Array.from({ length: 6 }, (_, n) => ({
  shareId: n === 0 ? reviews[3].shareId : randomUUID(), senderName: sender.name, senderCode: sender.memberCode,
  createdAt: now, expiresAt: end, permission: n === 1 ? 'DOWNLOAD' : 'PREVIEW', passwordRequired: n === 0,
}))
const first = invitations[0]
const approved = { id: first.shareId, fileId: file.id, fileName: file.name, status: 'ACTIVE', permission: 'PREVIEW',
  expiresAt: end, usedAccessCount: 0, maxAccessCount: 2, invitations: [{ inviteeId: member.id, revokedAt: null }] }
let wrongManagementId = false
const password = randomUUID()
let ticket = ''
let actor = sender, menus = ['FILES', 'SHARES']
let creation = 'lost', lookup = 'empty', withdrawal = 204, claim = 'normal', roster = 'normal'
let unexpected = 0, errors = 0, direct = 0, sentLists = 0, directories = 0
let inspected = 0, claimed = 0, received = 0, previews = 0, downloads = 0, inboxLists = 0
const operations = [], checks = [], deletes = []
const browser = await firefox.launch()
try {
  const page = await browser.newPage({ locale: 'zh-CN', timezoneId: 'Asia/Shanghai', reducedMotion: 'reduce' })
  page.setDefaultTimeout(7500)
  page.on('pageerror', () => { errors++ })
  await page.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url())
    if (url.origin !== origin) { unexpected++; return route.abort() }
    if (/^\/assets\/[\w.-]+$/.test(url.pathname)) return route.fulfill({ path: resolve(dist, '.' + url.pathname) })
    if (req.isNavigationRequest()) return route.fulfill({ contentType: 'text/html', body: await readFile(resolve(dist, 'index.html')) })
    const path = url.pathname.slice('/api/v1'.length)
    const send = (json, status = 200) => route.fulfill({ status, json })
    const paged = items => {
      const page = Number(url.searchParams.get('page') || 1), size = Number(url.searchParams.get('size') || 5)
      return send({ items: items.slice((page - 1) * size, page * size), total: items.length, page, size })
    }
    if (path === '/auth/refresh') return send({ accessToken: randomUUID(), mustChangePassword: false })
    if (path === '/me') return send({ ...actor, email: 'synthetic@example.invalid', permissions: ['MANAGE_FILES', 'REQUEST_ACCESS'],
      roleCodes: ['EMPLOYEE'], roleNames: ['合成员工'], menus })
    if (path === '/dashboard') return send({ asOf: now, availableRequests: 0, pendingReviews: 0, pendingFileReviews: 0, reviewUpdates: 0,
      receivedShares: actor === member ? invitations.length : 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
    if (path === '/access-requests' || path === '/workspace/request-notices') return paged([])
    if (path === '/file-capabilities') return send({ shareMaxDays: 7, attachmentOnlyExtensions: [] })
    if (path === '/directory/users') { directories++; return send([member, other]) }
    if (path === filePath) return send(file)
    if (path === '/files' && req.method() === 'GET' && url.searchParams.get('scope') === 'SHARED') return paged([])
    if (path === '/shares' && req.method() === 'GET') {
      sentLists++
      // 同名的另一笔分享在首页。必须按审批返回的管理编号再次读取，不能选中同名记录。
      return paged(actor === sender ? [{ ...approved, id: randomUUID() }] : [])
    }
    if (path === '/shares/' + approved.id && req.method() === 'GET') {
      assert.equal(actor, sender)
      return send(wrongManagementId ? { ...approved, id: randomUUID() } : approved)
    }
    if (path === '/shares' && req.method() === 'POST') {
      direct++
      if (creation === 'changed') {
        file.securityLevel = 'CONFIDENTIAL'
        return send({ code: 'SHARE_REVIEW_REQUIRED', message: '需审批' }, 422)
      }
      assert.equal(file.securityLevel, 'PUBLIC')
      return send({ id: randomUUID(), fileId: file.id, url: origin + '/s#' + 'B'.repeat(43) }, 201)
    }
    if (path === '/share-reviews' && req.method() === 'POST') {
      const { share, reason } = req.postDataJSON()
      assert.equal(file.securityLevel, 'CONFIDENTIAL')
      assert.equal(share.expectedCurrentVersionId, file.currentVersionId)
      assert.equal(share.fileId, file.id)
      assert.deepEqual(share.inviteeIds, [member.id])
      assert.equal(share.permission, 'PREVIEW')
      assert.equal(share.maxAccessCount, 2)
      assert.equal(share.watermark, true)
      assert.equal(share.password === password, true)
      assert.equal(reason, purpose)
      operations.push(share.operationId)
      review.expiresAt = share.expiresAt
      if (creation === 'lost') return route.abort('connectionreset')
      if (creation === 'duplicate') return send({ code: 'FILE_REVIEW_EXISTS', details: { reviewId: review.id } }, 409)
      if (creation === 'accepted') return send(review, 202)
      if (creation === 'wrong') return send({ ...review, invitees: [other] }, 201)
      return send(review, 201)
    }
    if (path === '/file-reviews' && req.method() === 'GET') {
      assert.equal(url.searchParams.get('scope'), 'MINE')
      if (!url.searchParams.has('operationId')) return paged(roster === 'foreign' ? [{ ...review, applicant: other }] : reviews)
      checks.push(url.searchParams.get('operationId'))
      if (lookup === 'empty') return paged([])
      if (lookup === 'wrong') return paged([{ ...review, fileId: randomUUID() }])
      if (lookup === 'foreign') return paged([{ ...review, applicant: other }])
      return paged([review])
    }
    if (path.startsWith('/file-reviews/') && req.method() === 'DELETE') {
      const row = reviews.find(item => item.id === path.split('/').at(-1))
      assert.equal(row.status, 'PENDING')
      deletes.push(row.id)
      if (withdrawal === 409) return send({ code: 'REQUEST_DECIDED', message: '申请状态已改变' }, 409)
      if (withdrawal === 204) { row.status = 'WITHDRAWN'; row.decidedAt = now }
      return route.fulfill({ status: withdrawal })
    }
    if (path === '/workspace/invitations') {
      assert.equal(req.method(), 'GET')
      inboxLists++
      if (roster === 'offline') return send({ code: 'HTTP_ERROR', message: '暂时无法读取邀请' }, 503)
      return paged(actor === member ? invitations : [])
    }
    if (path.startsWith('/public/shares/')) {
      const [, , , locator, action] = path.split('/')
      const notice = invitations.find(item => 'inbox.' + item.shareId === locator)
      assert.equal(!!notice || (claim === 'legacy' && !locator.startsWith('inbox.')), true)
      if (!action) {
        assert.equal(req.method(), 'GET')
        inspected++
        if (claim === 'archived' || claim === 'pastRetention') {
          // 保留截止可早于正式归档。只有已归档的明确回执才能作出归档提示。
          const details = claim === 'archived'
            ? { status: 'REVOKED', reasonCode: 'FILE_ARCHIVED' } : { status: 'UNAVAILABLE' }
          return send({ code: 'SHARE_UNAVAILABLE', message: '分享不可用', details }, 410)
        }
        return send({ status: 'ACTIVE', audience: 'INVITED', remainingClaims: 2,
          expiresAt: notice?.expiresAt ?? end, passwordRequired: notice?.passwordRequired ?? false })
      }
      if (action === 'sessions') {
        assert.equal(req.method(), 'POST')
        claimed++
        if (notice.passwordRequired && req.postDataJSON().password !== password) {
          return send({ code: 'SHARE_PASSWORD_INVALID', message: '口令错误' }, 403)
        }
        if (claim === 'lost') return route.abort('timedout')
        received++
        ticket = randomUUID()
        const expiresIn = claim === 'limited' ? 120 : 300
        const validUntil = claim === 'limited' ? notice.expiresAt : new Date(Date.now() + 300_000).toISOString()
        return send({ accessTicket: ticket, expiresIn, validUntil,
          fileName: file.name, permission: notice.permission, remainingClaims: 1, watermark: true }, 201)
      }
      assert.equal(!!ticket && req.headers()['x-share-ticket'] === ticket, true)
      if (claim === 'revoked') return send({ code: 'SHARE_INVITATION_REVOKED', message: '此账号的分享邀请已撤销。' }, 403)
      if (action === 'preview') {
        previews++
        return route.fulfill({ contentType: 'image/svg+xml',
          body: '<svg xmlns="http://www.w3.org/2000/svg" width="20" height="20"><rect width="20" height="20" fill="green"/></svg>' })
      }
      if (action === 'download') {
        assert.equal(notice.permission, 'DOWNLOAD')
        downloads++
        return route.fulfill({ contentType: 'application/octet-stream', body: 'synthetic file' })
      }
    }
    unexpected++
    return route.abort()
  })
  const button = (name, root = page) => root.getByRole('button', { name, exact: true })
  const region = name => page.getByRole('region', { name })
  const tabs = page.getByRole('navigation', { name: '分享工作台' })
  const switchTo = title => tabs.getByRole('link', { name: title, exact: true }).click()
  const form = region('申请分享机密文件')
  const mine = region(/分享与密级申请/)
  const inbox = region(/收到的邀请/)
  const entry = region('受邀分享')
  const open = () => page.goto(origin + filePath)
  async function followReceived() {
    await button('协作提醒').click()
    const dialog = page.getByRole('dialog', { name: '协作提醒' })
    await dialog.getByRole('button', { name: /收到的邀请/ }).click()
    await dialog.waitFor({ state: 'hidden' })
    await page.locator('main:not([inert])').waitFor()
  }
  const showNotice = async index => {
    const row = inbox.getByRole('listitem').nth(index)
    await row.getByRole('button', { name: /^查看邀请/ }).click()
    await button('领取访问权限', entry).waitFor()
  }
  const narrow = () => page.setViewportSize({ width: 320, height: 844 })
  const wide = () => page.setViewportSize({ width: 1360, height: 870 })
  // 除防止页面横向滚动，还检查表单、文字按钮与导航实际宽度。长文件名可以完整换行。
  async function fits() {
    assert.deepEqual(await page.evaluate(() => ({
      page: document.documentElement.scrollWidth <= innerWidth + 1,
      clipped: [...document.querySelectorAll('main button, main fieldset, main details, main nav, main [role="status"]')]
        .filter(el => el.clientWidth > 0 && el.scrollWidth > el.clientWidth + 1).map(el => el.tagName),
    })), { page: true, clipped: [] })
  }
  async function noSecrets() {
    const unsafe = await page.evaluate(secrets => {
      const visible = [location.href, document.body.innerText, JSON.stringify(localStorage), JSON.stringify(sessionStorage)].join('\n')
      return secrets.filter(Boolean).some(value => visible.includes(value)) || visible.includes('inbox.')
    }, [password, ticket])
    assert.equal(unsafe, false)
  }
  async function propose(label = '填写分享申请') {
    await button(label, form).click()
    await form.getByRole('checkbox', { name: /M000108/ }).check()
    const submit = button('提交分享申请', form)
    const purposeField = form.getByLabel('分享用途（必填）')
    await purposeField.fill('   ')
    assert.equal(await submit.isEnabled(), false)
    await purposeField.fill(purpose)
    await form.getByRole('checkbox', { name: /M000109/ }).check()
    await form.getByLabel('最多领取次数').fill('1')
    await form.getByText(/领取次数少于收件人数/).waitFor()
    await form.getByRole('button', { name: /移除收件人，.*M000109/ }).click()
    assert.equal(await form.getByRole('checkbox', { name: /M000109/ }).isChecked(), false)
    await form.getByLabel('最多领取次数').fill('2')
    await form.getByLabel('分享口令（可选）').fill(password)
    await fits()
    await submit.click()
  }
  const waiting = form.getByText('分享申请结果待核对')
  const verify = () => button('核对申请结果', form).click()
  const clear = () => button('完成', form).click()
  await narrow()
  await open()
  await propose()
  await waiting.waitFor()
  assert.equal(direct, 0)
  assert.equal((await form.getByLabel('分享口令（可选）').inputValue()).length, 0)
  assert.equal(await form.getByLabel('一次性显示的分享链接').count(), 0)
  await noSecrets()
  const operation = operations[0]
  assert.match(operation, /^[0-9a-f-]{36}$/)
  // 切账号不显示前一个人的待核对入口。回到原账号后只读取同一次申请，不自动补写。
  actor = other
  await page.reload()
  await button('填写分享申请', form).waitFor()
  assert.equal(await waiting.count(), 0)
  actor = sender
  await page.reload()
  await waiting.waitFor()
  await verify()
  await form.getByText(/暂未查到申请/).waitFor()
  assert.deepEqual(operations, [operation])
  assert.deepEqual(checks, [operation])
  creation = 'duplicate'
  await propose('重新填写同一份申请')
  await waiting.waitFor()
  assert.deepEqual(operations, [operation, operation])
  for (lookup of ['wrong', 'foreign']) {
    await verify()
    await form.getByText(/无法确认这次操作对应的申请/).waitFor()
    assert.equal(await button('完成', form).count(), 0)
  }
  lookup = 'normal'
  await verify()
  await form.getByText('分享申请待审批').waitFor()
  await noSecrets()
  assert.deepEqual(checks, Array(4).fill(operation))
  await clear()
  // 错发给同名账号的回执、仅受理响应都不能直接提示成功。
  for (creation of ['wrong', 'accepted']) {
    await propose()
    await waiting.waitFor()
    await verify()
    await form.getByText('分享申请待审批').waitFor()
    await clear()
  }
  creation = 'normal'
  await propose()
  await form.getByText('分享申请待审批').waitFor()
  await form.getByText(/请单独把分享口令告诉收件人/).waitFor()
  assert.equal(await form.getByLabel('一次性显示的分享链接').count(), 0)
  assert.equal(operations.length, 5)
  assert.equal(new Set(operations).size, 4)
  assert.equal(sentLists, 0)
  await form.getByRole('link', { name: '查看申请记录' }).click()
  await mine.getByText(/请先去掉客户信息/).waitFor()
  await mine.getByText(/文件密级已提高/).waitFor()
  await mine.getByText(/审批前已过分享截止时间/).waitFor()
  assert.equal(await mine.getByRole('button', { name: /^撤回申请/ }).count(), 1)
  await fits()
  await noSecrets()
  const retract = () => mine.getByRole('button', { name: /^撤回申请/ }).click()
  const confirm = () => button('确认撤回申请', mine).click()
  await retract()
  await button('取消', mine).click()
  assert.deepEqual(deletes, [])
  for (withdrawal of [202, 409]) {
    await retract()
    await confirm()
    await mine.getByRole('alert').filter({ hasText: /刷新记录/ }).waitFor()
    assert.equal(await mine.getByRole('listitem').count(), 0)
    await button('刷新记录', mine).click()
    await mine.getByText(/请先去掉客户信息/).waitFor()
  }
  withdrawal = 204
  await retract()
  await confirm()
  await mine.getByText('分享申请已撤回，没有发出邀请。').waitFor()
  await button('下一页', mine).click()
  await mine.getByText('降级申请 · 从机密降至内部').waitFor()
  await retract()
  await fits()
  await confirm()
  await mine.getByText(/降级申请已撤回/).waitFor()
  assert.deepEqual(deletes, [review.id, review.id, review.id, downgrade.id])
  roster = 'foreign'
  await button('上一页', mine).click()
  await mine.getByRole('alert').filter({ hasText: /账号已变化/ }).waitFor()
  assert.equal(await mine.getByRole('listitem').count(), 0)
  roster = 'normal'

  // 从申请记录进入准确的管理详情，即使同名分享在首页也不能误选。
  await button('刷新记录', mine).click()
  const jump = mine.getByRole('link', { name: '查看或撤销已发出的分享' })
  await jump.click()
  const detail = page.locator('.share-detail')
  await button('撤销整条分享', detail).waitFor()
  await detail.getByText('技术详情', { exact: true }).first().click()
  await detail.getByText(approved.id, { exact: true }).waitFor()
  await fits()
  await switchTo('申请记录')
  wrongManagementId = true
  await jump.click()
  await page.getByRole('alert').filter({ hasText: /未能核对这条分享/ }).waitFor()
  assert.equal(await button('撤销整条分享').count(), 0)
  wrongManagementId = false

  // 直发与机密申请不能相互自动重试。若后台升密，要求重新确认版本、用途和对象。
  file.securityLevel = 'PUBLIC'
  const ordinary = region('创建指定收件人分享')
  const issue = async () => {
    await open()
    await button('设置限时邀请', ordinary).click()
    await ordinary.getByRole('checkbox', { name: /M000108/ }).check()
    await button('创建分享', ordinary).click()
  }
  await issue()
  await ordinary.getByLabel('一次性显示的分享链接').waitFor()
  await ordinary.getByText(/没有这个入口，请现在复制链接单独转交/).waitFor()
  await ordinary.getByText(/收件人\s*合成收件人.*M000108/).waitFor()
  await fits()
  assert.equal(direct, 1)
  creation = 'changed'
  await issue()
  await button('填写分享申请', form).waitFor()
  assert.equal(direct, 2)
  assert.equal(operations.length, 5)
  file.securityLevel = 'RESTRICTED'
  await open()
  await page.getByRole('heading', { name: file.name }).waitFor()
  assert.equal(await page.locator('#share-create').count(), 0)
  assert.equal(direct, 2)
  assert.equal(operations.length, 5)
  console.log('机密申请、操作号核对、审批进度、撤回、普通分享和升密重新确认通过。')

  // 领取前只有本人的通知摘要。列表、查看邀请和重新检查都不能扣次数。
  const seenDirectories = directories, seenLists = sentLists
  actor = member
  await page.goto(origin + '/shares?tab=received')
  const rows = inbox.getByRole('listitem')
  await rows.nth(4).waitFor()
  assert.equal(await rows.count(), 5)
  assert.equal((await inbox.innerText()).includes(file.name), false)
  assert.equal(await tabs.locator('[aria-current="page"]').innerText(), '收到的邀请')
  await fits()
  await wide()
  await fits()
  // 同一地址下从提醒重新进入，应主动重新读列表。翻页丢失时重试刚选择的那一页。
  const newNames = page.waitForResponse(res => new URL(res.url()).pathname === '/api/v1/workspace/invitations')
  await followReceived()
  await newNames
  await rows.nth(4).waitFor()
  roster = 'offline'
  await button('下一页', inbox).click()
  await inbox.getByRole('alert').waitFor()
  roster = 'normal'
  await button('重新读取邀请', inbox).click()
  await inbox.getByText('第 2 / 2 页').waitFor()
  assert.equal(await rows.count(), 1)
  // 末页唯一记录过期，刷新时回到最后有效页，不能留下错误的总页数。
  invitations.pop()
  await button('刷新邀请', inbox).click()
  await rows.nth(4).waitFor()
  assert.equal(await button('下一页', inbox).count(), 0)
  assert.equal(inspected + claimed, 0)
  await narrow()
  await showNotice(0)
  assert.equal((await entry.innerText()).includes(file.name), false)
  assert.equal(inspected, 1)
  assert.equal(claimed, 0)
  await fits()
  const fillPassword = value => entry.getByLabel('分享口令', { exact: true }).fill(value)
  const claimFile = () => button('领取访问权限', entry).click()
  await fillPassword(randomUUID())
  await claimFile()
  await entry.getByText(/本次未扣领取次数/).waitFor()
  assert.equal(received, 0)
  await fillPassword(password)
  claim = 'lost'
  await claimFile()
  await button('核对邀请', entry).click()
  await entry.getByText(/再次领取成功会另计一次/).waitFor()
  assert.equal(claimed, 2)
  assert.equal(inspected, 2)
  await fillPassword(password)
  claim = 'normal'
  await claimFile()
  await entry.getByRole('heading', { name: file.name }).waitFor()
  assert.equal(await entry.locator('.claim-state').evaluate(el => el === document.activeElement), true)
  // 已经领取的页面收到同一入口的提醒时，不能因为重新加载列表导致用户被迫再领一次。
  const readsBefore = inboxLists
  await followReceived()
  assert.equal(inboxLists, readsBefore)
  assert.equal(received, 1)
  assert.equal(await button('下载分享文件', entry).count(), 0)
  await button('预览分享文件', entry).click()
  await entry.getByRole('img', { name: '分享文件预览' }).waitFor()
  await noSecrets()
  await fits()
  assert.equal(previews, 1)
  claim = 'revoked'
  await button('预览分享文件', entry).click()
  await entry.getByText('此账号的分享邀请已撤销。').waitFor()
  assert.equal(await entry.getByRole('img').count(), 0)
  assert.equal(await button('预览分享文件', entry).count(), 0)
  invitations.shift()
  await button('返回收到的邀请').click()
  await rows.nth(3).waitFor()
  assert.equal((await inbox.innerText()).includes(first.shareId.slice(-8)), false)
  claim = 'normal'
  await showNotice(0)
  await claimFile()
  const download = page.waitForEvent('download')
  await button('下载分享文件', entry).click()
  const result = await download
  assert.equal(result.suggestedFilename(), file.name)
  await result.delete()
  await noSecrets()
  assert.equal(downloads, 1)
  assert.equal(received, 2)
  // 切换标签后不能复用先前的访问凭证，也不自动领取。
  await switchTo('申请记录')
  await mine.getByRole('alert').filter({ hasText: /账号已变化/ }).waitFor()
  await switchTo('收到的邀请')
  await showNotice(0)
  assert.equal(await button('下载分享文件', entry).count(), 0)
  assert.equal(received, 2)
  assert.equal(directories, seenDirectories)
  assert.equal(sentLists, seenLists)
  await switchTo('我发出的分享')
  await page.getByText('暂无分享。').waitFor()
  assert.equal(sentLists, seenLists + 1)
  assert.equal(directories, seenDirectories + 1)

  // “授权给我的”不能把机密邀请引向不存在的外链。两种菜单都应由可见链接到达本人收件列表，
  // 只打开收件列表不扣次数。特意在最窄宽度核对入口，防止被折叠描述一起隐藏。
  for (const [configured, path] of [[['FILES', 'SHARES'], '/shares'], [['FILES'], '/employee']]) {
    menus = configured
    const previousClaims = claimed
    await page.goto(origin + '/employee?scope=SHARED')
    const incoming = page.getByRole('main').getByRole('link', { name: '查看收到的邀请', exact: true })
    await wide()
    await incoming.waitFor()
    await narrow()
    await incoming.waitFor()
    assert.equal(await incoming.getAttribute('href'), path + '?tab=received')
    assert.equal(await incoming.evaluate(el => el.getBoundingClientRect().height >= 44), true)
    await fits()
    await incoming.click()
    await rows.nth(3).waitFor()
    assert.equal(claimed, previousClaims)
  }
  // 正常邀请原有一小时，本次领取前检查提示较早的文件截止。仍留一次额度时，
  // 通过实际可见性事件触发超时清理。重新检查只能 GET，不能自动签发下一份凭证。
  for (const terminal of ['pastRetention', 'archived']) {
    claim = 'limited'
    invitations[1].expiresAt = new Date(Date.now() + 120_000).toISOString()
    await button('刷新邀请', inbox).click()
    await rows.nth(3).waitFor()
    await showNotice(1)
    const limit = entry.getByText(/领取截止/).locator('time')
    assert.equal(await limit.getAttribute('datetime'), invitations[1].expiresAt)
    const previousClaims = claimed, previousReads = inspected
    await claimFile()
    await entry.getByText(/剩余 1 次领取机会/).waitFor()
    await button('预览分享文件', entry).click()
    await entry.getByRole('img', { name: '分享文件预览' }).waitFor()
    claim = terminal
    await page.evaluate(() => {
      const original = Date.now
      try {
        Date.now = () => original() + 121_000
        document.dispatchEvent(new Event('visibilitychange'))
      } finally { Date.now = original }
    })
    await entry.getByText(/已到上次核对的领取截止时间。请重新检查邀请/).waitFor()
    assert.equal(await entry.getByRole('img').count(), 0)
    assert.equal(await button('领取访问权限', entry).count(), 0)
    assert.equal(inspected, previousReads)
    assert.equal(claimed, previousClaims + 1)
    await button('重新检查邀请', entry).click()
    await entry.getByText(terminal === 'archived' ? /文件已归档，无法再领取或打开/ : /请联系分享人核对文件状态/).waitFor()
    assert.equal(inspected, previousReads + 1)
    assert.equal(claimed, previousClaims + 1)
    assert.equal(await entry.getByRole('button').count(), 0)
    assert.equal(await entry.getByText(/剩余|重新领取/).count(), 0)
    await noSecrets()
    await button('返回收到的邀请').click()
    await rows.nth(3).waitFor()
  }
  claim = 'normal'
  // 隐藏分享菜单仍有文件入口。站内编号不能从原始链接入口注入，既有普通链接仍可读。
  menus = ['FILES']
  await page.goto(origin + '/employee?tab=received')
  await rows.nth(3).waitFor()
  await showNotice(0)
  const before = inspected
  await page.goto(origin + '/s#inbox.' + invitations[0].shareId)
  await entry.getByText(/邀请入口不完整/).waitFor()
  assert.equal(inspected, before)
  claim = 'legacy'
  await page.goto(origin + '/s#' + 'C'.repeat(43))
  await button('领取访问权限', entry).waitFor()
  assert.equal(inspected, before + 1)
  actor = sender
  await page.goto(origin + '/employee?tab=received')
  await inbox.getByText(/目前没有可领取的邀请/).waitFor()
  assert.equal(await rows.count(), 0)
  await page.goto(origin + '/employee?tab=reviews')
  await mine.getByText(/请先去掉客户信息/).waitFor()
  assert.equal(await mine.getByRole('link', { name: '查看或撤销已发出的分享' }).count(), 0)
  await noSecrets()
  assert.equal(unexpected, 0)
  assert.equal(errors, 0)
  console.log('站内邀请与机密审批通过')
} finally {
  await browser.close()
}
