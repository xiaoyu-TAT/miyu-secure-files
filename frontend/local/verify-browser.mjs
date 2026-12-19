/** 使用隔离 Firefox 配置验收浏览器业务闭环，沿用浏览器原生 TLS 验证。 */
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'
import { execFileSync, spawn } from 'node:child_process'
import { once } from 'node:events'
import { verifyWorkspaceBoundaries } from './verify-workspace-boundaries.mjs'

const root = fileURLToPath(new URL('../../', import.meta.url))
const origin = process.env.MIYU_HTTPS_ORIGIN ?? 'https://localhost:8443'
assert(['https://localhost:8443', 'https://127.0.0.1:9443'].includes(origin), '只访问项目本机验收地址')
const httpsDirectory = process.env.MIYU_HTTPS_DIRECTORY ?? resolve(root, 'backend/.local/https')
const evidenceDirectory = process.env.MIYU_BROWSER_EVIDENCE_DIRECTORY
const dependencyDir = process.env.MIYU_PLAYWRIGHT_DIR
const profile = process.env.MIYU_FIREFOX_PROFILE
assert(dependencyDir && profile, '请先准备独立 Playwright 依赖和已导入 CA 的 Firefox 配置')
const require = createRequire(resolve(dependencyDir, 'package.json'))
const { firefox } = require('playwright')
const manual = process.argv.includes('--manual')
if (manual) {
  // 人工验收沿用导入项目 CA 的独立配置。直接启动 Firefox，让下载面板按原名保存附件。
  // 自动化上下文会把下载截获为临时文件，因此只在下面的自动字节比对用例中使用。
  const browser = spawn(firefox.executablePath(), ['-no-remote', '-profile', profile, origin], { stdio: 'inherit' })
  const [code] = await once(browser, 'exit')
  process.exit(code ?? 1)
}
// 受控边界用例自行提供接口响应，在读取日常演示账号之前单独运行并退出。
if (process.argv.includes('--boundaries')) {
  const browser = await firefox.launchPersistentContext(profile, { headless: true })
  try { await verifyWorkspaceBoundaries(browser, origin) } finally { await browser.close() }
  process.exit(0)
}
const environment = await readFile(resolve(httpsDirectory, 'demo.env'), 'utf8')
const passwords = Object.fromEntries(environment.trim().split('\n').map((line) => line.split('=')))
// 真实密码登录含随机图形验证码。正常验收在可见的隔离窗口继续，合成边界用例仍可无头运行。
const context = await firefox.launchPersistentContext(profile, { headless: false, acceptDownloads: true })
const page = context.pages()[0] ?? await context.newPage()
const syntheticName = `browser-${randomUUID().slice(0, 8)}.docx`
const attachment = execFileSync('python3', ['-c',
  'import runpy, sys; sys.stdout.buffer.write(runpy.run_path("backend/local/https/verify.py")["archive_fixture"]("docx"))'], { cwd: root })

// 两套本机演示环境可以分别保留校园短账号和演示邮箱，显式开关优先。
const campus = process.env.MIYU_CAMPUS_ACCOUNTS === undefined ? new URL(origin).port === '8443'
  : process.env.MIYU_CAMPUS_ACCOUNTS === 'true'
const shortAccounts = { OWNER: 'jw', APPLICANT: 'js', ADMIN: 'sp', AUDITOR: 'sj', SUPERADMIN: 'gl' }
const applicantName = campus ? '商科任课教师' : '协作成员'

/** 按合成角色填入账号和密码，停在验证码输入框等待人工完成登录。退出按钮出现才开始业务断言。 */
async function login(role) {
  await page.getByRole('heading', { name: /^登录(?:企业)?工作台$/ }).waitFor()
  await page.getByLabel(/^(账号或邮箱|企业邮箱)$/).fill(campus ? shortAccounts[role] : `${role.toLowerCase()}@miyu.example`)
  await page.getByLabel('密码', { exact: true }).fill(passwords[`MIYU_DEMO_${role}`])
  await page.getByLabel('图片验证码', { exact: true }).focus()
  console.log(`请在 Firefox 窗口填写 ${role} 的图片验证码并登录，成功后自动继续验收。`)
  await page.getByRole('button', { name: '退出登录' }).waitFor({ timeout: 0 })
}

