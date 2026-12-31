/** 使用当前构建和隔离 Firefox 检查分享、知识界面。所有导航与 API 在浏览器中拦截，仅使用合成响应。 */
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'
import { verifyKnowledgePolicy } from './verify-knowledge-policy.mjs'

const dist = process.env.MIYU_UI_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
assert(process.env.MIYU_PLAYWRIGHT_DIR, '请提供现有 Playwright 依赖目录')
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const browser = await firefox.launch()
const context = await browser.newContext({ locale: 'zh-CN', timezoneId: 'Asia/Shanghai' })
const page = await context.newPage()
page.setDefaultTimeout(8000)
const origin = 'https://localhost:19999'
const campusId = 'hutb-public'
const employee = { id: randomUUID(), name: '合成成员甲' }
const secondId = randomUUID()
const creator = { id: randomUUID(), name: '合成创建者' }
const source = { id: randomUUID(), currentVersionId: randomUUID(), versionNumber:1, name: '合成同名.txt', owner: creator, permissions: ['VIEW', 'SHARE', 'DOWNLOAD'],
  sizeBytes: 12, securityLevel: 'INTERNAL', previewAvailable: true, requestApplicantId: null }
const papers = Array.from({ length: 15 }, (_, n) => ({
  id: randomUUID(), versionId: randomUUID(), revision: n + 1, title: '合成资料 ' + (n + 1),
  topic: n % 2 ? '办事' : '校园', status: ['DRAFT', 'PUBLISHED', 'REMOVED'][n % 3],
}))
const members = [
  { ...employee, memberCode: 'M000037', active: false, canRead: false, useEnabled: false, menuVisible: true },
  { id: secondId, name: '合成成员乙', memberCode: 'M000039', active: true, canRead: true, useEnabled: true, menuVisible: false },
]
const states = ['EXHAUSTED', 'ACTIVE', 'EXPIRED', 'REVOKED']
// 受控收件请求仅按路径类型分流，不打印、截取或存档浏览器中的登录信息。
let issued = 0
let unavailable = false
let remaining = 1
// 请求次数和实际扣次分开计。也模拟扣次已提交但响应在传输中丢失的情形，不记录凭证、口令和地址。
let attempts = 0, inspections = 0
let claimMode = 'normal'
const shares = states.map((status, n) => ({
  id: randomUUID(), fileId: source.id, fileName: source.name, status, permission: n === 1 ? 'DOWNLOAD' : 'PREVIEW',
  expiresAt: '2030-01-01T00:00:00Z', usedAccessCount: 1, maxAccessCount: 1, revocationReason: null,
  invitations: n === 0 ? [{ inviteeId: employee.id, revokedAt: null }, { inviteeId: secondId, revokedAt: null }]
    : [{ inviteeId: secondId, revokedAt: n === 1 ? '2026-01-01T00:00:00Z' : null }],
}))
let canReadCampus = true
let canManage = false
let writes = []
let unexpectedRequests = 0
// 只记录向本机模拟 API 请求的动作，区分浏览器发起查询与后端实际向外部服务发送数据。
const campusWebRequests = []
let finishWeb
let webEntered
let finishLocal
let localEntered
const webCitation = { title: '合成网页来源', snippet: '合成摘录', url: 'https://example.invalid/guide' }
// 用无执行行为的标记、引号和 & 检查普通文本渲染。字符串只作为模拟接口的响应字段。
const literal = '<em>合成条目 & "示例"</em>'

/** 构造有依据或无依据的合成答复。无权引用时同时清空答复正文和来源。 */
function answer(text, permitted = true) {
  return { status: permitted ? 'ANSWERED' : 'INSUFFICIENT_EVIDENCE', retrieval: 'LEXICAL', generation: 'DISABLED',
    answer: permitted ? [text] : [], citations: permitted ? [{ fileId: papers[1].id, versionId: papers[1].versionId, title: papers[1].title }] : [] }
}

