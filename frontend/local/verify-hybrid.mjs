/**
 * 仅供隔离的 WorkspaceBrowserDrill 调用。两个 JVM 共用同一份合成样本，脚本不保存文件号或凭据。
 * 首轮从上传走到审批、来源复核和他人不可见，保留许可。第二轮从工作台重新定位同一文件，
 * 等重启后的索引可用后再问一次，最后撤回并确认同一问题不能再走云端。
 * 验收只观察真实页面和同源 API 回执。服务商调用次数与审计由外层夹具另外核查。
 */
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'

const filename = '办公日程.txt'
const original = '部门例会安排已放在内网，参会同事请提前准备。'
// 入库后以规范化的标点比对出处。上传本身必须保留合成原文的全角逗号。
const excerpt = original.normalize('NFKC')
const question = '部门例会如何安排'
const purpose = '核对部门例会安排，便于查找合成日程'
const evidence = process.env.MIYU_BROWSER_EVIDENCE_DIRECTORY
const byButton = (target, name) => target.getByRole('button', { name, exact: true })
const heading = (page, name) => page.getByRole('heading', { name, level: 1, exact: true })
const indexPanel = page => page.getByTestId('index-panel')
let step = 'input'
let failures = 0
let origin
let browser

/** 一岗一个浏览器上下文。仅向本轮回环端口发请求，不把会话放在参数、网址、文件或截图中。 */
async function signIn(role, cookie, title) {
  step = 'login_' + role
  assert(typeof cookie === 'string' && cookie.length > 0)
  const context = await browser.newContext({
    ignoreHTTPSErrors: true, reducedMotion: 'reduce', locale: 'zh-CN', timezoneId: 'Asia/Shanghai',
    viewport: role === 'admin' ? { width: 390, height: 844 } : { width: 1280, height: 800 },
    serviceWorkers: 'block',
  })
  await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
  await context.addCookies([{ name: 'refreshToken', value: cookie, domain: '127.0.0.1', path: '/api/v1/auth',
    httpOnly: true, secure: true, sameSite: 'Lax' }])
  const page = await context.newPage()
  page.setDefaultTimeout(12000)
  page.on('pageerror', () => { failures++ })
  page.on('response', response => { if (response.status() >= 500) failures++ })
  await page.goto(origin + '/')
  await heading(page, title).waitFor()
  return page
}

/** 先监听再操作，确保拿到当前动作发出的同源请求。模型等待上限比页面取消时间略长。 */
async function act(page, method, path, trigger, code = 200) {
  const [response] = await Promise.all([
    page.waitForResponse(reply => {
      const url = new URL(reply.url())
      return url.origin === origin && url.pathname === '/api/v1' + path && reply.request().method() === method
    }, { timeout: path === '/enterprise-search/query' ? 50000 : 15000 }),
    trigger(),
  ])
  assert.equal(response.status(), code)
  return response
}

/** 只截固定说明或无正文的结果状态栏，不截账号、申请人、问题、原文、摘录和模型返回内容。 */
async function inspect(page, block, name) {
  await block.waitFor()
  await page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done))))
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1))
  assert(await block.evaluate(node => {
    const bounds = node.getBoundingClientRect()
    return bounds.left >= -1 && bounds.right <= innerWidth + 1 && node.scrollWidth <= node.clientWidth + 1
  }))
  if (!evidence) return
  assert.equal(await block.locator('input, textarea, img, canvas, a, button, video, iframe').count(), 0)
  const label = await block.innerText()
  assert(![filename, original, excerpt, question, purpose].some(value => label.includes(value)))
  await block.screenshot({ path: resolve(evidence, 'hybrid-' + name + '.png'), animations: 'disabled' })
}

function assertFile(file) {
  assert(file.id && file.currentVersionId)
  assert.equal(file.name, filename)
  assert.equal(file.securityLevel, 'INTERNAL')
  assert.equal(file.versionNumber, 1)
  return file
}

