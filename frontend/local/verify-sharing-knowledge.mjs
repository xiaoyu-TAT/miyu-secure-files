/** 使用当前构建和隔离 Firefox 检查分享、知识界面。所有导航与 API 在浏览器中拦截，仅使用合成响应。 */
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'

const dist = process.env.MIYU_UI_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
assert(process.env.MIYU_PLAYWRIGHT_DIR, '请提供现有 Playwright 依赖目录')
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const browser = await firefox.launch()
const context = await browser.newContext({ locale: 'zh-CN', timezoneId: 'Asia/Shanghai' })
const page = await context.newPage()
page.setDefaultTimeout(8000)
const origin = 'https://localhost:19999'
const teamId = 'reimbursement-demo'
const campusId = 'hutb-public'
const employee = { id: randomUUID(), name: '合成成员甲' }
const secondId = randomUUID()
const creator = { id: randomUUID(), name: '合成创建者' }
const source = { id: randomUUID(), name: '合成同名.txt', owner: creator, permissions: ['VIEW', 'SHARE', 'DOWNLOAD'],
  sizeBytes: 12, securityLevel: 'INTERNAL', previewAvailable: true, requestApplicantId: null }
const papers = Array.from({ length: 15 }, (_, n) => ({
  id: randomUUID(), versionId: randomUUID(), revision: n + 1, title: '合成资料 ' + (n + 1),
  topic: n % 2 ? '办事' : '校园', status: ['DRAFT', 'PUBLISHED', 'REMOVED'][n % 3],
}))
const members = [{ ...employee, active: false }, { id: secondId, name: '合成成员乙', active: true }]
const states = ['EXHAUSTED', 'ACTIVE', 'EXPIRED', 'REVOKED']
const shares = states.map((status, n) => ({
  id: randomUUID(), fileId: source.id, fileName: source.name, status, permission: n === 1 ? 'DOWNLOAD' : 'PREVIEW',
  expiresAt: '2030-01-01T00:00:00Z', usedAccessCount: 1, maxAccessCount: 1, revocationReason: null,
  invitations: n === 0 ? [{ inviteeId: employee.id, revokedAt: null }, { inviteeId: secondId, revokedAt: null }]
    : [{ inviteeId: secondId, revokedAt: n === 1 ? '2026-01-01T00:00:00Z' : null }],
}))
let canReadTeamSource = true
let canReadCampus = true
let canManage = false
let sourceRevoked = false
let writes = []
let unexpectedRequests = 0
let finishWeb
let webEntered
let finishLocal
let localEntered
const teamQuestion = '合成问题'
const webCitation = { title: '合成网页来源', snippet: '合成摘录', url: 'https://example.invalid/guide' }

function answer(text, permitted = true) {
  return { status: permitted ? 'ANSWERED' : 'INSUFFICIENT_EVIDENCE', retrieval: 'LEXICAL', generation: 'DISABLED',
    answer: permitted ? [text] : [], citations: permitted ? [{ fileId: source.id, versionId: 'v1', title: source.name }] : [] }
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
  if (path === '/api/v1/me') return send({ ...(canReadTeamSource ? creator : employee), email: 'demo@example.invalid',
    permissions: ['MANAGE_FILES'], roleCodes: ['EMPLOYEE'] })
  if (path === '/api/v1/knowledge-bases') return send([
    { id: teamId, name: '合成团队知识库', canRead: true, manage: false },
    { id: campusId, name: '合成校园知识库', canRead: canReadCampus, manage: canManage },
  ])
  if (path === '/api/v1/directory/users') return send([employee])
  if (path === '/api/v1/file-capabilities') return send({ shareMaxDays: 7, attachmentOnlyExtensions: [] })
  if (path === '/api/v1/access-requests') return send({ items: [], page: 1, size: 20, total: 0 })
  if (path === '/api/v1/files/' + source.id) return sourceRevoked
    ? send({ code: 'ACL_REVOKED', message: '授权已撤销', details: {} }, 403) : send(source)
  if (path === '/api/v1/shares' && req.method() === 'POST') return send({ url: origin + '/s#' + randomUUID() }, 201)
  if (path === '/api/v1/shares') return send({ items: shares, page: 1, size: 20, total: shares.length })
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
  if (path.endsWith('/management')) return send({ documents: papers, members })
  if (req.method() === 'PUT' && path.includes('/management/members/')) {
    const id = path.split('/').at(-1)
    members.find(member => member.id === id).active = req.postDataJSON().enabled
    writes.push({ id, enabled: req.postDataJSON().enabled })
    return send({})
  }
  if (path.endsWith('/' + teamId + '/questions')) return send(answer('合成团队答复', canReadTeamSource))
  if (path.endsWith('/questions')) {
    const { question } = req.postDataJSON()
    if (question === '先看网页') {
      localEntered()
      await new Promise(resolve => { finishLocal = resolve })
    }
    return question === '本地失败' ? send({ message: '读取校园资料失败' }, 503) : send(answer(question + '的本地答复'))
  }
  if (path.endsWith('/web-results')) {
    const { question } = req.postDataJSON()
    if (['搜索失败', '迟到网页'].includes(question)) {
      webEntered()
      await new Promise(resolve => { finishWeb = resolve })
    }
    if (question === '搜索失败') return send({ message: '查询失败' }, 503)
    return send({ status: 'FOUND', answer: '', citations: [{ ...webCitation, title: question + '的网页' }] })
  }
  if (path.endsWith('/web-summary')) {
    const { question } = req.postDataJSON()
    if (question === '摘要失败') return send({ message: '摘要失败' }, 503)
    return send({ status: 'ANSWERED', answer: question + '的网页摘要', citations: [webCitation] })
  }
  unexpectedRequests++
  return route.abort()
})