/** 等到登录页重新出现再换角色，避免上一位用户的异步页面影响下一组检查。 */
async function logout() {
  await page.getByRole('button', { name: '退出登录' }).click()
  await page.getByRole('heading', { name: /^登录(?:企业)?工作台$/ }).waitFor()
}

/** 仅在配置了验收目录时保存页面。调用点应避开凭据表单、原始邀请链接和临时凭证。 */
async function capture(name) {
  if (evidenceDirectory) await page.screenshot({ path: resolve(evidenceDirectory, `${name}.png`), fullPage: true })
}

/** 先进入收件页，再把邀请片段交给前端路由，重载后检查登录前后是否保留同一目的地。 */
async function openShareLink(fragment) {
  // 让 SPA 在登录前保留链接片段。导航请求与测试状态输出不发送令牌。
  await page.goto(`${origin}/s`)
  await page.evaluate((value) => { window.location.hash = value }, fragment)
  await page.reload()
}

/** 工作台先显示文件列表；分类样例位于上传面板的折叠区。 */
async function navigateToUpload(samples = false) {
  await page.getByRole('link', { name: '文件工作台', exact: true }).click()
  await page.getByRole('button', { name: '上传文件', exact: true }).click()
  if (samples) await page.locator('summary').filter({ hasText: '合成样例与分级建议' }).click()
}

/** 逐笔核对当前成员的单独查看授权。不能误撤同一成员的下载授权。 */
function viewGrant() {
  return page.getByRole('listitem').filter({ hasText: applicantName })
    .filter({ has: page.getByText('查看 · 有效', { exact: true }) })
}

/** 看到待审回执的同时，确认同一动作的重复提交入口已隐藏。 */
async function verifyPending() {
  const progress = page.getByRole('region', { name: '申请进度' })
  await progress.getByRole('status').filter({ hasText: '待审批' }).waitFor()
  assert.equal(await page.getByRole('button', { name: '提交申请' }).count(), 0)
}

/** 如传入密级则手动选择，否则沿用当前建议。两种路径都需显式确认。 */
async function confirmUpload(level) {
  if (level) await page.getByLabel(/^文件密级/).selectOption(level)
  await page.getByRole('checkbox', { name: '我已确认最终密级' }).check()
}

