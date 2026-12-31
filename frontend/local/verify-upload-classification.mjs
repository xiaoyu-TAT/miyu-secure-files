/**
 * 上传与分级的独立 Firefox 回归。先构建前端，再设置 MIYU_PLAYWRIGHT_DIR 并运行本文件。
 * 可用 MIYU_FRONTEND_DIST 指定独立产物，MIYU_BROWSER_EVIDENCE_DIRECTORY 指定截图目录。
 * 建议先读用例表，再看 UploadPage 和 installRoutes。每个用例使用新的页面及合成响应，
 * 整个上下文拦截所有请求，不连接日常服务、真实推理或数据库，也不证明 HTTPS 证书有效。
 * 标准输出仅写去敏汇总。失败时退出码非零，禁止打印原始请求、响应、文件或浏览器跟踪。
 */
import { createHash, randomUUID } from 'node:crypto'
import { mkdir, readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { release } from 'node:os'
import { extname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { workspaceTotals } from './workspace-fixtures.mjs'

const root = fileURLToPath(new URL('../../', import.meta.url))
const dist = process.env.MIYU_FRONTEND_DIST ?? resolve(root, 'frontend/dist')
const screenshots = process.env.MIYU_BROWSER_EVIDENCE_DIRECTORY
const require = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR ?? root, 'package.json'))
const { firefox } = require('playwright')
const origin = 'https://upload-workspace.test'
const uuid = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0')
const folder = { id: uuid(30), name: '合成归档目录' }
const levels = {
  PUBLIC_NOTICE: ['PUBLIC', '公开', '合成展馆公告'],
  INTERNAL_GUIDE: ['INTERNAL', '内部', '合成员工工作指引'],
  CONFIDENTIAL_RECORD: ['CONFIDENTIAL', '机密', '合成客户业务记录'],
  RESTRICTED_POLICY: ['RESTRICTED', '高度机密', '合成安全保管说明'],
}
const fallback = '暂时无法给出建议，请手动选择文件密级。'
// 第 180 个 UTF-16 单元恰好是扩展汉字的高代理项。裁半会在 URL 编码时变成替代字符。
const longPrefix = '合成' + 'x'.repeat(177)
const longName = longPrefix + '𠮷-核对.txt'
const file = (name = '合成材料.txt', text = '合成内容') => ({ name, mimeType: 'text/plain', buffer: Buffer.from(text) })
const button = (page, name) => page.getByRole('button', { name, exact: true })
const controls = []
const scenario = (id, expected, run, mode = 'model') => controls.push({ id, expected, run, mode })

/** 异常只包含预设检查点，诊断时不把实际回执或浏览器上下文写进证据。 */
class CheckFailed extends Error {}
function check(ok, label) {
  if (!ok) throw new CheckFailed(label)
}

/** 在接口端暂存响应。调用者可在看到请求后切换文件、目录或账号，再放行该次响应。 */
function hold() {
  let resume
  const wait = new Promise(resolve => { resume = resolve })
  return { wait, resume }
}

