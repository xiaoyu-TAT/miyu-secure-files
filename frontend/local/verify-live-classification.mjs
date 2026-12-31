/**
 * 由 workspace_check.py --classification 驱动的真实本机分级回归。
 *
 * 专用临时实例仅向浏览器提供一次性会话。页面、模型服务和数据库是实际实现，
 * 采用与确认动作由脚本执行。审批、授权或分享不属于此脚本的操作。
 * 阅读顺序为 run → Upload.check → 受控结果。普通文件内容只发送给本机上传接口。
 */
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { readFileSync, writeFileSync } from 'node:fs'

const { port, roles } = JSON.parse(readFileSync(0, 'utf8'))
assert(Number.isSafeInteger(port) && port > 1024 && port <= 65535)
const origin = 'https://127.0.0.1:' + port
const browserType = process.env.MIYU_BROWSER_ENGINE ?? 'firefox'
assert(['firefox', 'chromium', 'webkit'].includes(browserType))
const engine = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')[browserType]
const directory = process.env.MIYU_BROWSER_EVIDENCE_DIRECTORY
const suggestedBy = '/api/v1/file-classification-suggestions'
const button = (page, name) => page.getByRole('button', { name, exact: true })
const labels = { PUBLIC: '公开', INTERNAL: '内部', CONFIDENTIAL: '机密', RESTRICTED: '高度机密' }
const plan = [
  ['PUBLIC_NOTICE', 'PUBLIC', 'CONFIDENTIAL'],
  ['INTERNAL_GUIDE', 'INTERNAL', 'INTERNAL'],
  ['CONFIDENTIAL_RECORD', 'CONFIDENTIAL', 'CONFIDENTIAL'],
  ['RESTRICTED_POLICY', 'RESTRICTED', 'RESTRICTED'],
]
let stage = 'launch'

/** 页面只以可访问名称定位。请求、文件名及编号仅在内存核对，证据只保留枚举、时长及断言。 */
class Upload {
  constructor(page) {
    this.page = page
    this.panel = page.getByRole('region', { name: '上传文件', exact: true })
    this.choice = this.panel.getByLabel(/^合成 TXT 样例/)
    this.level = this.panel.getByLabel(/^文件密级/)
    this.confirm = this.panel.getByRole('checkbox', { name: '我已确认最终密级' })
    this.submit = button(this.panel, '上传')
  }

  /** 先登记监听再点击，防止快速响应先于测试读取。只接受同一实例、指定路径和方法。 */
  async response(path, action, method = 'POST') {
    const res = this.page.waitForResponse(r => r.url() === origin + path && r.request().method() === method)
    await action()
    return await res
  }

  async open() {
    await this.page.goto(origin + '/employee?scope=PERSONAL')
    await button(this.page, '上传文件').click()
    await this.panel.getByText(/单个文件上限/).waitFor()
    await this.panel.getByText('合成样例与分级建议', { exact: true }).click()
    await this.panel.getByRole('group', { name: '本机模型（仅合成 TXT）' }).waitFor()
  }