await context.route('**/*', async route => {
  const req = route.request()
  const url = new URL(req.url())
  const path = url.pathname
  // 仅允许当前构建、应用入口及下面逐项定义的合成接口，意外网络请求直接终止。
  if (url.origin !== origin) { unexpectedRequests++; return route.abort() }
  if (path.startsWith('/assets/') && /^\/assets\/[\w.-]+$/.test(path)) {
    return route.fulfill({ path: resolve(dist, '.' + path) })
  }
  if (req.isNavigationRequest()) return route.fulfill({ contentType: 'text/html', body: await readFile(resolve(dist, 'index.html')) })
  const send = (json, status = 200) => route.fulfill({ status, json })
  if (path === '/api/v1/auth/refresh') return send({ accessToken: 'synthetic', mustChangePassword: false })
  if (path === '/api/v1/workspace/request-notices') return send({ items: [], page: 1, size: 5, total: 0 })
  if (path === '/api/v1/dashboard') return send({ asOf: new Date().toISOString(), availableRequests: 0, pendingReviews: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
  if (path === '/api/v1/me') return send({ ...creator, email: 'demo@example.invalid',
    permissions: ['MANAGE_FILES','UPLOAD_FILES','REQUEST_ACCESS','USE_KNOWLEDGE'], roleCodes: ['EMPLOYEE'], roleNames: ['教务资料员'], menus: ['FILES','SHARES','CAMPUS_KNOWLEDGE'] })
  if (path === '/api/v1/knowledge-bases') return send([
    { id: campusId, name: '湖南工商大学知识库', canRead: canReadCampus, manage: canManage },
  ])
  if (path === '/api/v1/directory/users') return send([employee])
  if (path === '/api/v1/file-capabilities') return send({ shareMaxDays: 7, attachmentOnlyExtensions: [] })
  if (path === '/api/v1/access-requests') return send({ items: [], page: 1, size: 20, total: 0 })
  if (path === '/api/v1/files/' + source.id) return send(source)
  if (path.startsWith('/api/v1/public/shares/')) {
    const claiming = path.endsWith('/sessions')
    const previewing = path.endsWith('/preview')
    assert.equal(req.method(), claiming ? 'POST' : 'GET')
    if (claiming) attempts++
    else if (!previewing) inspections++
    if (['EXPIRED', 'EXHAUSTED', 'REVOKED'].includes(claimMode)) {
      return send({code:'SHARE_UNAVAILABLE', message:claimMode === 'REVOKED' ? '分享已撤销' : '分享当前不可用',
        details:{status:claimMode}}, 410)
    }
    if (claiming) {
      if (claimMode === 'password') return send({code:'SHARE_PASSWORD_INVALID', message:'分享口令有误'}, 403)
      if (claimMode === 'timeout') return send({code:'HTTP_ERROR'}, 408)
      if (claimMode === 'unavailable') return send({code:'HTTP_ERROR'}, 503)
      issued++
      remaining--
      if (claimMode === 'lost') return route.abort('connectionreset')
      return send({ accessTicket:claimMode === 'incomplete' ? undefined : randomUUID(),
        expiresIn:300, validUntil:new Date(Date.now()+300_000).toISOString(),
        fileName:source.name, permission:'PREVIEW', remainingClaims:remaining, watermark:true },
        claimMode === 'accepted' ? 202 : 201)
    }
    if (previewing && unavailable) return send({code:'PREVIEW_UNAVAILABLE',message:'暂时无法生成预览，请稍后重试。'},503)
    if (previewing) return route.fulfill({contentType:'image/svg+xml',
      body:'<svg xmlns="http://www.w3.org/2000/svg" width="32" height="32"><rect width="30" height="30" fill="green"/></svg>'})
    if (claimMode === 'inspectionFailed') return send({code:'HTTP_ERROR', message:'暂时无法核对邀请。'}, 503)
    return send({status:'ACTIVE',audience:'INVITED', passwordRequired:claimMode === 'password',
      expiresAt:new Date(Date.now()+3600_000).toISOString(),remainingClaims:remaining})
  }
  if (path === '/api/v1/shares' && req.method() === 'POST') {
    assert.equal(req.postDataJSON().expectedCurrentVersionId, source.currentVersionId)
    assert(req.postDataJSON().operationId)
    return send({ id:randomUUID(), fileId:source.id, url: origin + '/s#' + 'A'.repeat(43) }, 201)
  }
  if (path === '/api/v1/shares') {
    const state = url.searchParams.get('status')
    const items = shares.filter(share => !state || share.status === state)
    return send({ items, page: 1, size: 20, total: items.length })
  }
  if (path.startsWith('/api/v1/shares/')) {
    const [, , , , shareId, , inviteeId] = path.split('/')
    const share = shares.find(item => item.id === shareId)
    assert(share)
    if (req.method() === 'GET') return send(share)
    assert.equal(req.method(), 'DELETE')
    writes.push({ shareId, inviteeId })
    if (inviteeId) share.invitations.find(item => item.inviteeId === inviteeId).revokedAt = '2026-01-02T00:00:00Z'
    else share.status = 'REVOKED'
    return route.fulfill({ status: 204 })
  }
  if (path === '/api/v1/knowledge-bases/' + campusId + '/topics') return send([])
  if (path.endsWith('/management')) return send({ documents: papers, members })
  if (req.method() === 'PUT' && path.includes('/management/members/')) {
    const id = path.split('/').at(-1)
    members.find(member => member.id === id).active = req.postDataJSON().enabled
    writes.push({ id, enabled: req.postDataJSON().enabled })
    return send({})
  }
  if (path === '/api/v1/knowledge-bases/hutb-public/sources/' + papers[1].id + '/versions/' + papers[1].versionId)
    return send({ code: 'FORBIDDEN', message: '该资料已下架。' }, 403)
  if (path === '/api/v1/knowledge-bases/hutb-public/questions') {
    assert.equal(url.search, '?localOnly=true')
    const { question } = req.postDataJSON()
    if (question === '无可用资料') return send(answer('', false))
    if (question === '核对显示') return send(answer('本地答复 ' + literal))
    if (question === '先看网页') {
      localEntered()
      await new Promise(resolve => { finishLocal = resolve })
    }
    return question === '本地失败' ? send({ message: '读取校园资料失败' }, 503) : send(answer(question + '的本地答复'))
  }
  if (path.endsWith('/web-results')) {
    campusWebRequests.push('search')
    const { question } = req.postDataJSON()
    if (question === '无可用搜索词') return send({ status: 'SKIPPED', answer: '', citations: [] })
    if (question === '核对显示') return send({ status: 'FOUND', answer: '', citations: [
      { ...webCitation, title: '网页标题 ' + literal, snippet: '网页摘录 ' + literal },
    ] })
    if (['搜索失败', '迟到网页'].includes(question)) {
      webEntered()
      await new Promise(resolve => { finishWeb = resolve })
    }
    if (question === '搜索失败') return send({ message: '查询失败' }, 503)
    return send({ status: 'FOUND', answer: '', citations: [{ ...webCitation, title: question + '的网页' }] })
  }
  if (path.endsWith('/web-summary')) {
    campusWebRequests.push('summary')
    const { question } = req.postDataJSON()
    if (question === '核对显示') return send({ status: 'ANSWERED', answer: '网页摘要 ' + literal, citations: [webCitation] })
    if (question === '摘要失败') return send({ message: '摘要失败' }, 503)
    return send({ status: 'ANSWERED', answer: question + '的网页摘要', citations: [webCitation] })
  }
  unexpectedRequests++
  return route.abort()
})

const btn = (name, area = page) => area.getByRole('button', { name, exact: true })
const text = value => page.getByText(value, { exact: true })
/** 将问题填入当前页面并明确点击提问，返回后由具体场景等待相应结果。 */
async function ask(value) {
  await page.getByLabel('问题', { exact: true }).fill(value)
  await btn('提问').click()
}
/** 进入目标页面，等合成会话恢复后才操作分享、来源或成员控件。 */
async function open(path, ready = btn('退出登录')) {
  await page.goto(origin + path)
  await ready.waitFor()
}

try {
  await open('/shares')
  const rows = page.getByRole('region', { name: '分享记录' }).getByRole('listitem')
  await rows.nth(3).waitFor()
  assert.match(await rows.nth(0).innerText(), /合成成员甲/)
  await rows.nth(0).locator('summary').click()
  assert.match(await rows.nth(0).innerText(), new RegExp(secondId))
  assert.match(await rows.nth(1).innerText(), /邀请已撤销/)
  assert.match(await rows.nth(1).innerText(), /允许下载/)
  const filter = page.getByRole('combobox', { name: '分享状态' })
  await filter.selectOption('EXPIRED')
  await rows.nth(1).waitFor({ state: 'detached' })
  assert.match(await rows.first().innerText(), /已到期/)
  await filter.selectOption('')
  await rows.nth(3).waitFor()
  for (const index of [2, 3]) {
    await rows.nth(index).getByRole('button',{name:/^管理分享，合成同名/}).click()
    await page.getByRole('heading', { name: source.name }).waitFor()
    assert.equal(await btn('撤销整条分享').count(), 0)
    assert.equal(await page.getByRole('button',{name:/^撤销此人邀请/}).count(), 0)
  }
  await rows.first().getByRole('button',{name:/^管理分享，合成同名/}).click()
  await btn('撤销整条分享').click()
  await page.getByText(/2 位尚未撤销邀请/).waitFor()
  await btn('取消').click()
  assert.equal(writes.length, 0)
  const invited = page.getByRole('list', { name: '受邀收件人' }).getByRole('listitem').filter({ hasText: employee.name })
  // 先撤销单一收件人，再处理整条分享。分别核对按钮和回执，避免两种操作混用目标。
  await invited.getByRole('button',{name:/^撤销此人邀请，合成成员甲/}).click()
  await btn('确认撤销邀请', invited).click()
  await text('已撤销' + employee.name + '的邀请。').waitFor()
  assert.deepEqual(writes, [{ shareId: shares[0].id, inviteeId: employee.id }])
  await btn('撤销整条分享').click()
  await page.getByText(/1 位尚未撤销邀请/).waitFor()
  await btn('确认撤销整条分享').click()
  await text('整条分享已撤销。').waitFor()
  assert.equal(shares[1].status, 'ACTIVE')
  assert.deepEqual(writes[1], { shareId: shares[0].id, inviteeId: undefined })

  await open('/files/' + source.id)
  const create = page.getByRole('region', { name: '创建指定收件人分享' })
  await create.getByRole('button', { name:'设置限时邀请' }).click()
  await create.getByRole('checkbox', { name: employee.name }).check()
  await create.getByLabel('最多领取次数').fill('1')
  await btn('创建分享', create).click()
  await create.getByText(/收件人\s*合成成员甲/).waitFor()
  await create.getByText(/请收件人先查“收到的邀请”。如果没有这个入口，请现在复制链接单独转交/).waitFor()
  await page.evaluate(() => Object.defineProperty(navigator, 'clipboard', {
    configurable: true, value: { writeText: async () => { throw new Error('模拟剪贴板不可用') } },
  }))
  await btn('复制分享链接', create).click()
  await text('请手动复制已选中的链接。').waitFor()
  assert(await create.getByLabel('一次性显示的分享链接').evaluate(input =>
    input === document.activeElement && input.selectionStart === 0 && input.selectionEnd === input.value.length))
  // 模拟页面挂起后再次可见，最后一次额度耗尽与仍有额度时的动作应当不同。
  for (const claims of [1,2]) {
    remaining = claims
    const before = issued
    await open('/s#' + randomUUID())
    await btn('领取访问权限').click()
    await btn('预览分享文件').click()
    await page.getByRole('img',{name:'分享文件预览'}).waitFor()
    assert.equal(issued,before+1)
    // 服务暂时无法生成预览时失效的是图片，原凭证仍可在有效期内重试，不能额外扣减领取次数。
    unavailable = true
    await btn('预览分享文件').click()
    await page.getByRole('alert').filter({hasText:'暂时无法生成预览'}).waitFor()
    assert.equal(await page.locator('.preview-image').count(),0)
    unavailable = false
    await btn('预览分享文件').click()
    await page.getByRole('img',{name:'分享文件预览'}).waitFor()
    assert.equal(issued,before+1)
    await page.evaluate(() => {
      const now = Date.now
      Date.now = () => now() + 301_000
      document.dispatchEvent(new Event('visibilitychange'))
      Date.now = now
    })
    await page.getByRole('alert').filter({hasText:claims === 1 ? '领取次数已用尽' : '本次访问已到期。请重新检查邀请'}).waitFor()
    assert.equal(await page.locator('.preview-image').count(),0)
    assert.equal(issued, before+1)
    assert.equal(await btn('领取访问权限').count(),0)
    if (claims === 1) assert.equal(await btn('重新检查邀请').count(),0)
    else {
      // 会话结束后即使上次还有余量，也要先读一次最新邀请，不能据旧时间和次数直接重领。
      const beforeRead = inspections
      await btn('重新检查邀请').click()
      await btn('领取访问权限').waitFor()
      assert.equal(inspections, beforeRead + 1)
      assert.equal(issued, before + 1)
      await btn('领取访问权限').click()
      await btn('预览分享文件').waitFor()
      assert.equal(issued,before+2)
    }
  }
  // 领取是写入。网络中断、超时、代理故障、仅受理和不完整的回执均只能进入只读核对。
  const inbox = page.getByRole('region', { name:'受邀分享' })
  // 手机布局默认收起侧栏。以登录完成后才挂载的收件区作为入口标志，保留桌面用例的退出按钮断言。
  const openInbox = () => open('/s#' + randomUUID(), inbox)
  const claim = btn('领取访问权限', inbox)
  const recheck = btn('核对邀请', inbox)
  const outcome = value => inbox.getByRole('alert').filter({hasText:value})
  const viewport = page.viewportSize()
  await page.setViewportSize({ width:320, height:844 })
  for (const branch of ['lost','timeout','unavailable','accepted','incomplete']) {
    claimMode = branch
    remaining = 2
    const before = attempts
    await openInbox()
    await claim.click()
    await outcome('可能已用去一次机会').waitFor()
    assert.equal(attempts, before + 1)
    assert.equal(await claim.count(), 0)
    assert.equal(await btn('预览分享文件').count(), 0)
    assert.equal(await inbox.getByText(/上次核对时剩余/).count(), 0)
    assert(await inbox.evaluate(el => el.scrollWidth <= el.clientWidth + 1))
    assert(await recheck.evaluate(el => el === document.activeElement))
    if (branch === 'lost') {
      // 核对本身失败，仍可重查，不能回到已过时的领取表单。
      claimMode = 'inspectionFailed'
      await recheck.click()
      await outcome('暂时无法核对邀请').waitFor()
      assert.equal(await claim.count(), 0)
    }
    const reads = inspections
    claimMode = 'normal'
    await recheck.click()
    await outcome('再次领取成功会另计一次').waitFor()
    await inbox.getByText('上次核对时剩余 ' + remaining + ' 次领取机会，所有收件人共用。').waitFor()
    assert.equal(inspections, reads + 1)
    assert.equal(attempts, before + 1)
    assert(await outcome('再次领取成功会另计一次').evaluate(el => el === document.activeElement))
    if (branch === 'lost') {
      assert.equal(remaining, 1)
      await claim.click()
      await btn('预览分享文件').waitFor()
      assert.equal(attempts, before + 2)
      assert.equal(remaining, 0)
      assert.equal(await outcome('再次领取成功会另计一次').count(), 0)
    }
  }
  // 口令只在合成页面内随机生成。检查输入是否清空与聚焦，不取出口令值。
  claimMode = 'password'
  remaining = 1
  await openInbox()
  const password = inbox.getByLabel('分享口令', {exact:true})
  const enterPassword = () => password.evaluate(el => {
    el.value = crypto.randomUUID()
    el.dispatchEvent(new Event('input', {bubbles:true}))
  })
  const prior = attempts
  await enterPassword()
  await claim.click()
  await outcome('本次未扣领取次数').waitFor()
  assert(await password.evaluate(el => el.value === '' && el === document.activeElement))
  assert.equal(await recheck.count(), 0)
  assert.equal(attempts, prior + 1)
  assert.equal(remaining, 1)
  claimMode = 'normal'
  await enterPassword()
  await claim.click()
  await btn('预览分享文件').click()
  await page.getByRole('img',{name:'分享文件预览'}).waitFor()
  assert.equal(attempts, prior + 2)
  assert.equal(remaining, 0)
  // 最后一次额度可继续预览，若随后收到正式到期拒绝则立即清除图片和入口。
  claimMode = 'EXPIRED'
  await btn('预览分享文件').click()
  await outcome('分享已到期。请联系分享人重新创建邀请。').waitFor()
  assert.equal(await page.locator('.preview-image').count(), 0)
  assert.equal(await claim.count(), 0)
  assert.equal(await btn('预览分享文件').count(), 0)
  assert.equal(attempts, prior + 2)
  // 打开时或提交时已无法领取，以及断线后核对发现次数已尽，均不能再展示旧余量。
  for (const [step, terminal] of [['inspect','EXPIRED'], ['claim','EXHAUSTED'], ['recheck','EXHAUSTED']]) {
    const before = attempts
    remaining = 1
    claimMode = step === 'inspect' ? terminal : 'normal'
    await openInbox()
    if (step !== 'inspect') {
      await claim.waitFor()
      claimMode = step === 'claim' ? terminal : 'lost'
      await claim.click()
      if (step === 'recheck') {
        await recheck.waitFor()
        claimMode = terminal
        await recheck.click()
      }
    }
    await outcome(terminal === 'EXPIRED' ? '分享已到期。请联系分享人重新创建邀请。'
      : '分享领取次数已用尽。请联系分享人重新创建邀请。').waitFor()
    assert.equal(await claim.count() + await recheck.count(), 0)
    assert.equal(await inbox.getByText(/上次核对时剩余/).count(), 0)
    assert.equal(attempts, before + (step === 'inspect' ? 0 : 1))
  }
  // 同属 410 的撤销不能误报为到期或次数耗尽。
  claimMode = 'REVOKED'
  await openInbox()
  await outcome('分享已撤销').waitFor()
  assert.equal(await outcome('重新创建邀请').count(), 0)
  assert.equal(await claim.count(), 0)
  claimMode = 'normal'
  await page.setViewportSize(viewport)
  console.log('分享控件通过：同名文件、部分目录、终止状态、次数用尽的两种撤销、取消及手动交付。')

  await open('/knowledge/' + campusId)
  // 提交前展示告知，输入本身不触发查询。
  const scopeNotice = page.locator('#search-scope')
  await scopeNotice.waitFor()
  const disclosure = await scopeNotice.innerText()
  assert.match(disclosure, /自动.*清洗后的搜索词.*DeepSeek.*公开网页/)
  assert.match(disclosure, /知识库原文和账号资料留在本机/)
  assert.match(disclosure, /清洗可能有遗漏，请勿输入个人信息、内部资料或密码等凭据/)
  const question = page.getByLabel('问题', { exact: true })
  assert.equal(await question.getAttribute('aria-describedby'), 'search-scope')
  // 小屏同样要在输入框之前读完告知，不能依靠横向滚动或悬停。
  await page.setViewportSize({ width: 320, height: 740 })
  assert(await scopeNotice.evaluate(notice => {
    const box = notice.getBoundingClientRect()
    const input = document.querySelector('textarea[aria-describedby="search-scope"]')
    return box.left >= 0 && box.right <= innerWidth && notice.scrollWidth <= notice.clientWidth
      && box.height > 0 && box.bottom <= input.getBoundingClientRect().top
  }))
  await page.setViewportSize({ width: 1280, height: 720 })
  await question.fill('核对显示')
  assert.deepEqual(campusWebRequests, [])
  await btn('提问').click()
  for (const prefix of ['本地答复', '网页摘要', '网页标题', '网页摘录']) {
    await text(prefix + ' ' + literal).waitFor()
  }
  const panel = page.getByRole('region', { name: '知识库问答' })
  assert.equal(await panel.locator('em').count(), 0, '响应中的标记应作为文字保留')
  assert.deepEqual(campusWebRequests, ['search', 'summary'])
  await ask('无可用搜索词')
  await text('清洗后没有可用于联网搜索的内容。').waitFor()
  await text('无可用搜索词的本地答复').waitFor()
  assert.deepEqual(campusWebRequests, ['search', 'summary', 'search'])
  console.log('校园告知与文本展示通过。提交前提示联网范围，答复、标题和摘录保留原文，无搜索词时跳过摘要。')
  // 另开窗口时重新校验资料版本，下架状态不能被前一轮问答绕过。
  const title = page.getByRole('list', { name: '知识库来源' }).getByRole('link', { name: papers[1].title })
  assert.equal(await title.getAttribute('href'), '/knowledge/hutb-public/source/' + papers[1].id + '/' + papers[1].versionId)
  assert.equal(await text('词法检索 · 摘取式答复').isVisible(), false)
  await text('答复方式').click()
  await text('词法检索 · 摘取式答复').waitFor()
  const sourceOpened = context.waitForEvent('page')
  await title.click()
  const sourcePage = await sourceOpened
  await sourcePage.getByRole('alert').filter({ hasText: '该资料已下架。' }).waitFor()
  assert.equal(await sourcePage.getByRole('heading', { name: papers[1].title }).count(), 0)
  await sourcePage.close()
  assert.equal(await question.inputValue(), '无可用搜索词')
  await text('无可用搜索词的本地答复').waitFor()
  await ask('无可用资料')
  await text('知识库中暂无匹配资料。').waitFor()
  assert.equal(await title.count(), 0)
  const searching = new Promise(resolve => { webEntered = resolve })
  await ask('搜索失败')
  await searching
  await text('搜索失败的本地答复').waitFor()
  await text('正在搜索公开网页…').waitFor()
  finishWeb()
  await text('暂时无法完成联网检索。').waitFor()
  await text('搜索失败的本地答复').waitFor()

  const gettingLocal = new Promise(resolve => { localEntered = resolve })
  await ask('先看网页')
  await gettingLocal
  await text('先看网页的网页摘要').waitFor()
  await text('正在查询知识库…').waitFor()
  finishLocal()
  await text('先看网页的本地答复').waitFor()
  await ask('本地失败')
  await page.getByRole('alert').filter({ hasText: '读取校园资料失败' }).waitFor()
  await text('本地失败的网页摘要').waitFor()
  await ask('摘要失败')
  await text('网页摘要暂时不可用，可打开下方来源查看原文。').waitFor()
  await page.getByRole('link', { name: '摘要失败的网页' }).waitFor()
  await text('摘要失败的本地答复').waitFor()

  const delayed = new Promise(resolve => { webEntered = resolve })
  // 人为延迟上一轮的网页结果，提交新问题后再放行，确认旧摘要不会覆盖本轮答复。
  await ask('迟到网页')
  await delayed
  await ask('新问题')
  finishWeb()
  await text('新问题的网页摘要').waitFor()
  assert.equal(await text('迟到网页的网页').count(), 0)
  console.log('校园问答本地替身通过：两路先后到达、搜索失败、本地失败、摘要失败保留来源、切题丢弃迟到结果。')

  canManage = true
  // 同一校园范围内切到维护工具再返回，保留本轮答复。仅管理身份不显示问答。
  await open('/knowledge/' + campusId)
  await ask('资料切换')
  await text('资料切换的本地答复').waitFor()
  const navigation = page.locator('#workspace-menu a[href^="/knowledge/"]')
  assert.equal(await navigation.count(), 1)
  await page.getByRole('link', { name: '管理资料与成员', exact: true }).click()
  assert.equal(await navigation.getAttribute('aria-current'), 'page')
  await page.getByRole('list', { name: '校园资料' }).waitFor()
  await page.getByRole('link', { name: '返回问答', exact: true }).click()
  await text('资料切换的本地答复').waitFor()
  // 在同一页撤回成员资格后，切回问答也要重新核验，不保留旧答案或提问框。
  await page.getByRole('link', { name: '管理资料与成员', exact: true }).click()
  await page.getByRole('list', { name: '校园资料' }).waitFor()
  canReadCampus = false
  await page.getByRole('link', { name: '返回问答', exact: true }).click()
  await page.getByRole('link', { name: '返回问答', exact: true }).waitFor({ state: 'detached' })
  assert.equal(await text('资料切换的本地答复').count(), 0)
  assert.equal(await question.count(), 0)
  await open('/knowledge/' + campusId)
  const records = page.getByRole('list', { name: '校园资料' }).getByRole('listitem')
  await records.nth(14).waitFor()
  assert.equal(await page.getByLabel('问题', { exact: true }).count(), 0)
  assert.equal(await scopeNotice.count(), 0)
  writes = []
  await page.getByLabel('资料分类').selectOption('办事')
  for (const state of ['PUBLISHED', 'REMOVED', 'DRAFT']) {
    await page.getByLabel('发布状态').selectOption(state)
    assert.equal(await records.count(), papers.filter(paper => paper.status === state && paper.topic === '办事').length)
  }
  await records.filter({ hasText: '合成资料 10' }).getByText('办事 · 第 10 版 · 待发布').waitFor()
  await btn('阅读成员').click()
  const account = page.getByRole('list', { name: '阅读成员' }).getByRole('listitem').filter({ hasText: employee.name })
  await account.getByText(/未加入阅读范围 · 当前不可阅读/).waitFor()
  await page.getByText('已加入阅读范围 · 当前可阅读').waitFor()
  await btn('加入阅读范围', account).click()
  await account.getByText('加入后仍需启用知识库使用权限。').waitFor()
  await account.getByText(/将 合成成员甲 · M000037 加入/).waitFor()
  assert.equal(writes.length, 0)
  await btn('确认加入', account).click()
  await text(employee.name + ' · M000037 已加入阅读范围。').waitFor()
  await account.getByText('已加入阅读范围 · 当前不可阅读').waitFor()
  assert.deepEqual(writes, [{ id: employee.id, enabled: true }])
  console.log('管理控件通过：15 条合成资料组合筛选、仅管理身份、一步进入成员、核对及提交单人成员变更。')
  await verifyKnowledgePolicy(context, origin)
  assert.equal(unexpectedRequests, 0, '遇到未登记的请求')
} finally {
  await browser.close()
}