async function upload(page) {
  step = 'upload'
  await byButton(page, '上传文件').click()
  const panel = page.locator('#upload-panel')
  await panel.locator('input[type=file]').setInputFiles({
    name: filename, mimeType: 'text/plain', buffer: Buffer.from(original, 'utf8'),
  })
  const advice = await act(page, 'POST', '/file-level-advice', () => byButton(panel, '检查并建议密级').click())
  assert.equal((await advice.json()).suggestedSecurityLevel, 'INTERNAL')
  await byButton(panel, '选用内部').click()
  await panel.getByLabel('我已确认最终密级').check()
  assert.equal(await page.locator('#designated-applicant').inputValue(), '')
  const saved = await act(page, 'POST', '/files', () => byButton(page, '上传').click(), 201)
  await heading(page, filename).waitFor()
  return assertFile(await saved.json())
}

/** 重启后不重新上传，也不重复申请。通过唯一一条合成文件链接重新核对当前版本。 */
async function reopen(page) {
  step = 'restart_open'
  const link = page.getByRole('link', { name: filename, exact: true })
  await link.waitFor()
  const path = new URL(await link.getAttribute('href'), origin)
  assert.equal(path.origin, origin)
  assert.match(path.pathname, /^\/files\/[a-f\d-]{36}$/)
  const reply = await act(page, 'GET', path.pathname, () => link.click())
  const file = assertFile(await reply.json())
  assert.equal(path.pathname, '/files/' + file.id)
  await heading(page, filename).waitFor()
  return file
}

/**
 * 正文重建和许可生效都在后台执行。界面显示 READY 之前不发搜索，避免用反复提问代替等待进度。
 * 只刷新 GET，审批和查询各自只提交一次。停止后旧批次会失效，须等待新本机索引可用。
 */
async function ready(page, file, target) {
  step = 'wait_' + target.toLowerCase()
  const panel = indexPanel(page)
  const until = Date.now() + 45000
  do {
    const open = await panel.evaluate(node => node.open)
    const response = await act(page, 'GET', '/files/' + file.id + '/index-status', () =>
      open ? byButton(panel, '刷新处理进度').click() : panel.locator('summary').click())
    const row = await response.json()
    assert.equal(row.fileId, file.id)
    assert.equal(row.versionId, file.currentVersionId)
    assert.equal(row.securityLevel, 'INTERNAL')
    assert(['QUEUED', 'READY'].includes(row.state))
    assert(!['FAILED', 'DISABLED'].includes(row.cloudState))
    if (row.state === 'READY' && row.cloudState === target) {
      assert(row.generation && row.count === 1)
      await panel.getByText('可以在本机查找正文。', { exact: true }).waitFor()
      if (target === 'AVAILABLE') {
        assert(row.canRequest && row.reviewId == null)
        await byButton(panel, '申请云端处理').waitFor()
      } else {
        assert(!row.canRequest && row.reviewId)
        await panel.getByText(/可以在查找时选择云端辅助/).waitFor()
      }
      return row
    }
    await delay(400)
  } while (Date.now() < until)
  throw new Error()
}

async function requestProcessing(page, file, row) {
  step = 'request'
  await byButton(indexPanel(page), '申请云端处理').click()
  const form = page.getByTestId('index-confirm')
  await form.getByLabel('申请用途').fill(purpose)
  const reply = await act(page, 'POST', '/files/' + file.id + '/ai-reviews', () => byButton(form, '确认提交').click())
  const review = await reply.json()
  assert(review.id && review.status === 'PENDING')
  assert.equal(review.fileId, file.id)
  assert.equal(review.versionId, file.currentVersionId)
  assert.equal(review.generation, row.generation)
  assert.equal(review.securityLevel, 'INTERNAL')
  assert.equal(review.reason, purpose)
  await byButton(indexPanel(page), '撤回申请').waitFor()
  return review
}

async function approve(page, review) {
  step = 'mobile_reminder'
  await byButton(page, '协作提醒').click()
  const reminder = page.getByRole('dialog', { name: '协作提醒' })
  await reminder.getByRole('button', { name: /云端处理待审.*1 份/ }).click()
  await heading(page, '云端处理审批').waitFor()
  step = 'mobile_approve'
  const row = page.getByRole('listitem').filter({ hasText: filename }).filter({ hasText: purpose })
  await byButton(row, '核对后批准').click()
  const dialog = page.getByRole('dialog', { name: '批准本次云端处理？' })
  await dialog.getByText(filename + ' · 版本 1 · 内部', { exact: true }).waitFor()
  const disclosure = dialog.locator('.processing-scope')
  assert.match(await disclosure.innerText(), /硅基流动[\s\S]*DeepSeek[\s\S]*无法收回/)
  await inspect(page, disclosure, 'mobile-disclosure')
  const receipt = await act(page, 'POST', '/ai-reviews/' + review.id + '/decisions', () => byButton(dialog, '确认批准').click())
  const decided = await receipt.json()
  for (const field of ['id', 'fileId', 'versionId', 'generation', 'securityLevel', 'reason', 'expiresAt']) {
    assert.equal(decided[field], review[field])
  }
  assert.equal(decided.status, 'APPROVED')
  await dialog.waitFor({ state: 'hidden' })
}