const btn = (name, area = page) => area.getByRole('button', { name, exact: true })
const text = value => page.getByText(value, { exact: true })
async function ask(value) {
  await page.getByLabel('问题', { exact: true }).fill(value)
  await btn('提问').click()
}
async function open(path) {
  await page.goto(origin + path)
  await btn('退出登录').waitFor()
}

try {
  await open('/shares')
  const rows = page.getByRole('region', { name: '分享记录' }).getByRole('listitem')
  await rows.nth(3).waitFor()
  assert.match(await rows.nth(0).innerText(), /合成成员甲/)
  assert.match(await rows.nth(0).innerText(), new RegExp(secondId))
  assert.match(await rows.nth(1).innerText(), /邀请已撤销/)
  assert.match(await rows.nth(1).innerText(), /允许下载/)
  for (const index of [2, 3]) {
    await btn('管理分享', rows.nth(index)).click()
    await page.getByRole('heading', { name: source.name }).waitFor()
    assert.equal(await btn('撤销整条分享').count(), 0)
    assert.equal(await btn('撤销此人邀请').count(), 0)
  }
  await btn('管理分享', rows.first()).click()
  await btn('撤销整条分享').click()
  await page.getByText(/2 位尚未撤销邀请/).waitFor()
  await btn('取消').click()
  assert.equal(writes.length, 0)
  const invited = page.getByRole('list', { name: '受邀收件人' }).getByRole('listitem').filter({ hasText: employee.name })
  await btn('撤销此人邀请', invited).click()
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
  await create.getByRole('checkbox', { name: employee.name }).check()
  await create.getByLabel('最多领取次数').fill('1')
  await btn('创建分享', create).click()
  await create.getByText(/请自行将链接发给合成成员甲/).waitFor()
  await page.evaluate(() => Object.defineProperty(navigator, 'clipboard', {
    configurable: true, value: { writeText: async () => { throw new Error('模拟剪贴板不可用') } },
  }))
  await btn('复制分享链接', create).click()
  await text('请手动复制已选中的链接。').waitFor()
  assert(await create.getByLabel('一次性显示的分享链接').evaluate(input =>
    input === document.activeElement && input.selectionStart === 0 && input.selectionEnd === input.value.length))
  console.log('分享控件通过：同名文件、部分目录、终止状态、次数用尽的两种撤销、取消及手动交付。')

  await open('/knowledge/' + teamId)
  await ask(teamQuestion)
  const title = page.getByRole('list', { name: '来源引用' }).getByRole('link', { name: source.name })
  await title.waitFor()
  assert.equal(await text('词法检索 · 摘取式答复').isVisible(), false)
  await text('答复方式').click()
  await text('词法检索 · 摘取式答复').waitFor()
  sourceRevoked = true
  const sourceOpened = context.waitForEvent('page')
  await title.click()
  const sourcePage = await sourceOpened
  await sourcePage.getByRole('alert').filter({ hasText: '授权已撤销' }).waitFor()
  assert.equal(await sourcePage.getByRole('heading', { name: source.name }).count(), 0)
  await sourcePage.close()
  assert.equal(await page.getByLabel('问题', { exact: true }).inputValue(), teamQuestion)
  await text('合成团队答复').waitFor()
  canReadTeamSource = false
  await open('/knowledge/' + teamId)
  await ask(teamQuestion)
  await btn('换个关键词再问').click()
  assert(await page.getByLabel('问题', { exact: true }).evaluate(field => field === document.activeElement))
  assert.equal(await page.getByRole('link', { name: source.name }).count(), 0)
  console.log('团队问答控件通过：两种来源权限、换词、按需答复方式、旧引用复核及原答复保留。')

  await open('/knowledge/' + campusId)
  await page.getByText(/清洗后的问题用于公开网页搜索/).waitFor()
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
  await ask('迟到网页')
  await delayed
  await ask('新问题')
  finishWeb()
  await text('新问题的网页摘要').waitFor()
  assert.equal(await text('迟到网页的网页').count(), 0)
  console.log('校园问答本地替身通过：两路先后到达、搜索失败、本地失败、摘要失败保留来源、切题丢弃迟到结果。')

  canManage = true
  canReadCampus = false
  await open('/knowledge/' + campusId)
  const records = page.getByRole('list', { name: '校园资料' }).getByRole('listitem')
  await records.nth(14).waitFor()
  assert.equal(await page.getByLabel('问题', { exact: true }).count(), 0)
  writes = []
  await page.getByLabel('资料分类').selectOption('办事')
  for (const state of ['PUBLISHED', 'REMOVED', 'DRAFT']) {
    await page.getByLabel('发布状态').selectOption(state)
    assert.equal(await records.count(), papers.filter(paper => paper.status === state && paper.topic === '办事').length)
  }
  await records.filter({ hasText: '合成资料 10' }).getByText('办事 · 第 10 版 · 待发布').waitFor()
  await btn('阅读成员').click()
  const account = page.getByRole('list', { name: '阅读成员' }).getByRole('listitem').filter({ hasText: employee.name })
  await btn('授予查看权', account).click()
  await account.getByText('成员编号 ' + employee.id).waitFor()
  assert.equal(writes.length, 0)
  await btn('确认授予', account).click()
  await text('已授予' + employee.name + '的查看权。').waitFor()
  assert.deepEqual(writes, [{ id: employee.id, enabled: true }])
  console.log('管理控件通过：15 条合成资料组合筛选、仅管理身份、一步进入成员、核对及提交单人成员变更。')
  assert.equal(unexpectedRequests, 0, '遇到未登记的请求')
} finally {
  await browser.close()
}