/** 每个场景的状态独立。业务编号、样本正文和上传表单仅在本次上下文内存中参与断言。 */
async function installRoutes(context, state, mode) {
  const model = mode === 'model'
  await context.route('**/*', async route => {
    const req = route.request()
    const url = new URL(req.url())
    if (url.origin !== origin) { state.unexpected++; return route.abort() }
    if (!url.pathname.startsWith('/api/v1/')) {
      const asset = /^\/assets\/[\w.-]+$/.test(url.pathname) ? url.pathname.slice(1) : 'index.html'
      const contentType = { '.html':'text/html', '.js':'application/javascript', '.css':'text/css', '.svg':'image/svg+xml', '.webp':'image/webp' }[extname(asset)]
      return route.fulfill({ body: await readFile(resolve(dist, asset)), contentType })
    }
    const path = url.pathname.slice('/api/v1'.length)
    const json = (json, status = 200) => route.fulfill({ json, status })
    const owner = { id: uuid(state.actor), name: state.actor === 1 ? '合成上传人' : '合成接替人' }
    const page = items => ({ items, page: 1, size: 20, total: items.length })
    if (path === '/auth/captcha' && state.challengeImage) {
      return json({ challengeId: uuid(71), image: state.challengeImage, expiresIn: 120 })
    }
    if (path === '/auth/login' && state.challengeImage) {
      const input = req.postDataJSON()
      if (state.actor !== 2 || input.loginName !== 'member@example.test'
        || input.captchaId !== uuid(71) || input.captchaAnswer !== 'B6K2') {
        state.unexpected++
        return json({ code: 'INVALID_CAPTCHA' }, 400)
      }
      state.signedIn = true
      return json({ accessToken: randomUUID(), mustChangePassword: false })
    }
    if (path === '/auth/refresh') return json({ accessToken: randomUUID(), mustChangePassword: false })
    if (path === '/me') return json({ ...owner, email: 'demo@example.test', roleCodes: ['EMPLOYEE'], roleNames: ['资料员'],
      menus: ['FILES'], permissions: state.allowed ? ['MANAGE_FILES', 'UPLOAD_FILES'] : ['MANAGE_FILES'] })
    if (path === '/workspace/request-notices') return json({ items: [], page: 1, size: 5, total: 0 })
    if (path === '/dashboard') return json({ asOf: new Date().toISOString(), availableRequests: 0, pendingReviews: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
    if (path === '/workspace/summary') return json(workspaceTotals(url.searchParams.get('scope'), []))
    if (path === '/access-requests') return json(page([]))
    if (path === '/directory/users') return json([{ id: uuid(3), name: '合成申请人', memberCode: 'M000003' }])
    if (path === '/file-capabilities') return json({ allowedExtensions: ['txt'], attachmentOnlyExtensions: [], maxUploadBytes: 20000000,
      quotaBytes: 200000000, classificationDemoAvailable: mode === 'mock', localClassificationEnabled: model })
    if (path === '/folders/' + folder.id + '/path') return json([folder])
    if (path.startsWith('/file-classification-fixtures/')) {
      const id = path.split('/').at(-1)
      state.loaded.push(id)
      const gate = state.fixtureGate
      state.fixtureGate = undefined
      if (gate) await gate.wait
      return json(state.fixture ?? { name: levels[id][2] + '.txt', text: '仅用于回归的内置合成样例' })
    }
    if (path === '/file-classification-suggestions') {
      const data = req.postDataJSON()
      const id = model ? data.fixtureId : data.sample
      if (req.method() !== 'POST' || Object.keys(data).length !== 1 || !(Object.hasOwn(levels, id) || (!model && id === 'UNAVAILABLE'))) {
        state.unexpected++
        return json({}, 400)
      }
      state.requested.push(id)
      const gate = state.suggestionGate
      state.suggestionGate = undefined
      const override = state.override
      if (gate) await gate.wait
      const available = id !== 'UNAVAILABLE'
      return json({ requestId: uuid(50 + state.requested.length), source: model ? 'LOCAL_MODEL' : 'LOCAL_MOCK',
        status: available ? 'AVAILABLE' : 'UNAVAILABLE', suggestedSecurityLevel: available ? levels[id][0] : null,
        reason: available ? '合成类别说明' : fallback, modelVersion: model ? 'miyu-zh-v1' : null,
        expiresAt: model ? new Date(Date.now() + 120000).toISOString() : null, ...override }, state.suggestionStatus)
    }
    if (path === '/files' && req.method() === 'POST') {
      // 解析真正发出的 multipart 字段。只记录枚举及是否带号，任何文件名、正文都不进 JSON。
      const body = await new Response(req.postDataBuffer(), { headers: { 'content-type': req.headers()['content-type'] } }).formData()
      const item = body.get('file')
      const receipt = { kind: 'FILE', owner, name: item.name, sizeBytes: item.size, id: uuid(90 + state.posts.length),
        securityLevel: body.get('securityLevel'), parentId: body.get('parentId'), requestApplicantId: body.get('requestApplicantId'),
        updatedAt: new Date().toISOString(), permissions: ['VIEW', 'DOWNLOAD'], previewAvailable: false }
      const status = state.uploadStatuses.shift() ?? 201
      state.posts.push({ receipt, reference: body.get('classificationRequestId'), status })
      const gate = state.uploadGate
      state.uploadGate = undefined
      if (gate) await gate.wait
      if (state.scanResponses && status === 503) return json({ code: 'FILE_SCAN_UNAVAILABLE', message: '文件安全检测暂不可用，未保存。请稍后重试。' }, status)
      if (state.scanResponses && status === 422) return json({ code: 'FILE_THREAT_DETECTED', message: '文件未通过安全检测，已阻止保存。请联系平台管理员。' }, status)
      if (status === 422) return json({ code: 'CLASSIFICATION_REFERENCE_INVALID', message: '请重新分析或手动选择密级。' }, status)
      if (status === 409) return json({ code: 'NAME_CONFLICT', message: '当前目录中有同名文件。' }, status)
      if (status === 201) return json(receipt, status)
      return json({ code: 'TEST_RESPONSE', message: '合成回执异常。' }, status)
    }
    if (path === '/files') {
      const term = url.searchParams.get('q')
      if (term) {
        state.inspections.push({ term, parent: url.searchParams.get('parentId'), scope: url.searchParams.get('scope'), kind: url.searchParams.get('kind') })
        if (term.length > 180) return json({ code: 'INVALID_INPUT', message: '查询内容过长。' }, 400)
        return json(page((state.candidates ?? []).filter(row => row.name.includes(term))))
      }
      return json(page(url.searchParams.has('parentId') ? [] : [{ ...folder, kind: 'FOLDER', owner, permissions: [] }]))
    }
    const saved = state.posts.find(post => path === '/files/' + post.receipt.id)
    if (saved) return json(saved.receipt)
    if (req.method() !== 'GET') state.unexpected++
    return json({ code: 'NOT_FOUND' }, 404)
  })
}

/** 只用界面动作定位表单。目录切换经过 Vue Router，确保能复现关闭后仍复用上传面板的情况。 */
class UploadPage {
  constructor(page, state) {
    this.page = page
    this.state = state
    this.panel = page.getByRole('region', { name: '上传文件', exact: true })
    this.input = page.getByLabel('选择文件', { exact: true })
    this.choice = page.getByLabel(/^合成 TXT 样例/)
    this.level = page.getByLabel(/^文件密级/)
    this.confirm = page.getByRole('checkbox', { name: '我已确认最终密级' })
    this.adopt = button(page, '采用建议')
    this.submit = button(page, '上传')
    this.loadButton = button(page, '载入合成 TXT')
    this.analyze = button(page, '用本机模型分析')
  }

  async open() {
    await button(this.page, '上传文件').click()
    await this.panel.getByText(/单个文件上限/).waitFor()
  }

  async tools() {
    const summary = this.panel.getByText('合成样例与分级建议', { exact: true })
    if (!await summary.evaluate(el => el.parentElement.open)) await summary.click()
  }

  async move(inside = true) {
    await button(this.page, '关闭上传').click()
    if (inside) await this.page.getByRole('link', { name: folder.name, exact: true }).click()
    else await this.page.getByRole('navigation', { name: '当前位置' }).getByRole('link', { name: '我的空间' }).click()
    await this.page.waitForURL(url => url.searchParams.has('folder') === inside)
    await this.open()
    if (!await this.page.getByRole('region', { name: '上传清单' }).count()) {
      await this.panel.getByText('保存到 ' + (inside ? folder.name : '我的空间'), { exact: true }).waitFor()
    }
  }

  async load(id = 'PUBLIC_NOTICE') {
    await this.tools()
    await this.choice.selectOption(id)
    await this.loadButton.click()
    await this.analyze.waitFor()
    check(!this.state.requested.length, '领取样例时自动发起了分析')
  }

  async mock(id = 'CONFIDENTIAL_RECORD') {
    await this.input.setInputFiles(file())
    await this.tools()
    await this.page.getByLabel('演示场景').selectOption(id)
    await button(this.page, '获取分级建议').click()
  }

  async manual(level = 'INTERNAL') {
    await this.level.selectOption(level)
    await this.confirm.check()
  }

  async saved(expected, linked = false) {
    const count = this.state.posts.length
    await this.submit.click()
    await this.page.waitForURL('**/files/*')
    const post = this.state.posts[count]
    check(this.state.posts.length === count + 1 && post.receipt.securityLevel === expected, '提交次数或最终密级异常')
    check(post.reference === (linked ? uuid(51) : null), '提交的建议编号与当前选择不符')
  }

  async capture(name) {
    if (!screenshots) return
    // 仅为截图增加可视高度，避免 Firefox 拼接长元素时把视口外的固定跳转链接叠到内容上。
    // 窄屏宽度及实际溢出检查已经在原视口完成，不隐藏、不改写页面元素。
    const viewport = this.page.viewportSize()
    await this.page.setViewportSize({ ...viewport, height: 1750 })
    await this.page.evaluate(() => window.scrollTo(0, 0))
    await this.panel.screenshot({ path: resolve(screenshots, name + '.png'), animations: 'disabled' })
    await this.page.setViewportSize(viewport)
  }
}

// 四个返回值均由脚本固定，检查浏览器动作与实际表单。此处不计模型推理成功率。
for (const [index, [id, [level, name]]] of Object.entries(levels).entries()) {
  scenario('C1-0' + (index + 1), name + '建议只填值，独立确认后提交最终密级', async ui => {
    await ui.load(id)
    await ui.analyze.click()
    await ui.panel.getByText(new RegExp('建议密级 ' + name)).waitFor()
    check(ui.state.requested.join() === id && await ui.level.inputValue() === '', '请求编号错误或自动选择了建议')
    await ui.adopt.click()
    check(await ui.level.inputValue() === level && !await ui.confirm.isChecked() && await ui.submit.isDisabled(), '采用后未等待显式确认')
    await ui.confirm.check()
    const override = id === 'PUBLIC_NOTICE'
    if (override) {
      await ui.level.selectOption('RESTRICTED')
      check(!await ui.confirm.isChecked() && await ui.submit.isDisabled(), '更改采用值未撤销确认')
      await ui.confirm.check()
    }
    await ui.saved(override ? 'RESTRICTED' : level, true)
  })
}

scenario('C1-05', '说明合成类别用途、采用仍须确认，窄屏无横向溢出', async ui => {
  await ui.load('CONFIDENTIAL_RECORD')
  await ui.analyze.click()
  await ui.adopt.waitFor()
  await ui.capture('classification-model')
  const text = await ui.panel.innerText()
  check(/获准|授权成员|限指定成员/.test(text) && /采用.+确认/.test(text), '缺少用途说明或采用后确认提示')
  check(!text.includes('合成类别说明'), '直接回显非预置自由文本')
  await ui.page.setViewportSize({ width: 320, height: 800 })
  check(await ui.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), '窄屏溢出')
  await ui.capture('classification-narrow')
})
scenario('C1-06', '固定模拟仅发场景编号，保留手工改选', async ui => {
  await ui.mock()
  await ui.adopt.waitFor()
  check(ui.state.requested.join() === 'CONFIDENTIAL_RECORD' && !ui.state.loaded.length, '固定模拟泄露文件或误用样例')
  await ui.capture('classification-mock')
  await ui.manual('PUBLIC')
  await ui.saved('PUBLIC', true)
}, 'mock')
scenario('C1-07', '关闭分级能力时普通文件仍可手动上传，零建议请求', async ui => {
  await ui.input.setInputFiles(file())
  await ui.manual()
  await ui.capture('classification-manual')
  await ui.saved('INTERNAL')
  check(!ui.state.requested.length && !ui.state.loaded.length, '手工流程错误发起模型请求')
}, 'manual')

scenario('C2-01', '原目录收起保留草稿，进入子目录清空原建议、申请人、密级与确认', async ui => {
  await ui.load()
  await ui.analyze.click()
  await ui.adopt.click()
  await ui.confirm.check()
  await ui.page.getByLabel('指定申请人', { exact: true }).selectOption(uuid(3))
  await button(ui.page, '关闭上传').click()
  await ui.open()
  check(await ui.confirm.isChecked(), '同目录收起丢失草稿')
  await ui.move()
  await ui.capture('classification-folder')
  check(!await ui.confirm.isChecked() && await ui.submit.isDisabled(), '跨目录仍可按原确认直接提交')
  check(!await ui.adopt.count() && !await ui.analyze.count() && await ui.level.inputValue() === '', '跨目录保留了旧文件建议')
  check(await ui.page.getByLabel('指定申请人', { exact: true }).inputValue() === '', '跨目录保留旧申请人')
  await ui.input.setInputFiles(file())
  await ui.manual()
  await ui.saved('INTERNAL')
  check(ui.state.posts[0].receipt.parentId === folder.id, '新文件没有提交到新目录')
})
scenario('C2-02', '目录切换使尚未完成的样例领取失效', async ui => {
  await ui.tools()
  const gate = ui.state.fixtureGate = hold()
  const started = ui.page.waitForRequest('**/file-classification-fixtures/*')
  await ui.choice.selectOption('PUBLIC_NOTICE')
  await ui.loadButton.click()
  await started
  try { await ui.move() } finally { gate.resume() }
  await ui.page.waitForFunction(() => !document.querySelector('input[type=file]').disabled)
  check(!await ui.analyze.count() && await ui.choice.inputValue() === '', '旧目录领取的合成样例进入了新目录')
})
scenario('C2-03', '目录切换使在途建议及编号失效', async ui => {
  await ui.load()
  const gate = ui.state.suggestionGate = hold()
  const started = ui.page.waitForRequest('**/file-classification-suggestions')
  await ui.analyze.click()
  await started
  try { await ui.move() } finally { gate.resume() }
  await ui.panel.getByText(/正在用本机模型分析/).waitFor({ state: 'hidden' })
  check(!await ui.adopt.count() && !await ui.analyze.count(), '在途建议跨目录回写')
})
scenario('C2-04', '等待时先确认手工级别，迟到响应不得展示或附号', async ui => {
  await ui.load()
  const gate = ui.state.suggestionGate = hold()
  const started = ui.page.waitForRequest('**/file-classification-suggestions')
  await ui.analyze.click()
  await started
  try { await ui.manual('CONFIDENTIAL') } finally { gate.resume() }
  await ui.panel.getByText(/正在用本机模型分析/).waitFor({ state: 'hidden' })
  check(await ui.confirm.isChecked() && await ui.level.inputValue() === 'CONFIDENTIAL', '人工确认值被改动')
  const late = await ui.adopt.count()
  await ui.saved('CONFIDENTIAL')
  check(!late, '迟到结果仍然可采用')
})
scenario('C2-05', '重新选择同名但不同内容的文件仍须重新确认', async ui => {
  await ui.mock()
  await ui.adopt.click()
  await ui.confirm.check()
  await ui.input.setInputFiles(file('合成材料.txt', '合成正文已更新'))
  check(!await ui.adopt.count() && !await ui.confirm.isChecked() && await ui.level.inputValue() === '', '同名重选错误地保留建议或确认')
  await ui.manual()
  await ui.saved('INTERNAL')
}, 'mock')
scenario('C2-06', '更换合成样例选项后旧样例不能继续分析或提交', async ui => {
  await ui.load()
  await ui.analyze.click()
  await ui.adopt.click()
  await ui.confirm.check()
  await ui.choice.selectOption('INTERNAL_GUIDE')
  check(!await ui.adopt.count() && !await ui.analyze.count() && !await ui.confirm.isChecked(), '样例选项与可提交文件不一致')
})
scenario('C2-07', '重验身份后旧表单及在途建议不得进入新账号', async ui => {
  await ui.load()
  const gate = ui.state.suggestionGate = hold()
  const started = ui.page.waitForRequest('**/file-classification-suggestions')
  await ui.analyze.click()
  await started
  // /me 发现身份变化必须清除旧工作台。用合成图片和回执在原标签页完成新账号登录，
  // 不靠重新加载页面取消旧请求，仍让迟到的建议在新表单打开后返回。
  ui.state.challengeImage = await ui.page.evaluate(() => {
    const canvas = document.createElement('canvas')
    canvas.width = 112
    canvas.height = 36
    const pen = canvas.getContext('2d')
    pen.font = '24px monospace'
    pen.fillText('B6K2', 12, 27)
    return canvas.toDataURL('image/png')
  })
  ui.state.actor = 2
  try {
    await ui.page.evaluate(() => window.dispatchEvent(new Event('focus')))
    await ui.page.getByText('会话已失效，请重新登录。').waitFor()
    check(!await ui.panel.count() && !ui.state.signedIn, '身份变化后仍展示原上传表单或自动登录')
    await ui.page.getByLabel('账号或邮箱').fill('member@example.test')
    await ui.page.getByLabel('密码', { exact: true }).fill('synthetic-only')
    await ui.page.getByLabel('图片验证码', { exact: true }).fill('B6K2')
    await button(ui.page, '登录').click()
    await ui.page.getByRole('complementary', { name: '密屿工作区' }).getByText('合成接替人', { exact: true }).waitFor()
    check(ui.state.signedIn && !ui.state.posts.length, '未完成新账号登录或自动提交了旧文件')
    await ui.open()
  } finally { gate.resume() }
  await ui.tools()
  check(!await ui.analyze.count() && !await ui.adopt.count() && !await ui.confirm.isChecked(), '换账号后仍保留旧账号选择')
})
scenario('C2-08', '撤去上传资格时卸载表单，再授予时不恢复已确认样例', async ui => {
  await ui.load()
  await ui.manual()
  ui.state.allowed = false
  await ui.page.evaluate(() => window.dispatchEvent(new Event('focus')))
  await button(ui.page, '上传文件').waitFor({ state: 'hidden' })
  ui.state.allowed = true
  await ui.page.evaluate(() => window.dispatchEvent(new Event('focus')))
  await ui.open()
  await ui.tools()
  check(!await ui.analyze.count() && !await ui.confirm.isChecked() && await ui.submit.isDisabled(), '资格恢复后仍沿用旧确认')
})

for (const [id, title, override, status = 200, link = false] of [
  ['C2-09', '不可用状态保留有效审计关联', { status: 'UNAVAILABLE', suggestedSecurityLevel: null, reason: fallback }, 200, true],
  ['C2-10', '无效建议编号', { requestId: 'bad-id' }],
  ['C2-11', '不可用状态与非空建议冲突', { status: 'UNAVAILABLE', reason: fallback }],
  ['C2-12', '密级不在四档内', { suggestedSecurityLevel: 'UNKNOWN' }],
  ['C2-13', '来源与本机模式不符', { source: 'LOCAL_MOCK' }],
  ['C2-14', '服务暂时异常', {}, 503],
  ['C2-15', '过期回执', { expiresAt: '2000-01-01T00:00:00Z' }],
  ['C2-16', '缺少说明', { reason: null }],
]) {
  scenario(id, title + '，可手动定级提交', async ui => {
    await ui.load()
    ui.state.override = override
    ui.state.suggestionStatus = status
    await ui.analyze.click()
    await ui.panel.getByText(/建议密级|暂时无法给出建议/).waitFor()
    check(!await ui.adopt.count() && await ui.panel.getByText(fallback, { exact: true }).isVisible(), '异常建议没有转为手动定级')
    if (id === 'C2-09') await ui.capture('classification-unavailable')
    await ui.manual()
    await ui.saved('INTERNAL', link)
  })
}
scenario('C2-17', '模型等待超时后允许人工提交，不附旧号', async ui => {
  await ui.load()
  const gate = ui.state.suggestionGate = hold()
  const started = ui.page.waitForRequest('**/file-classification-suggestions')
  await ui.analyze.click()
  await started
  try {
    await ui.page.clock.fastForward(11000)
    await ui.panel.getByText(fallback, { exact: true }).waitFor()
  } finally { gate.resume() }
  await ui.manual()
  await ui.saved('INTERNAL')
})
scenario('C2-18', '样例领取超时后释放文件选择，迟到样例不得替换新选择', async ui => {
  await ui.tools()
  const gate = ui.state.fixtureGate = hold()
  const started = ui.page.waitForRequest('**/file-classification-fixtures/*')
  await ui.choice.selectOption('INTERNAL_GUIDE')
  await ui.loadButton.click()
  await started
  try {
    await ui.page.clock.fastForward(16000)
    check(await ui.input.isEnabled(), '样例领取超时仍锁定手动选文件入口')
    await ui.panel.getByText(/无法载入合成样例/).waitFor()
    await ui.input.setInputFiles(file())
    await ui.manual()
  } finally { gate.resume() }
  await ui.saved('INTERNAL')
  check(ui.state.posts[0].receipt.name === '合成材料.txt', '迟到样例替换了手动文件')
})
scenario('C2-19', '空样例不得成为可分析的有效文件', async ui => {
  await ui.tools()
  ui.state.fixture = { name: '合成展馆公告.txt', text: '' }
  await ui.choice.selectOption('PUBLIC_NOTICE')
  await ui.loadButton.click()
  await ui.panel.getByText(/无法载入合成样例|已载入/).waitFor()
  check(!await ui.analyze.count(), '空样例被标记为已载入')
})
scenario('C2-20', '领取过程中改选本地文件，旧样例不覆盖手工选择', async ui => {
  await ui.tools()
  const gate = ui.state.fixtureGate = hold()
  const started = ui.page.waitForRequest('**/file-classification-fixtures/*')
  await ui.choice.selectOption('PUBLIC_NOTICE')
  await ui.loadButton.click()
  await started
  try {
    check(await ui.input.isEnabled(), '领取样例时无法改选本地文件')
    await ui.input.setInputFiles(file())
    await ui.manual()
  } finally { gate.resume() }
  await ui.saved('INTERNAL')
  check(ui.state.posts[0].receipt.name === '合成材料.txt', '领取结果覆盖已确认的本地文件')
})
scenario('C2-21', '固定模拟不可用时可手动确认，保留该次合法回执', async ui => {
  await ui.mock('UNAVAILABLE')
  await ui.panel.getByText(fallback, { exact: true }).waitFor()
  await ui.manual()
  await ui.saved('INTERNAL', true)
}, 'mock')
scenario('C2-22', '模拟结果不应含模型版本或到期时间，异常时不附号', async ui => {
  ui.state.override = { modelVersion: 'miyu-zh-v1', expiresAt: new Date(Date.now() + 60000).toISOString() }
  await ui.mock()
  // 普通文件也有「检查并建议密级」，此处必须等待模拟回执明确降为人工选择。
  await ui.panel.locator('.suggestion-tools').getByText(fallback, { exact: true }).waitFor()
  check(!await ui.adopt.count(), '固定模拟错误接受模型字段')
  await ui.manual()
  await ui.saved('INTERNAL')
}, 'mock')
scenario('C2-23', '待分析的合成样例被同名普通文件替换后，不再保留分析入口', async ui => {
  await ui.load()
  const name = (await ui.panel.getByText(/^已载入 /).textContent()).trim().slice('已载入 '.length)
  const gate = ui.state.suggestionGate = hold()
  const started = ui.page.waitForRequest('**/file-classification-suggestions')
  await ui.analyze.click()
  await started
  try { await ui.input.setInputFiles(file(name, '合成普通文件')) } finally { gate.resume() }
  check(!await ui.analyze.count() && !await ui.adopt.count(), '同名普通文件误用了模型入口')
  await ui.manual()
  await ui.saved('INTERNAL')
})
scenario('C2-24', '连续领取两个不同样例，只能分析最新一次', async ui => {
  await ui.tools()
  const gate = ui.state.fixtureGate = hold()
  const started = ui.page.waitForRequest('**/file-classification-fixtures/*')
  await ui.choice.selectOption('PUBLIC_NOTICE')
  await ui.loadButton.click()
  await started
  try {
    check(await ui.choice.isEnabled(), '在途领取阻塞了改选样例')
    await ui.load('INTERNAL_GUIDE')
  } finally { gate.resume() }
  await ui.analyze.click()
  await ui.adopt.waitFor()
  check(ui.state.requested.join() === 'INTERNAL_GUIDE', '新样例被旧领取响应替换')
})
scenario('C2-25', '手动确认后另行查看建议，未重新确认不得附带新编号', async ui => {
  await ui.load()
  await ui.manual()
  await ui.analyze.click()
  await ui.adopt.waitFor()
  check(await ui.confirm.isChecked() && await ui.level.inputValue() === 'INTERNAL', '另行查看建议改变了手动确认')
  await ui.saved('INTERNAL')
})

for (const manual of [false, true]) {
  scenario(manual ? 'C3-02' : 'C3-01', manual ? '到期保留手动覆盖值，提交时不附失效编号' : '已采用的建议到期后重新选级确认', async ui => {
    await ui.load()
    await ui.analyze.click()
    await ui.adopt.click()
    if (manual) await ui.manual('RESTRICTED')
    else await ui.confirm.check()
    await ui.page.clock.fastForward(121000)
    await ui.panel.getByText(/本机模型建议已过期/).waitFor()
    if (manual) await ui.saved('RESTRICTED')
    else check(!await ui.confirm.isChecked() && await ui.submit.isDisabled() && await ui.level.inputValue() === '', '已采用的过期建议仍可提交')
  })
}
scenario('C3-03', '422 关联拒绝后清号，重新手动确认再上传', async ui => {
  await ui.load()
  await ui.analyze.click()
  await ui.adopt.click()
  await ui.confirm.check()
  ui.state.uploadStatuses = [422, 201]
  await ui.submit.click()
  await ui.panel.getByRole('alert').waitFor()
  check(ui.state.posts[0].reference === uuid(51) && !await ui.adopt.count() && !await ui.confirm.isChecked(), '关联拒绝后未解除原建议')
  await ui.manual()
  await ui.saved('INTERNAL')
})

scenario('AV-01', '命中只拒绝该件，检测故障暂停队列，两项都不得重放', async ui => {
  const queue = ui.page.getByRole('region', { name: '上传清单' })
  const names = ['合成甲.txt', '合成乙.txt', '合成丙.txt']
  await ui.input.setInputFiles(names.map(name => file(name)))
  await queue.getByLabel('统一填入密级').selectOption('INTERNAL')
  await queue.getByRole('checkbox', { name: /我已核对待上传文件/ }).check()
  ui.state.scanResponses = true
  ui.state.uploadStatuses = [422, 503, 201]
  await button(queue, '上传 3 份文件').click()
  await queue.getByText(/文件未通过安全检测/).waitFor()
  await queue.getByText(/文件安全检测暂不可用/).waitFor()
  await button(queue, '上传 1 份文件').waitFor()
  check(ui.state.posts.length === 2 && !await queue.getByText(/暂时无法确认是否已上传/).count(), '安全检测结果未阻止后续写入')
})

scenario('AV-02', '明确检测失败与普通 503 分开显示，单件失败不自动重传', async ui => {
  await ui.input.setInputFiles(file())
  await ui.manual()
  ui.state.scanResponses = true
  ui.state.uploadStatuses = [503]
  await ui.submit.click()
  await ui.panel.getByText(/文件安全检测暂不可用/).waitFor()
  check(ui.state.posts.length === 1 && !await button(ui.page, '查看我的文件').count(), '检测失败出现不确定回执')
})

scenario('L1-01', '单件回执不明时换目录不得向错误目录核对，原目录只读核对', async ui => {
  await ui.input.setInputFiles(file())
  await ui.manual()
  ui.state.uploadStatuses = [408]
  await ui.submit.click()
  const inspect = button(ui.page, '查看我的文件')
  await inspect.waitFor()
  await ui.move()
  check(!await inspect.isVisible() || await inspect.isDisabled(), '在新目录仍能用旧文件名核对原上传')
  await ui.move(false)
  await inspect.click()
  await ui.page.getByText('没有匹配的文件。').waitFor()
  check(ui.state.posts.length === 1 && ui.state.inspections.length === 1 && !ui.state.inspections[0].parent, '核对发生写入或目录不符')
})
scenario('L1-02', '相同文件重选不能绕过待核对限制', async ui => {
  await ui.input.setInputFiles(file())
  await ui.manual()
  ui.state.uploadStatuses = [503]
  await ui.submit.click()
  await button(ui.page, '查看我的文件').waitFor()
  await ui.input.setInputFiles(file())
  await ui.manual()
  check(await button(ui.page, '核对后重新上传').isVisible() && await button(ui.page, '核对后重新上传').isDisabled(),
    '重选同名文件可直接提交待核对项')
})
scenario('L1-03', '批次仅重试明确拒绝项，408 只读核对，余项分别上传一次', async ui => {
  const names = ['合成清单.txt', '合成重名.txt', '合成核对.txt', '合成末项.txt']
  const queue = ui.page.getByRole('region', { name: '上传清单' })
  const confirm = queue.getByRole('checkbox', { name: /我已核对待上传文件/ })
  await ui.move()
  await ui.input.setInputFiles(names.map(name => file(name)))
  await queue.getByLabel('统一填入密级').selectOption('INTERNAL')
  await queue.getByRole('combobox', { name: '密级，' + names[3], exact: true }).selectOption('RESTRICTED')
  await confirm.check()
  ui.state.uploadStatuses = [201, 409, 408, 201, 201]
  await button(queue, '上传 4 份文件').click()
  await queue.getByText(/暂时无法确认是否已上传/).waitFor()
  check(ui.state.posts.length === 3 && !await button(queue, '重试，' + names[2]).count(), '未知项被重发或提供了重试')
  await button(queue, '核对原目录，' + names[2]).click()
  await queue.getByText(/还没有找到同名文件/).waitFor()
  check(ui.state.inspections.length === 1 && ui.state.inspections[0].parent === folder.id &&
    ui.state.inspections[0].scope === 'PERSONAL' && ui.state.posts.length === 3, '核对时目录错误或重复发送')
  await ui.capture('upload-queue')
  await confirm.check()
  await button(queue, '上传 1 份文件').click()
  await queue.getByText(/已上传 2 份/).waitFor()
  await queue.getByLabel('更改文件名').fill('合成改名.txt')
  await confirm.check()
  await button(queue, '重试，合成改名.txt').click()
  await queue.getByText(/已上传 3 份.*待核对 1 份/).waitFor()
  check(ui.state.posts.map(post => post.receipt.name).join() === [...names, '合成改名.txt'].join() &&
    ui.state.posts[3].receipt.securityLevel === 'RESTRICTED' &&
    ui.state.posts.every(post => !post.reference && post.receipt.parentId === folder.id), '批次顺序、密级、目标或重试次数错误')
})
scenario('L1-04', '离开原目录即暂停批次，返回后只发送未提交项', async ui => {
  await ui.input.setInputFiles([file('合成一.txt'), file('合成二.txt')])
  const queue = ui.page.getByRole('region', { name: '上传清单' })
  const confirm = queue.getByRole('checkbox', { name: /我已核对待上传文件/ })
  await queue.getByLabel('统一填入密级').selectOption('PUBLIC')
  await confirm.check()
  const gate = ui.state.uploadGate = hold()
  const started = ui.page.waitForRequest('**/api/v1/files')
  await button(queue, '上传 2 份文件').click()
  await started
  try { await ui.move() } finally { gate.resume() }
  await queue.getByText(/已暂停/).waitFor()
  check(ui.state.posts.length === 1 && await confirm.isDisabled(), '批次跨目录继续发送')
  await ui.move(false)
  await confirm.check()
  await button(queue, '上传 1 份文件').click()
  await queue.getByText(/已上传 2 份/).waitFor()
  check(ui.state.posts.length === 2 && ui.state.posts.every(post => !post.reference && !post.receipt.parentId), '队列发生重发或写入错误目录')
})
scenario('L1-05', '旧目录已发出的单件上传超时后保留原目标，禁止自动重传', async ui => {
  await ui.input.setInputFiles(file())
  await ui.manual()
  const gate = ui.state.uploadGate = hold()
  const started = ui.page.waitForRequest('**/api/v1/files')
  await ui.submit.click()
  await started
  try {
    await ui.move()
    await ui.page.clock.fastForward(121000)
    check(await ui.input.isEnabled(), '原目录慢请求长期锁定了上传面板')
    check(!await ui.confirm.isChecked() && await ui.submit.isDisabled(), '原单件确认仍可用于新目录')
    await ui.move(false)
    await button(ui.page, '查看我的文件').waitFor()
  } finally { gate.resume() }
  check(ui.state.posts.length === 1, '原目录写入结果不明时自动重传')
})
scenario('L1-06', '两次单件结果不明须分别保留待核对目标', async ui => {
  ui.state.uploadStatuses = [408, 503]
  for (const name of ['合成甲.txt', '合成乙.txt']) {
    await ui.input.setInputFiles(file(name))
    await ui.manual()
    await ui.submit.click()
    await button(ui.page, '核对后重新上传').waitFor()
  }
  check(await ui.panel.getByRole('alert').count() === 2, '后一次未知结果挤掉前一次待核对目标')
  await ui.input.setInputFiles(file('合成甲.txt'))
  await ui.manual()
  check(await button(ui.page, '核对后重新上传').isDisabled(), '较早的待核对文件可以绕过核对')
})
scenario('L1-07', '重复点击与旧目录成功回执不得重发或抢走新目录', async ui => {
  await ui.input.setInputFiles(file())
  await ui.manual()
  const gate = ui.state.uploadGate = hold()
  const started = ui.page.waitForRequest('**/api/v1/files')
  await ui.submit.evaluate(el => { el.click(); el.click() })
  await started
  try { await ui.move() } finally { gate.resume() }
  await ui.page.waitForFunction(() => location.pathname.startsWith('/files/') || !document.querySelector('input[type=file]')?.disabled)
  check(ui.state.posts.length === 1 && new URL(ui.page.url()).searchParams.get('folder') === folder.id &&
    await ui.input.isVisible() && !await ui.confirm.isChecked(), '重复发送或旧成功回执更改了当前页面')
})
scenario('L1-08', '同名待核对项不得经多选直接再发', async ui => {
  ui.state.uploadStatuses = [408]
  await ui.input.setInputFiles(file())
  await ui.manual()
  await ui.submit.click()
  await button(ui.page, '查看我的文件').waitFor()
  await ui.input.setInputFiles([file(), file('另一合成材料.txt')])
  check(!await ui.page.getByRole('region', { name: '上传清单' }).count() && await button(ui.page, '查看我的文件').isVisible() &&
    ui.state.posts.length === 1, '待核对项可以直接进入后续待发队列')
})
scenario('L1-09', '单件长名按合法前缀在原目录查询，显式重试保留完整文件名', async ui => {
  await ui.move()
  await ui.input.setInputFiles(file(longName))
  await ui.manual()
  ui.state.uploadStatuses = [503, 201]
  await ui.submit.click()
  const response = ui.page.waitForResponse(item => new URL(item.url()).searchParams.has('q') && new URL(item.url()).pathname.endsWith('/files'))
  await button(ui.page, '查看我的文件').click()
  await response
  const query = ui.state.inspections[0]
  check(query?.term === longPrefix, '单件查询超过 180 个单元或截断了汉字')
  check(query.scope === 'PERSONAL' && query.parent === folder.id && query.kind === 'FILE', '单件长名扩大了核对范围')
  await ui.page.getByText('没有匹配的文件。').waitFor()
  await ui.open()
  check(ui.state.posts.length === 1, '核对时自动重发')
  await button(ui.page, '核对后重新上传').click()
  await ui.page.waitForURL('**/files/*')
  check(ui.state.posts.length === 2 && ui.state.posts[1].receipt.name === longName, '重试没有保留完整原名')
})
scenario('L1-10', '批量长名不得截断代理对，候选需匹配完整名称及原目录', async ui => {
  await ui.move()
  await ui.input.setInputFiles([file(longName), file('合成副本.txt')])
  const queue = ui.page.getByRole('region', { name: '上传清单' })
  await queue.getByLabel('统一填入密级').selectOption('INTERNAL')
  await queue.getByRole('checkbox', { name: /我已核对待上传文件/ }).check()
  ui.state.uploadStatuses = [408]
  await button(queue, '上传 2 份文件').click()
  await queue.getByText(/暂时无法确认是否已上传/).waitFor()
  const target = ui.state.posts[0].receipt
  ui.state.candidates = [{ ...target, id: uuid(110), name: longPrefix + '-不同名称.txt' }, target]
  await button(queue, '核对原目录，' + longName).click()
  await queue.getByText(/原目录有同名文件|还没有找到同名文件/).waitFor()
  const query = ui.state.inspections[0]
  check(query?.term === longPrefix, '队列查询把扩展汉字截成了替代字符')
  check(query.parent === folder.id && query.scope === 'PERSONAL' && query.kind === 'FILE', '队列长名扩大了核对范围')
  const link = queue.getByRole('link', { name: '新窗口核对，' + longName, exact: true })
  check((await link.getAttribute('href')).endsWith('/' + target.id) && ui.state.posts.length === 1, '同前缀误当作同名，或核对时重新写入')
})

/** 同一轮使用一个浏览器，每个用例新建独立上下文。失败只输出静态检查点与源代码行。 */
async function runOne(browser, test) {
  const start = Date.now()
  const context = await browser.newContext({ viewport: { width: 1360, height: 1200 }, locale: 'zh-CN', timezoneId: 'Asia/Shanghai',
    reducedMotion: 'reduce', serviceWorkers: 'block' })
  const state = { actor: 1, allowed: true, unexpected: 0, pageErrors: 0, requested: [], loaded: [], posts: [], inspections: [], uploadStatuses: [] }
  const result = { id: test.id, expected: test.expected, mode: test.mode, start: new Date(start).toISOString() }
  try {
    await installRoutes(context, state, test.mode)
    const page = await context.newPage()
    page.setDefaultTimeout(5000)
    page.setDefaultNavigationTimeout(6000)
    page.on('pageerror', () => { state.pageErrors++ })
    await page.clock.install()
    await page.goto(origin + '/employee?scope=PERSONAL')
    const ui = new UploadPage(page, state)
    await ui.open()
    await test.run(ui)
    check(!state.unexpected && !state.pageErrors, '存在意外请求或未处理的浏览器异常')
    result.status = 'PASS'
  } catch (error) {
    result.status = 'FAIL'
    result.failure = error instanceof CheckFailed ? error.message : error.name
    const lines = [...error.stack.matchAll(/verify-upload-classification\.mjs:(\d+)/g)]
    result.line = Number(lines[error instanceof CheckFailed ? 1 : 0]?.[1]) || null
  } finally {
    await context.close()
  }
  result.durationMs = Date.now() - start
  result.observed = { fixtureCount: state.loaded.length, suggestionCount: state.requested.length, inspectionCount: state.inspections.length,
    inspections: state.inspections.map(({ term, parent }) => ({ units: term.length, intact: !term.includes('\uFFFD'), directory: parent === folder.id ? 'CHILD' : 'ROOT' })),
    unexpected: state.unexpected, pageErrors: state.pageErrors, uploads: state.posts.map(post => ({
      http: post.status, level: Object.values(levels).some(([level]) => level === post.receipt.securityLevel) ? post.receipt.securityLevel : 'INVALID',
      linked: !!post.reference, directory: post.receipt.parentId === folder.id ? 'CHILD' : 'ROOT',
    })) }
  return result
}

const start = Date.now()
const html = await readFile(resolve(dist, 'index.html'), 'utf8')
const bundle = html.match(/src="\/(assets\/[\w.-]+\.js)"/)?.[1]
check(bundle, '缺少前端构建产物')
if (screenshots) await mkdir(screenshots, { recursive: true })
const browser = await firefox.launch()
try {
  const results = []
  for (let i = 0; i < controls.length; i += 3) results.push(...await Promise.all(controls.slice(i, i + 3).map(test => runOne(browser, test))))
  const failed = results.filter(item => item.status === 'FAIL').length
  const environment = { os: process.platform + ' ' + release() + ' ' + process.arch, node: process.version,
    playwright: require('playwright/package.json').version, browser: 'Firefox ' + browser.version(), bundle,
    jsSha256: createHash('sha256').update(await readFile(resolve(dist, bundle))).digest('hex') }
  console.log(JSON.stringify({ scope: '受控 Firefox 上传表单、分级与队列。model、mock、manual 均为合成接口，未调用真实模型、服务器或数据库。',
    environment, start: new Date(start).toISOString(), end: new Date().toISOString(), durationMs: Date.now() - start, total: controls.length,
    passed: results.length - failed, failed, skipped: 0, notRun: controls.length - results.length, results }, null, 2))
  if (failed) process.exitCode = 1
} finally { await browser.close() }