/**
 * 入口、请求体、回执和页面四处都核对。勾选云端不能代表实际发送，出现本机结果也并非一定没有发过。
 * 本例在未批准、他人无权、停止处理三处额外要求 NONE。任何模型回退都不能冒充正式混合检索通过。
 */
async function search(page, { name, file, state, cloud, reason, follow = false }) {
  step = name + '_submit'
  const assisted = reason === 'WITH_SOURCES'
  const modal = page.getByTestId('enterprise-search-dialog')
  await page.getByTestId('enterprise-search-trigger').click()
  const scope = file ? 'FILE' : 'READABLE'
  assert.equal(await modal.getByRole('combobox', { name: '搜索范围' }).inputValue(), scope)
  const checkbox = modal.getByRole('checkbox', { name: '本次使用云端辅助' })
  assert(!(await checkbox.isChecked()))
  await modal.getByRole('textbox', { name: '关键词或问题' }).fill(question)
  if (cloud) await checkbox.check()
  const reply = await act(page, 'POST', '/enterprise-search/query', () => byButton(modal, '搜索').click())
  assert.equal(new URL(reply.url()).search, '')
  assert.deepEqual(reply.request().postDataJSON(), file ? { question, scope, cloud, targetId: file.id } : { question, scope, cloud })
  step = name + '_receipt'
  const result = await reply.json()
  assert.equal(result.route, assisted ? 'HYBRID' : 'LOCAL')
  assert.equal(result.attempt, assisted ? 'CONTEXT' : 'NONE')
  assert.equal(result.reason, reason)
  assert.equal(result.scopeCount, file ? 1 : 0)
  assert.equal(result.searchableCount, result.scopeCount)
  assert.equal(result.sources.length, result.scopeCount)
  assert.deepEqual(result.citations, assisted ? [1] : [])
  if (assisted) assert.equal(result.answer, excerpt + ' [1]')
  else assert(result.answer == null)
  step = name + '_display'
  const status = modal.getByTestId('enterprise-search-status')
  await status.waitFor()
  assert.match(await status.innerText(), assisted ? /云端辅助/ : /本机结果/)
  assert.match(await modal.getByTestId('enterprise-search-attempt').innerText(),
    assisted ? /问题和文件摘录，云端可能已收到/ : /未尝试向云端发送/)
  assert(!(await checkbox.isChecked()))
  assert(!decodeURIComponent(page.url()).includes(question))
  const rows = modal.getByTestId('enterprise-search-source')
  assert.equal(await rows.count(), result.scopeCount)
  if (file) {
    const source = result.sources[0]
    assert.equal(source.fileId, file.id)
    assert.equal(source.versionId, file.currentVersionId)
    assert.equal(source.generation, state.generation)
    assert.equal(source.number, 1)
    assert.equal(source.versionNumber, 1)
    assert.equal(source.name, filename)
    assert.equal(source.location, '第1段')
    assert.equal(source.excerpt, excerpt)
    assert.equal(source.securityLevel, 'INTERNAL')
    await rows.getByText(excerpt, { exact: true }).waitFor()
    await rows.getByText('[1]', { exact: true }).waitFor()
    await rows.getByText(filename, { exact: true }).waitFor()
    if (assisted) await modal.getByRole('heading', { name: '回答依据' }).waitFor()
    if (reason === 'NOT_APPROVED') await modal.getByText(/未获准使用云端/).waitFor()
  } else {
    assert(![filename, excerpt, original].some(word => JSON.stringify(result).includes(word)))
    await modal.getByText(/这个范围内没有可读文件/).waitFor()
  }
  await inspect(page, status, name)
  if (!follow) {
    await byButton(modal, '关闭搜索').click()
    await modal.waitFor({ state: 'hidden' })
    return
  }

  // 查看来源时先由服务端复核出处，再触发同一文件的新详情读取，不接受只换地址或显示缓存。
  step = name + '_source'
  const [details, resolved] = await Promise.all([
    page.waitForResponse(response => response.url() === origin + '/api/v1/files/' + file.id && response.request().method() === 'GET'),
    act(page, 'POST', '/enterprise-search/sources/resolve', () => byButton(modal, '查看来源 1').click()),
  ])
  assert.deepEqual(await resolved.json(), result.sources[0])
  assert.equal(details.status(), 200)
  const current = assertFile(await details.json())
  assert.equal(current.id, file.id)
  assert.equal(current.currentVersionId, file.currentVersionId)
  await page.waitForURL(origin + '/files/' + file.id + '?sourceVersion=' + file.currentVersionId)
  await heading(page, filename).waitFor()
  await modal.waitFor({ state: 'hidden' })
}