try {
  const document = await page.goto(`${origin}/`)
  assert.equal(document.status(), 200)
  const signedIn = page.getByRole('button', { name: '退出登录' })
  await page.getByLabel(/^(账号或邮箱|企业邮箱)$/).or(signedIn).first().waitFor()
  if (await signedIn.isVisible()) await logout()
  await login('OWNER')
  await navigateToUpload()
  await page.getByText('DOCX、XLSX、PPTX、ZIP仅在获准后作为附件下载。', { exact: true }).waitFor()
  // 先以两页 PDF 检查页码和翻页，再用仅允许附件下载的文件验证授权完整流程。
  const pdfName = `browser-${randomUUID().slice(0, 8)}.pdf`
  const pdf = execFileSync('python3', ['-c',
    'import runpy, sys; sys.stdout.buffer.write(runpy.run_path("backend/local/https/verify.py")["two_page_pdf"]())'], { cwd: root })
  await page.getByLabel('选择文件', { exact: true }).setInputFiles({ name: pdfName, mimeType: 'application/pdf', buffer: pdf })
  await confirmUpload('INTERNAL')
  await page.getByRole('button', { name: '上传', exact: true }).click()
  await page.getByRole('heading', { name: pdfName, exact: true }).waitFor()
  const pdfUrl = page.url()
  await page.getByRole('button', { name: '查看正文' }).click()
  await page.getByText('第 1 / 2 页', { exact: true }).waitFor()
  await page.getByRole('button', { name: '下一页' }).click()
  await page.getByText('第 2 / 2 页', { exact: true }).waitFor()
  await navigateToUpload()
  // 浏览器以通用 MIME 上传，页面仍应根据服务端检测结果展示 Office 的附件行为。
  await page.getByLabel('选择文件', { exact: true }).setInputFiles({ name: syntheticName, mimeType: 'application/octet-stream', buffer: attachment })
  await confirmUpload('INTERNAL')
  // 候选项同时显示非登录成员号。按合成名字找到唯一选项，避免把同名人员默认为第一位。
  const candidate = page.locator('#designated-applicant option').filter({ hasText: applicantName })
  await candidate.waitFor({ state: 'attached' })
  await page.locator('#designated-applicant').selectOption(await candidate.getAttribute('value'))
  await page.getByRole('button', { name: '上传', exact: true }).click()
  await page.getByRole('heading', { name: syntheticName, exact: true }).waitFor()
  const fileUrl = await page.getByLabel('申请入口链接').inputValue()
  assert.equal(new URL(fileUrl).origin, origin)
  assert.match(new URL(fileUrl).pathname, /^\/files\//)
  await logout()

  await login('APPLICANT')
  await page.goto(fileUrl)
  await page.getByRole('alert').filter({ hasText: '当前没有查看权限' }).waitFor()
  await page.getByLabel('申请权限').selectOption({ label: '仅查看' })
  await page.getByLabel('申请理由').fill('合成浏览器验收')
  await page.getByRole('button', { name: '提交申请' }).click()
  await verifyPending()
  await logout()

  await login('ADMIN')
  await page.getByRole('link', { name: '审批工作台' }).click()
  const row = page.getByRole('listitem').filter({ hasText: syntheticName })
  await row.getByRole('button', { name: /^驳回，/ }).click()
  await row.getByLabel('驳回理由').fill('请补充合成文件的使用期限')
  await row.getByRole('button', { name: '确认驳回' }).click()
  await page.getByRole('status').filter({ hasText: '已驳回' }).waitFor()
  await logout()
  await login('APPLICANT')
  await page.getByRole('link', { name: '文件工作台' }).click()
  await page.getByRole('button', { name: '我的申请', exact: true }).click()
  const rejected = page.getByRole('listitem').filter({ hasText: syntheticName }).filter({ hasText: '已驳回' })
  await rejected.getByRole('button', { name: /进度/ }).click()
  await page.getByText('请补充合成文件的使用期限', { exact: true }).waitFor()
  await page.goto(fileUrl)
  await page.getByLabel('申请理由').fill('合成文件用于本周核对')
  await page.getByRole('button', { name: '提交申请' }).click()
  await verifyPending()
  await page.reload()
  await verifyPending()
  await page.getByRole('link', { name: '查看我的申请' }).click()
  await page.getByRole('region', { name: '申请进度' }).getByText('合成文件用于本周核对', { exact: true }).waitFor()
  await logout()
  await login('ADMIN')
  await page.getByRole('link', { name: '审批工作台' }).click()
  await row.getByRole('button', { name: /^批准(?: \d+ 天)?，/ }).click()
  await page.getByRole('status').filter({ hasText: '已批准' }).waitFor()
  await logout()

  await login('APPLICANT')
  await page.goto(fileUrl)
  // 查看和下载分别审批。此时已具备查看权限，但该格式无法在线预览，下载仍需要额外授权。
  await page.getByText('此格式不支持在线预览，获准后可下载原件。', { exact: true }).waitFor()
  assert.equal(await page.getByRole('button', { name: '查看正文' }).count(), 0)
  assert.equal(await page.getByRole('button', { name: '下载文件' }).count(), 0)
  await page.getByRole('heading', { name: '申请下载权限' }).waitFor()
  await page.getByLabel('申请理由').fill('合成浏览器下载升级')
  await page.getByRole('button', { name: '提交申请' }).click()
  await verifyPending()
  assert.equal(await page.getByRole('button', { name: '下载文件' }).count(), 0)
  await logout()

  await login('ADMIN')
  await page.getByRole('link', { name: '审批工作台' }).click()
  await page.getByRole('listitem').filter({ hasText: syntheticName }).getByRole('button', { name: /^批准(?: \d+ 天)?，/ }).click()
  await page.getByRole('status').filter({ hasText: '已批准' }).waitFor()
  await logout()

  await login('APPLICANT')
  await page.goto(fileUrl)
  // 在点击前监听下载。既要收到浏览器事件，也要逐字节比对附件，避免把错误响应当成原件。
  const downloadEvent = page.waitForEvent('download')
  await page.getByRole('button', { name: '下载文件' }).click()
  const download = await downloadEvent
  assert.equal(download.suggestedFilename(), syntheticName)
  assert.deepEqual(await readFile(await download.path()), attachment)
  await logout()

  await login('OWNER')
  await page.goto(fileUrl)
  await viewGrant().getByRole('button', { name: '撤销授权' }).click()
  await page.getByRole('button', { name: '确认撤销授权' }).click()
  await page.getByRole('status').filter({ hasText: applicantName }).filter({ hasText: /已撤销.*的这项授权/ }).waitFor()
  await logout()

  await login('APPLICANT')
  await page.goto(fileUrl)
  await page.getByRole('alert').filter({ hasText: '授权已撤销' }).waitFor()
  assert.equal(await page.getByRole('button', { name: '下载文件' }).count(), 0)
  await page.getByRole('heading', { name: '申请文件权限' }).waitFor()
  await page.getByRole('link', { name: '文件工作台' }).click()
  await page.getByRole('button', { name: '我的申请', exact: true }).click()
  // 申请的历史决定仍为批准。撤销改变的是授权状态，两种信息应当能在同一回执中核对。
  const withdrawn = page.getByRole('listitem').filter({hasText: syntheticName}).filter({hasText: '此项授权已撤销'})
  await withdrawn.getByRole('button', { name: '查看进度' }).click()
  const history = page.getByRole('region', { name: '申请进度' })
  await history.getByText('已批准', { exact: true }).waitFor()
  await history.getByText('已撤销', { exact: true }).waitFor()
  await logout()

  await login('AUDITOR')
  await page.getByRole('navigation', { name: '可用工作台' }).locator('a[href="/auditor"]').click()
  await page.getByLabel('检索审计记录').fill(fileUrl.split('/').at(-1))
  await page.getByRole('button', { name: '检索' }).click()
  const downloaded = page.getByRole('row').filter({ hasText: '下载文件' }).filter({ hasText: '成功' }).first()
  await downloaded.getByText(syntheticName, { exact: true }).waitFor()
  await page.getByRole('row').filter({ hasText: '打开文件详情' }).filter({ hasText: '授权已撤销' }).first().waitFor()
  const trace = downloaded.locator('details')
  const fileNumber = trace.getByText(fileUrl.split('/').at(-1), { exact: true })
  assert.equal(await fileNumber.isVisible(), false)
  await trace.locator('summary').click()
  await fileNumber.waitFor()
  await trace.getByText('文件编号', { exact: true }).waitFor()
  await trace.locator('summary').click()
  await page.getByLabel('检索审计记录').fill(syntheticName)
  const outcome = page.getByRole('combobox', { name: /^处理结果/ })
  await outcome.selectOption('DENIED')
  await page.getByRole('button', { name: '检索', exact: true }).click()
  const deniedTrace = page.getByRole('row').filter({hasText: '授权已撤销'}).first().locator('details')
  await deniedTrace.locator('summary').click()
  await deniedTrace.getByRole('button', { name: '查看此文件的事件' }).click()
  await page.getByText('正在查看此文件的事件').waitFor()
  for (const action of ['提交权限申请', '批准权限申请', '下载文件', '撤销文件授权']) {
    await page.getByRole('row').filter({ hasText: action }).first().waitFor()
  }
  await page.getByRole('button', { name: '返回原查询' }).click()
  await deniedTrace.getByText(fileUrl.split('/').at(-1), { exact: true }).waitFor()
  assert.equal(await outcome.inputValue(), 'DENIED')
  assert.equal(await page.getByLabel('检索审计记录').inputValue(), syntheticName)
  await deniedTrace.locator('summary').click()
  if (process.env.MIYU_BROWSER_SCREENSHOT) await page.screenshot({ path: process.env.MIYU_BROWSER_SCREENSHOT, fullPage: true })
  await capture('file-audit')
  await logout()
  console.log('受信 Firefox 已通过 PDF 翻页和 DOCX 上传、仅查看状态、下载审批、附件字节比对、撤权拒绝及审计关联。')

  // 服务端自然到期，保留打开的预览并尝试下载，页面应清正文和旧动作，只反馈一次。
  await login('APPLICANT')
  const expiring = JSON.parse(execFileSync('python3', ['frontend/local/prepare-browser-expiry.py'], { cwd: root, encoding: 'utf8' }))
  await page.goto(`${origin}/files/${expiring.file}`)
  await page.getByRole('button', { name: '查看正文' }).click()
  await page.getByText('synthetic-expiry-preview', { exact: true }).waitFor()
  await new Promise(resolve => setTimeout(resolve, Math.max(0, Date.parse(expiring.expires) - Date.now() + 150)))
  await page.getByRole('button', { name: '下载文件' }).click()
  await page.getByRole('heading', { name: '申请文件权限' }).waitFor()
  assert.equal(await page.getByRole('alert').filter({hasText:'授权已到期'}).count(), 1)
  assert.equal(await page.locator('.preview-text, .preview-image').count(), 0)
  assert.equal(await page.getByRole('button', { name: '下载文件' }).count(), 0)
  await logout()
  console.log('真实短期授权自然到期后，旧预览和下载入口已清除，页面仅显示一次到期原因。')

  await login('OWNER')
  await page.goto(pdfUrl)
  // 同一邀请分别用未受邀、受邀、已被撤销邀请的身份打开，验证收件范围和仅预览限制。
  const create = page.getByRole('region', { name: '创建指定收件人分享' })
  await create.getByRole('button', { name:'设置限时邀请' }).click()
  await create.getByRole('checkbox', { name: applicantName }).check()
  await create.getByLabel('最多领取次数').fill('2')
  await create.getByRole('button', { name: '创建分享', exact: true }).click()
  await page.getByText('指定收件人分享已创建。', { exact: true }).waitFor()
  const shared = new URL(await page.getByLabel('一次性显示的分享链接').inputValue())
  assert.ok(shared.origin === origin && shared.pathname === '/s' && shared.hash.length === 44)
  await logout()

  await openShareLink(shared.hash)
  await login('AUDITOR')
  await page.getByRole('alert').filter({ hasText: '当前账号未受邀' }).waitFor()
  await logout()
  await login('APPLICANT')
  await page.getByRole('button', { name: '领取访问权限' }).click()
  await page.getByRole('heading', { name: pdfName, exact: true }).waitFor()
  await page.getByRole('button', { name: '预览分享文件' }).click()
  await page.getByRole('img', { name: '分享文件预览' }).waitFor()
  await page.getByRole('button', { name: '下一页' }).click()
  await page.getByText('第 2 / 2 页', { exact: true }).waitFor()
  assert.equal(await page.getByRole('button', { name: '下载分享文件' }).count(), 0)
  await logout()

  await login('OWNER')
  await page.getByRole('link', { name: '我的分享', exact: true }).click()
  await page.getByRole('listitem').filter({ hasText: pdfName }).getByRole('button', { name: '管理分享' }).click()
  await page.getByRole('button', { name: '撤销此人邀请' }).click()
  await page.getByRole('button', { name: '确认撤销邀请' }).click()
  await page.getByText(/已撤销.*的邀请/).waitFor()
  await logout()
  await openShareLink(shared.hash)
  await login('APPLICANT')
  await page.getByRole('alert').filter({ hasText: '此账号的分享邀请已撤销' }).waitFor()
  await logout()
  console.log('受信 Firefox 已通过指定收件人分享创建、登录后接收、非受邀拒绝、仅预览翻页和撤邀请拒绝。')

  await login('OWNER')
  await navigateToUpload(true)
  // 服务器能力随工作台的首批请求返回。等待其渲染后再选择本机或固定模拟验收。
  await page.getByText('DOCX、XLSX、PPTX、ZIP仅在获准后作为附件下载。', { exact: true }).waitFor()
  const modelControls = page.getByRole('group', { name: '本机模型（仅合成 TXT）' })
  if (await modelControls.isVisible()) {
    await verifyLocalModel()
    await logout()
    console.log('受信 Firefox 已验证真实本机模型、两个合成 TXT 的不同密级、人工确认、切换与过期，以及普通文件手动定级。')
  } else {
    await verifyMockClassification()
    await logout()
    console.log('受信 Firefox 已验证合成建议、文件切换清除旧结果、采用后的人工确认、手动覆盖与不可用后成功上传。')
  }
  await verifyKnowledgeIfEnabled()
} finally {
  await context.close()
}

/** 先读取当前账号可用的知识库。团队资料核对原件引用，报销示例另行覆盖审批、撤权与审计追踪。 */
async function verifyKnowledgeIfEnabled() {
  const membership = page.waitForResponse((response) => new URL(response.url()).pathname === '/api/v1/knowledge-bases')
  await login('OWNER')
  const ranges = await (await membership).json()
  if (ranges.length === 0) {
    await logout()
    return
  }
  const knowledge = page.getByRole('link', { name: '团队知识库', exact: true })
  // 两套实例的资料与成员范围不同。日常工作台从本人目录取样，再核对答复引用的版本。
  if (ranges.some(item => item.id === 'campus-team' && item.canRead)) {
    await knowledge.click()
    const directory = page.getByRole('region', { name: '可查资料' })
    const first = directory.getByRole('listitem').first()
    const link = first.getByRole('link')
    await link.waitFor()
    const expected = await link.getAttribute('href')
    await first.getByRole('button').click()
    await page.getByRole('button', { name: '提问', exact: true }).click()
    const citation = page.getByRole('list', { name: '来源引用' }).getByRole('link')
    await citation.waitFor()
    assert.equal(await citation.getAttribute('href'), expected)
    await logout()
    return
  }
  if (!ranges.some(item => item.id === 'reimbursement-demo' && item.canRead)) { await logout(); return }
  const title = '合成报销材料清单.txt'
  const expectedGeneration = process.env.MIYU_VERIFY_SEMANTIC_GENERATION
  const question = expectedGeneration ? '垫付费用后要准备什么凭证？' : '报销需要哪些材料？'
  const noEvidence = page.getByText('当前可用资料不足，无法确认。', { exact: true })
  const answer = page.getByRole('list', { name: '答复条目' })
  const sources = page.getByRole('list', { name: '来源引用' })
  const ref = sources.getByRole('link', { name: title, exact: true })

  /** 向当前知识库提交指定问题，默认复用相同问题以比较不同账号的授权结果。 */
  async function ask(text = question) {
    await page.getByLabel('问题', { exact: true }).fill(text)
    await page.getByRole('button', { name: '提问', exact: true }).click()
  }

  await knowledge.click()
  await page.getByRole('heading', { name: '合成报销知识库' }).waitFor()
  await ask()
  await answer.getByText(expectedGeneration === 'stub' ? '请准备合成申请单、合成收据及项目编号 ZX-42。' : '项目编号 ZX-42',
    { exact: true }).waitFor()
  if (expectedGeneration) {
    const label = expectedGeneration === 'stub' ? '生成适配验收（本机替身）' : '已回退为摘取式答复'
    await page.locator('summary').filter({ hasText: '答复方式' }).click()
    await page.getByText('本机语义检索 · ' + label, { exact: true }).waitFor()
    console.log('受信 Firefox 已核对语义召回与模式标记，' + label + '。')
  }
  await capture('knowledge-authorized')
  const oldCitation = new URL(await ref.getAttribute('href'), origin).href
  // 本机独立报销样例沿用普通文件入口。企业团队入口的版本限定见 verify-enterprise.mjs。
  const requestAddress = origin + new URL(oldCitation).pathname
  assert(requestAddress === oldCitation)
  await page.goto(`${origin}/knowledge/another-scope`)
  await page.waitForURL(url => url.pathname !== '/knowledge/another-scope')
  assert.equal(await sources.count(), 0)
  assert.equal(await answer.count(), 0)
  await knowledge.click()
  await page.getByRole('heading', { name: '合成报销知识库' }).waitFor()
  assert.equal(await answer.count(), 0)
  await logout()
  assert.equal(await sources.count(), 0)

  await login('APPLICANT')
  await knowledge.click()
  await ask()
  await noEvidence.waitFor()
  assert.equal(await sources.count(), 0)
  assert.equal(await answer.count(), 0)
  await ask('报销受理时间是什么时候？')
  await answer.getByText('每周二上午受理', { exact: true }).waitFor()
  await page.goto(requestAddress)
  await page.getByLabel('申请权限').selectOption({ label: '仅查看' })
  await page.getByLabel('申请理由').fill('合成知识库浏览器验收')
  await page.getByRole('button', { name: '提交申请' }).click()
  await verifyPending()
  await logout()

  await login('ADMIN')
  await page.getByRole('link', { name: '审批工作台' }).click()
  await page.getByRole('listitem').filter({ hasText: title }).getByRole('button', { name: /^批准(?: \d+ 天)?，/ }).click()
  await page.getByRole('status').filter({ hasText: '已批准' }).waitFor()
  await logout()
  await login('APPLICANT')
  await knowledge.click()
  await ask()
  await ref.waitFor()
  assert.equal(new URL(await ref.getAttribute('href'), origin).href, oldCitation)
  await logout()

  await login('OWNER')
  await page.goto(oldCitation)
  await viewGrant().getByRole('button', { name: '撤销授权' }).click()
  await page.getByRole('button', { name: '确认撤销授权' }).click()
  await page.getByRole('status').filter({ hasText: applicantName }).filter({ hasText: /已撤销.*的这项授权/ }).waitFor()
  await logout()
  await login('APPLICANT')
  await knowledge.click()
  const reply = page.waitForResponse((response) => new URL(response.url()).pathname.endsWith('/reimbursement-demo/questions'))
  await ask()
  const denied = await (await reply).json()
  await noEvidence.waitFor()
  assert.equal(await sources.count(), 0)
  await capture('knowledge-revoked')
  await page.goto(requestAddress)
  await page.getByRole('alert').filter({ hasText: '授权已撤销' }).waitFor()
  assert.equal(await page.getByRole('button', { name: '查看正文' }).count(), 0)
  await logout()

  await login('AUDITOR')
  await page.getByRole('navigation', { name: '可用工作台' }).locator('a[href="/auditor"]').click()
  await page.getByLabel('检索审计记录').fill(denied.requestId)
  await page.getByRole('button', { name: '检索' }).click()
  const audited = page.getByRole('row').filter({ hasText: '知识库提问' }).filter({ hasText: '未找到可用于回答的资料' })
  await audited.waitFor()
  await audited.getByText('合成报销知识库', { exact: true }).waitFor()
  await audited.locator('summary').click()
  await audited.getByText(denied.requestId, { exact: true }).waitFor()
  assert.equal(await audited.getByText(/资料 \d+ (版本)?编号/).count(), 0)
  await logout()
  console.log('受信 Firefox 已验证团队知识库同题按权限呈现、换账号清屏、撤权后无引用、旧引用拒绝及审计。')
}

/** 使用内置样例核对本机分级、转为普通文件后的手动确认以及建议到期后的状态。 */
async function verifyLocalModel() {
  const classifierPath = '**/api/v1/file-classification-suggestions'
  const fileInput = page.getByLabel('选择文件', { exact: true })
  const level = page.getByLabel(/^文件密级/)
  const analyze = page.getByRole('button', { name: '用本机模型分析' })
  const use = page.getByRole('button', { name: '采用建议' })
  const upload = page.getByRole('button', { name: '上传', exact: true })
  const fixture = page.getByLabel(/^合成 TXT 样例/)
  const ready = page.getByText(/^已载入 .*\.txt$/)
  /** 等待指定样例载入，返回页面显示的文件名，以便核对随后打开的上传详情。 */
  async function load(id) {
    await fixture.selectOption(id)
    await page.getByRole('button', { name: '载入合成 TXT' }).click()
    await ready.waitFor()
    return (await ready.textContent()).trim().slice('已载入 '.length)
  }

  const publicName = await load('PUBLIC_NOTICE')
  const networkCall = page.waitForRequest(classifierPath)
  await analyze.click()
  assert.deepEqual((await networkCall).postDataJSON(), { fixtureId: 'PUBLIC_NOTICE' })
  await page.getByText(/建议密级 公开/).waitFor()
  await page.getByText('模型 miyu-zh-v1', { exact: true }).waitFor()
  await capture('local-classifier')
  assert.equal(await level.inputValue(), '')
  await use.click()
  assert.equal(await level.inputValue(), 'PUBLIC')
  assert.equal(await upload.isDisabled(), true)
  await confirmUpload()
  await upload.click()
  await page.getByRole('heading', { name: publicName, exact: true }).waitFor()

  await navigateToUpload(true)
  await load('CONFIDENTIAL_RECORD')
  await analyze.click()
  await page.getByText(/建议密级 机密/).waitFor()
  await use.click()
  assert.equal(await level.inputValue(), 'CONFIDENTIAL')
  const manualName = `browser-local-model-manual-${randomUUID().slice(0, 8)}.txt`
  await fileInput.setInputFiles({ name: manualName, mimeType: 'text/plain', buffer: Buffer.from('另一份普通合成文件') })
  assert.equal(await analyze.count(), 0)
  assert.equal(await use.count(), 0)
  assert.equal(await level.inputValue(), '')
  await confirmUpload('INTERNAL')
  await upload.click()
  await page.getByRole('heading', { name: manualName, exact: true }).waitFor()

  await navigateToUpload(true)
  await page.clock.install()
  await load('RESTRICTED_POLICY')
  await analyze.click()
  await page.getByText(/建议密级 高度机密/).waitFor()
  await use.click()
  await confirmUpload()
  assert.equal(await upload.isEnabled(), true)
  await page.clock.fastForward(121_000)
  await page.getByText(/本机模型建议已过期/).waitFor()
  assert.equal(await upload.isDisabled(), true)
  assert.equal(await level.inputValue(), '')
}

/** 按固定样例检查采用建议、改选文件和服务不可用时的手动处理路径。 */
async function verifyMockClassification() {
  const pick = async (suffix) => {
    const name = `browser-classification-${randomUUID().slice(0, 8)}-${suffix}.txt`
    await page.getByLabel('选择文件', { exact: true }).setInputFiles({ name, mimeType: 'text/plain', buffer: Buffer.from('合成验收正文') })
    return name
  }
  const chooseSample = (sample) => page.getByLabel('演示场景').selectOption(sample)
  const requestSuggestion = () => page.getByRole('button', { name: '获取分级建议' }).click()
  const choice = page.getByLabel(/^文件密级/)
  const uploadButton = page.getByRole('button', { name: '上传', exact: true })
  const suggestionPath = '**/api/v1/file-classification-suggestions'

  const adoptedName = await pick('adopt')
  await chooseSample('CONFIDENTIAL_RECORD')
  const outbound = page.waitForRequest(suggestionPath)
  await requestSuggestion()
  assert.deepEqual((await outbound).postDataJSON(), { sample: 'CONFIDENTIAL_RECORD' })
  await page.getByText(/建议密级 机密/).waitFor()
  assert.equal(await choice.inputValue(), '')
  await page.getByRole('button', { name: '采用建议' }).click()
  assert.equal(await choice.inputValue(), 'CONFIDENTIAL')
  assert.equal(await uploadButton.isDisabled(), true)
  await confirmUpload()
  await uploadButton.click()
  await page.getByRole('heading', { name: adoptedName, exact: true }).waitFor()
  await page.getByLabel('文件信息').getByText(/· 机密 ·/).waitFor()

  await navigateToUpload(true)
  await pick('discard')
  await chooseSample('CONFIDENTIAL_RECORD')
  let releaseResponse
  const resume = new Promise((resolve) => { releaseResponse = resolve })
  let settleResponse
  const settled = new Promise((resolve) => { settleResponse = resolve })
  await page.route(suggestionPath, async (route) => {
    try {
      const upstream = await route.fetch()
      await resume
      await route.fulfill({ response: upstream })
      settleResponse()
    } catch (error) {
      // 改选文件会主动中止浏览器请求。路由已关闭时仍结束测试等待。
      settleResponse(error)
    }
  }, { times: 1 })
  const pending = page.waitForRequest(suggestionPath)
  await requestSuggestion()
  await pending
  await page.getByText(/正在获取本地模拟建议/).waitFor()
  let fallbackName
  try {
    fallbackName = await pick('fallback')
  } finally {
    releaseResponse()
  }
  await settled
  assert.equal(await page.getByRole('button', { name: '采用建议' }).count(), 0)
  assert.equal(await choice.inputValue(), '')
  assert.equal(await page.getByLabel('演示场景').inputValue(), '')

  await chooseSample('UNAVAILABLE')
  await requestSuggestion()
  await page.getByText('暂时无法给出建议，请手动选择文件密级。', { exact: true }).waitFor()
  await confirmUpload('INTERNAL')
  await uploadButton.click()
  await page.getByRole('heading', { name: fallbackName, exact: true }).waitFor()
  await page.getByLabel('文件信息').getByText(/· 内部 ·/).waitFor()

  await navigateToUpload(true)
  const overrideName = await pick('override')
  await chooseSample('PUBLIC_NOTICE')
  await requestSuggestion()
  await page.getByText(/建议密级 公开/).waitFor()
  await page.getByRole('button', { name: '采用建议' }).click()
  await confirmUpload('RESTRICTED')
  await uploadButton.click()
  await page.getByRole('heading', { name: overrideName, exact: true }).waitFor()
  await page.getByLabel('文件信息').getByText(/· 高度机密 ·/).waitFor()
  assert.equal(await page.getByRole('heading', { name: '创建指定收件人分享' }).count(), 0)
}