  /** 把“采用建议”和“确认最终密级”拆成两个动作，最后通过详情 GET 再次校验保存结果。 */
  async check([fixture, expected, choice]) {
    stage = 'open'
    await this.open()
    stage = 'fixture'
    await this.choice.selectOption(fixture)
    await button(this.panel, '载入合成 TXT').click()
    const loaded = this.panel.getByText(/^已载入 .*\.txt$/)
    await loaded.waitFor()
    const name = (await loaded.textContent()).trim().slice('已载入 '.length)
    stage = 'suggestion'
    const response = await this.response(suggestedBy, () => button(this.panel, '用本机模型分析').click())
    const data = await response.json()
    assert.equal(response.status(), 200)
    assert.deepEqual(response.request().postDataJSON(), { fixtureId: fixture })
    assert.equal(data.source, 'LOCAL_MODEL')
    assert.equal(data.modelVersion, 'miyu-zh-v1')
    assert.equal(data.status, 'AVAILABLE')
    assert.equal(data.suggestedSecurityLevel, expected)
    const elapsed = response.request().timing().responseEnd
    assert(elapsed >= 0)
    await this.panel.getByText('建议密级 ' + labels[expected], { exact: true }).waitFor()
    assert.equal(await this.level.inputValue(), '')
    stage = 'adopt'
    await button(this.panel, '采用建议').click()
    assert.equal(await this.level.inputValue(), expected)
    assert(!await this.confirm.isChecked() && await this.submit.isDisabled())
    if (choice !== expected) await this.level.selectOption(choice)
    stage = 'confirm'
    assert(await this.submit.isDisabled())
    await this.confirm.check()
    assert(await this.submit.isEnabled())
    if (directory && (fixture === 'PUBLIC_NOTICE' || fixture === 'RESTRICTED_POLICY')) {
      await this.panel.screenshot({ path: resolve(directory, 'model-' + fixture.toLowerCase() + '.png'),
        animations: 'disabled' })
    }
    stage = 'save'
    const receipt = await this.response('/api/v1/files', () => this.submit.click())
    assert.equal(receipt.status(), 201)
    const file = await receipt.json()
    assert.equal(file.name, name)
    assert.equal(file.securityLevel, choice)
    const form = receipt.request().postDataBuffer()
    assert(form?.includes(Buffer.from(data.requestId)))
    await this.page.getByRole('heading', { name, level: 1, exact: true }).waitFor()
    // 额外重新载入当前详情，避免把浏览器表单回显当作数据库保存结果。
    stage = 'detail'
    const detail = await this.response('/api/v1/files/' + file.id, () => this.page.reload(), 'GET')
    assert.equal(detail.status(), 200)
    assert.equal((await detail.json()).securityLevel, choice)
    await this.page.getByRole('heading', { name, level: 1, exact: true }).waitFor()
    if (choice === 'RESTRICTED') assert.equal(await button(this.page, '创建分享').count(), 0)
    return { fixture, expected, actual: data.suggestedSecurityLevel, choice, server: file.securityLevel,
      model: data.modelVersion, browserRequestMs: Math.round(elapsed * 100) / 100,
      onlyFixtureId: true, confirmRequired: true, referenceMatched: true, upload: 201, readBack: 200 }
  }
}

/** 四个不同样例顺序使用单推理槽。浏览器只连接本次回环地址，证书信任另由 Java 专项验证。 */
async function run(browser) {
  const startedAt = new Date().toISOString()
  const context = await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1440, height: 1260 },
    locale: 'zh-CN', timezoneId: 'Asia/Shanghai', reducedMotion: 'reduce' })
  await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
  await context.addCookies([{ name: 'refreshToken', value: roles.owner, domain: '127.0.0.1',
    path: '/api/v1/auth', secure: true, httpOnly: true, sameSite: 'Lax' }])
  const page = await context.newPage()
  page.setDefaultTimeout(15000)
  let serverErrors = 0, scriptErrors = 0, requests = 0, contentChecks = 0
  page.on('pageerror', () => scriptErrors++)
  page.on('response', r => { if (r.status() >= 500) serverErrors++ })
  page.on('request', r => {
    const path = new URL(r.url()).pathname
    if (path === suggestedBy) requests++
    // 内置样例的旧受控路径只能提交样例编号，不应顺带发起普通原件的检查。
    if (path === '/api/v1/file-level-advice') contentChecks++
  })
  const upload = new Upload(page)
  const samples = []
  for (const row of plan) samples.push(await upload.check(row))
  stage = 'check'
  assert.deepEqual([scriptErrors, serverErrors, requests, contentChecks], [0, 0, 4, 0])
  await context.close()
  if (directory) {
    const evidence = { startedAt, completedAt: new Date().toISOString(), browserType, version: browser.version(),
      mode: 'LOCAL_MODEL', confirmation: 'AUTOMATED_BROWSER', certificateCheck: 'SEPARATE_JAVA_TEST',
      samples, total: plan.length, passed: samples.length, failed: 0, skipped: 0, notRun: 0 }
    writeFileSync(resolve(directory, 'classification-ui.json'), JSON.stringify(evidence, null, 2) + '\n',
      { mode: 0o600 })
  }
}

let browser
try {
  browser = await engine.launch()
  await run(browser)
  process.stdout.write('passed')
} catch (err) {
  // 不输出页面地址、请求体和浏览器堆栈。行号只取本文件的固定格式。
  const line = err.stack?.match(/verify-live-classification\.mjs:(\d+):/)?.[1] ?? '0'
  process.stdout.write('classification_' + stage + '_' + line)
  process.exitCode = 1
} finally {
  await browser?.close()
}