async function firstSession(page, roles) {
  const file = await upload(page)
  const state = await ready(page, file, 'AVAILABLE')
  await search(page, { name: 'local', file, state, cloud: false, reason: 'LOCAL_SELECTED' })
  await search(page, { name: 'unapproved', file, state, cloud: true, reason: 'NOT_APPROVED' })
  const review = await requestProcessing(page, file, state)
  const admin = await signIn('admin', roles.admin, '审批工作台')
  await approve(admin, review)
  const approved = await ready(page, file, 'READY')
  assert.equal(approved.reviewId, review.id)
  assert.equal(approved.generation, review.generation)
  await search(page, { name: 'approved', file, state: approved, cloud: true, reason: 'WITH_SOURCES', follow: true })

  // 云端许可仅许可处理本版本。没有文件权限的同事用同一问题也不能看到文件名、命中数或摘录。
  const other = await signIn('applicant', roles.applicant, '我的申请')
  step = 'other_workspace'
  await other.getByRole('link', { name: '文件工作台', exact: true }).click()
  await heading(other, '文件工作台').waitFor()
  await search(other, { name: 'other', cloud: false, reason: 'EMPTY_SCOPE' })
}

async function afterRestart(page) {
  const file = await reopen(page)
  const approved = await ready(page, file, 'READY')
  await search(page, { name: 'restart', file, state: approved, cloud: true, reason: 'WITH_SOURCES' })
  step = 'withdraw'
  await byButton(indexPanel(page), '停止云端处理').click()
  const modal = page.getByTestId('index-confirm')
  await act(page, 'DELETE', '/ai-reviews/' + approved.reviewId, () => byButton(modal, '确认停止').click(), 204)
  await modal.waitFor({ state: 'hidden' })
  await indexPanel(page).getByText(/已停止今后的云端处理/).waitFor()
  const local = await ready(page, file, 'AVAILABLE')
  assert.notEqual(local.generation, approved.generation)
  await search(page, { name: 'withdrawn', file, state: local, cloud: true, reason: 'NOT_APPROVED' })
}

try {
  const { port, phase, roles } = JSON.parse(readFileSync(0, 'utf8'))
  assert(Number.isSafeInteger(port) && port > 1024 && port <= 65535)
  assert(phase === 'hybrid' || phase === 'hybrid_restart')
  origin = 'https://127.0.0.1:' + port
  const engine = process.env.MIYU_BROWSER_ENGINE
  assert(['firefox', 'chromium', 'webkit'].includes(engine))
  step = 'launch'
  const engines = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
  browser = await engines[engine].launch({ headless: true })
  try {
    const page = await signIn('owner', roles.owner, '文件工作台')
    if (phase === 'hybrid') await firstSession(page, roles)
    else await afterRestart(page)
    step = 'browser_errors'
    assert.equal(failures, 0)
  } finally {
    await browser.close()
  }
  process.stdout.write(phase + '_passed')
} catch (error) {
  // 断言和浏览器异常可能包含合成正文、请求或会话。只传固定步骤名和源码行号。
  const line = error?.stack?.match(/verify-hybrid\.mjs:(\d+):/)?.[1] ?? '0'
  process.stdout.write(step + '_' + line)
  process.exitCode = 1
}
