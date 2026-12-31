/**
 * Firefox 受控分级验收。拦截全部请求，只使用合成文本和固定回执，不连接服务或读取真实文件。
 * 核对普通 TXT 的独立请求、拒绝后的重新确认，以及换版与历史恢复实际发送的密级。
 * 真实模型命中率和服务器事务由独立的后端实验验证。
 */
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { basename, extname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { workspaceTotals } from './workspace-fixtures.mjs'

const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR ?? '.', 'package.json'))('playwright')
const origin = 'https://local-advice.test'
const uid = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0')
const owner = { id: uid(1), name: '合成资料员' }
const fixture = (name, text = '合成正文') => ({ name, mimeType: 'text/plain', buffer: Buffer.from(text) })
const release = (level, code, score) => ({ status: 'AVAILABLE', suggestedSecurityLevel: level, reasonCodes: [code],
  confidence: score, modelVersion: 'content-v1' })
const payroll = release('RESTRICTED', 'PAYROLL_DETAIL', 51)
const phone = release('CONFIDENTIAL', 'MOBILE_PATTERN', null)
const createdAt = '2026-12-01T08:00:00Z'
const metadata = { kind: 'FILE', id: uid(2), parentId: null, name: '合成交接.txt', securityLevel: 'INTERNAL',
  currentVersionId: uid(4), versionNumber: 2, owner, sizeBytes: 24, updatedAt: createdAt, permissions: ['VIEW', 'EDIT'] }
const history = [2, 1].map(number => ({ number, id: uid(number + 2), current: number === 2, sizeBytes: 24,
  createdAt, uploadedBy: owner, integrityStatus: 'VERIFIED' }))
const pageOf = items => ({ items, page: 1, size: 5, total: items.length })

function pause() {
  let resume
  const wait = new Promise(resolve => { resume = resolve })
  return { wait, resume }
}
async function multipart(request) {
  return new Response(request.postDataBuffer(), { headers: { 'content-type': request.headers()['content-type'] } }).formData()
}

/** 仅保留请求的必要枚举和顺序，不把正文、凭证或异常详情打印出来。 */
async function prepare(browser) {
  const context = await browser.newContext({ viewport: { width: 390, height: 860 }, serviceWorkers: 'block',
    reducedMotion: 'reduce', locale: 'zh-CN' })
  const page = await context.newPage()
  page.setDefaultTimeout(7000)
  const state = { suggestions: [], replies: [], writes: [], versions: [], errors: 0, rejected: false }
  page.on('pageerror', () => state.errors++)
  await context.route('**/*', async route => {
    const request = route.request(), url = new URL(request.url())
    if (url.origin !== origin) { state.errors++; return route.abort() }
    if (!url.pathname.startsWith('/api/v1/')) {
      const asset = url.pathname.startsWith('/assets/') ? 'assets/' + basename(url.pathname) : 'index.html'
      return route.fulfill({ body: await readFile(resolve(dist, asset)), contentType: {
        '.html': 'text/html', '.js': 'application/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.webp': 'image/webp',
      }[extname(asset)] })
    }
    const path = url.pathname.slice('/api/v1'.length)
    const json = (body, status = 200) => route.fulfill({ json: body, status })
    if (path === '/auth/refresh') return json({ accessToken: 'fixture', mustChangePassword: false })
    if (path === '/me') return json({ ...owner, roleCodes: ['EMPLOYEE'], roleNames: ['资料员'], menus: ['FILES'],
      permissions: ['MANAGE_FILES', 'UPLOAD_FILES'] })
    if (path === '/file-capabilities') return json({ allowedExtensions: ['txt','pdf'], attachmentOnlyExtensions: [],
      maxUploadBytes: 20000000, quotaBytes: 200000000, classificationDemoAvailable: false, localClassificationEnabled: false })
    if (path === '/workspace/summary') return json(workspaceTotals(url.searchParams.get('scope'), []))
    if (path === '/dashboard') return json({ asOf: createdAt, availableRequests: 0, pendingReviews: 0,
      expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
    if (path === '/directory/users') return json([])
    if (['/workspace/request-notices','/access-requests','/workspace/invitations','/file-reviews'].includes(path)) return json(pageOf([]))
    if (path === '/file-level-advice') {
      const form = await multipart(request)
      const file = form.get('file')
      if (request.method() !== 'POST' || [...form.keys()].join() !== 'file' || !file?.size) state.errors++
      state.suggestions.push(file?.name)
      const reply = state.replies.shift()
      if (!reply) { state.errors++; return json({}, 400) }
      if (reply.wait) await reply.wait
      return json(reply.body, reply.status)
    }
    if (path === '/files' && request.method() === 'POST') {
      const form = await multipart(request)
      if (form.has('classificationRequestId')) state.errors++
      const level = form.get('securityLevel'), name = form.get('file').name
      state.writes.push([name, level])
      if (state.rejected) {
        state.rejected = false
        return json({ code: 'CLASSIFICATION_REVIEW_REQUIRED', details: { suggestedSecurityLevel: 'CONFIDENTIAL' } }, 422)
      }
      return json({ ...metadata, name, securityLevel: level }, 201)
    }
    if (path === '/files') return json(pageOf([]))
    const base = '/files/' + metadata.id
    if (path === base) return json(state.current ?? metadata)
    if (path === base + '/versions' && request.method() === 'GET') return json(history)
    const restore = path === base + '/versions/' + history[1].id + '/restorations'
    if (request.method() === 'POST' && (restore || path === base + '/versions')) {
      const data = restore ? request.postDataJSON() : Object.fromEntries(await multipart(request))
      if (!restore && !data.file?.size) state.errors++
      if (data.expectedSecurityLevel !== metadata.securityLevel) state.errors++
      state.versions.push([restore, data.expectedCurrentVersionId, data.confirmedSecurityLevel, data.note])
      if (state.levelChanged) return json({ code: 'VERSION_CHANGED' }, 409)
      if (state.conflict) {
        const level = state.conflict
        state.conflict = null
        return json({ code: 'LEVEL_CONFIRMATION_REQUIRED', details: { suggestedSecurityLevel: level } }, 409)
      }
      // 写入回执与紧随其后的详情是两次读取。通过两组独立值模拟本笔成功后又有人换版。
      state.current = state.afterWrite
      return json({ ...history[0], id: uid(5), number: 3, restoreFromId: restore ? history[1].id : null,
        ...state.receipt }, state.receiptStatus ?? 201)
    }
    if (request.method() !== 'GET') state.errors++
    return json({ code: 'NOT_FOUND' }, 404)
  })
  const button = name => page.getByRole('button', { name, exact: true })
  const open = async () => {
    await page.goto(origin + '/employee?scope=PERSONAL')
    await button('上传文件').click()
    await page.getByText(/单个文件上限/).waitFor()
  }
  const narrow = async () => {
    await page.setViewportSize({ width: 320, height: 820 })
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1))
  }
  return { context, state, page, button, open, narrow }
}

async function single({ page, state, button, open, narrow }) {
  await open()
  const input = page.getByLabel('选择文件', { exact: true })
  const level = page.getByLabel(/^文件密级/)
  const confirm = page.getByLabel('我已确认最终密级')
  await input.setInputFiles(fixture('原件.pdf'))
  await page.getByText(/此格式未分析密级/).waitFor()
  await input.setInputFiles(fixture('超限.txt', 'a'.repeat(65537)))
  await page.getByText(/超过 64 KiB/).waitFor()
  await input.setInputFiles(fixture('样本.txt'))
  assert.equal(state.suggestions.length, 0)
  await page.getByText(/检查会把文件发往本机服务器/).waitFor()
  const gate = pause()
  state.replies.push({ ...gate, body: payroll }, { body: phone })
  const started = page.waitForRequest('**/file-level-advice')
  await button('检查并建议密级').click()
  await started
  await input.setInputFiles(fixture('样本.txt', '合成替换'))
  gate.resume()
  await button('检查并建议密级').click()
  await button('选用机密').waitFor()
  assert.equal(await page.getByText(/工资明细|模型相似度/).count(), 0)
  assert.equal(await level.inputValue(), '')
  await button('选用机密').click()
  assert.equal(await level.inputValue(), 'CONFIDENTIAL')
  assert(await button('上传').isDisabled())
  await narrow()
  await confirm.check()
  await button('上传').click()
  await page.waitForURL('**/files/*')
  assert.deepEqual(state.writes, [['样本.txt','CONFIDENTIAL']])
  assert.equal(state.suggestions.length, 2)
}

/** 千问响应没有相似度。验证非法分数、密级错配、缺少语境以及正常升级后的手动确认。 */
async function qwen({ page, state, button, open }) {
  await open()
  await page.getByLabel('选择文件', { exact: true }).setInputFiles(fixture('核对.txt'))
  const valid = { ...payroll, modelVersion: 'miyu-qwen-v1', confidence: null,
    reasonCodes: ['MOBILE_PATTERN', 'PAYROLL_DETAIL'] }
  for (const body of [{ ...valid, confidence: 90 }, { ...valid, suggestedSecurityLevel: 'PUBLIC' },
    { ...valid, reasonCodes: ['MOBILE_PATTERN'] }, valid]) {
    state.replies.push({ body })
    const response = page.waitForResponse('**/file-level-advice')
    await button(state.suggestions.length ? '重新检查' : '检查并建议密级').click()
    await response
    if (body !== valid) await page.getByText(/未取得有效建议/).waitFor()
  }
  await page.getByText(/疑似手机号、个人工资明细.*本机千问建议/).waitFor()
  assert.equal(await page.getByText(/模型相似度|规则匹配/).count(), 0)
  const level = page.getByLabel(/^文件密级/)
  assert(await level.locator('option[value=INTERNAL]').isDisabled())
  await level.selectOption('CONFIDENTIAL')
  await page.getByLabel('我已确认最终密级').check()
  assert(await button('上传').isEnabled())
  await button('选用高度机密').click()
  assert(!(await page.getByLabel('我已确认最终密级').isChecked()))
  assert.equal(state.writes.length, 0)
}

/** 试用只增加一项独立对照。低判不能开启受限选项，高判不自动填入，也不触发保存。 */
async function researchPreview({ page, state, button, open, narrow }) {
  await page.setViewportSize({ width: 1280, height: 880 })
  await open()
  const input = page.getByLabel('选择文件', { exact: true })
  const level = page.getByLabel(/^文件密级/)
  const confirm = page.getByLabel('我已确认最终密级')
  const source = page.getByText('本机千问 · 第二轮微调', { exact: true })
  const preview = { status: 'AVAILABLE', suggestedSecurityLevel: 'RESTRICTED',
    reasonCodes: ['PAYROLL_DETAIL'], modelVersion: 'miyu-qwen-r2-preview' }
  const choose = async () => {
    await input.setInputFiles(fixture('分级对照.txt'))
    assert.equal(await source.count(), 0)
  }
  const compare = async (base, result, expected, retry = false) => {
    state.replies.push({ body: { ...base, researchPreview: result } })
    const response = page.waitForResponse('**/file-level-advice')
    await button(retry ? '重新检查' : '检查并建议密级').click()
    await response
    await page.getByText(expected).waitFor()
    await source.waitFor()
    assert(!(await confirm.isChecked()))
    assert(await button('上传').isDisabled())
  }
  await choose()
  await level.selectOption('CONFIDENTIAL')
  await compare(phone, preview, /千问建议较高/)
  await page.getByText('个人工资明细', { exact: true }).waitFor()
  assert.equal(await level.inputValue(), 'CONFIDENTIAL')
  assert.equal(await button('选用高度机密').count(), 0)
  await confirm.check()
  assert(await button('上传').isEnabled())
  await narrow()
  await choose()
  await compare(phone, { ...preview, suggestedSecurityLevel: 'INTERNAL', reasonCodes: ['INTERNAL_GUIDE'] }, /千问建议较低/)
  assert(await level.locator('option[value=INTERNAL]').isDisabled())
  await button('选用机密').click()
  assert.equal(await level.inputValue(), 'CONFIDENTIAL')
  await choose()
  await compare(phone, { ...preview, status: 'UNAVAILABLE', suggestedSecurityLevel: null,
    reasonCodes: [] }, /本机千问暂不可用/)
  await button('选用机密').waitFor()
  for (const invalid of [{ ...preview, reasonCodes: ['RAW_MARKER'] }, { ...preview, suggestedSecurityLevel: 'PUBLIC' },
    { ...preview, reasonCodes: ['PAYROLL_DETAIL', 'MOBILE_PATTERN'] }, { ...preview, confidence: 99 }]) {
    await compare(phone, invalid, /未能核对千问返回的建议/, true)
    assert.equal(await page.getByText(/RAW_MARKER|个人工资明细|模型相似度/).count(), 0)
    await button('选用机密').waitFor()
  }
  await compare(payroll, preview, /两项建议一致/, true)
  assert.equal(await level.inputValue(), '')
  await choose()
  await compare({ ...phone, status: 'UNAVAILABLE', suggestedSecurityLevel: null, reasonCodes: ['LOW_CONFIDENCE'] },
    preview, /千问建议仅供参考/)
  assert.equal(await level.inputValue(), '')
  assert(!(await level.locator('option[value=PUBLIC]').isDisabled()))
  assert.equal(await button('选用高度机密').count(), 0)
  assert.equal(state.writes.length, 0)
}

async function manual({ page, state, button, open }) {
  await open()
  const input = page.getByLabel('选择文件', { exact: true })
  const level = page.getByLabel(/^文件密级/)
  const confirm = page.getByLabel('我已确认最终密级')
  await input.setInputFiles(fixture('手动.txt'))
  state.replies.push({ body: { ...payroll, reasonCodes: ['RAW_MARKER'], confidence: 103 } })
  await button('检查并建议密级').click()
  await page.getByText(/未取得有效建议/).waitFor()
  assert.equal(await page.getByText(/RAW_MARKER/).count(), 0)
  await level.selectOption('INTERNAL')
  await confirm.check()
  state.rejected = true
  await button('上传').click()
  await page.getByText(/最低密级.*机密/).waitFor()
  assert(!(await confirm.isChecked()) && await button('上传').isDisabled())
  assert.equal(state.writes.length, 1)
  await button('选用机密').click()
  await confirm.check()
  await button('上传').click()
  await page.waitForURL('**/files/*')
  assert.deepEqual(state.writes, [['手动.txt','INTERNAL'],['手动.txt','CONFIDENTIAL']])
}

/** 不可用与拒绝不能共用同一条“手动继续”提示，重新检查也不能顺带提交。 */
async function screening({ page, state, button, open }) {
  await open()
  const input = page.getByLabel('选择文件', { exact: true })
  const confirm = page.getByLabel('我已确认最终密级')
  await input.setInputFiles(fixture('一.txt'))
  await page.getByLabel(/^文件密级/).selectOption('INTERNAL')
  await confirm.check()
  state.replies.push({ status: 503, body: { code: 'FILE_SCAN_UNAVAILABLE' } },
    { body: { ...payroll, suggestedSecurityLevel: 'PUBLIC' } },
    { body: { ...phone, confidence: 100 } },
    { body: { ...phone, status: 'UNAVAILABLE', suggestedSecurityLevel: null, reasonCodes: ['LOW_CONFIDENCE'] } })
  await button('检查并建议密级').click()
  await page.getByText(/安全检测暂不可用/).waitFor()
  assert(await confirm.isDisabled() && !await confirm.isChecked())
  for (let i = 0; i < 2; i++) {
    const response = page.waitForResponse('**/file-level-advice')
    await button('重新检查').click()
    await response
    await page.getByText(/未取得有效建议/).waitFor()
    assert.equal(await page.getByText(/个人工资明细|疑似手机号/).count(), 0)
  }
  await button('重新检查').click()
  await page.getByText(/内容不足以判断密级/).waitFor()
  await confirm.check()
  assert(await button('上传').isEnabled())
  assert.deepEqual([state.suggestions.length, state.writes.length], [4, 0])
}

async function batch({ page, state, button, open, narrow }) {
  await open()
  await page.getByLabel('选择文件', { exact: true }).setInputFiles([
    fixture('一.txt'), fixture('二.txt'), fixture('三.txt'), fixture('四.pdf')])
  const queue = page.getByRole('region', { name: '上传清单' })
  const confirm = queue.getByLabel(/我已核对待上传文件/)
  const bulk = queue.getByLabel('统一填入密级')
  await bulk.selectOption('INTERNAL')
  await confirm.check()
  state.replies.push({ body: phone }, { body: payroll }, { body: release('PUBLIC', 'PUBLIC_NOTICE', 37) })
  await button('检查 3 份 TXT').click()
  await button('选用 2 项建议').click()
  assert(!(await confirm.isChecked()))
  await bulk.selectOption('PUBLIC')
  await queue.getByText(/已有更高密级或建议/).waitFor()
  await narrow()
  assert.deepEqual(state.suggestions, ['一.txt','二.txt','三.txt'])
  await confirm.check()
  await button('上传 4 份文件').click()
  await queue.getByText(/已上传 4 份/).waitFor()
  assert.deepEqual(state.writes, [['一.txt','CONFIDENTIAL'],['二.txt','RESTRICTED'],['三.txt','INTERNAL'],['四.pdf','INTERNAL']])
}

/** 清单手动选档过低，服务端只拒绝本行。更正后单独重试，不重复上传其余成功项。 */
async function rejectedRow({ page, state, button, open }) {
  await open()
  await page.getByLabel('选择文件', { exact: true }).setInputFiles([fixture('低.txt'), fixture('高.txt')])
  const queue = page.getByRole('region', { name: '上传清单' })
  const ack = queue.getByLabel(/我已核对待上传文件/)
  await queue.getByLabel('统一填入密级').selectOption('INTERNAL')
  await ack.check()
  state.rejected = true
  await button('上传 2 份文件').click()
  await queue.getByText(/已上传 1 份.*失败 1 份/).waitFor()
  await queue.getByText(/最低密级.*机密/).waitFor()
  assert(await button('重试，低.txt').isDisabled())
  assert.equal(state.writes.length, 2)
  await button('低.txt，选用机密').click()
  assert(!(await ack.isChecked()))
  await ack.check()
  await button('重试，低.txt').click()
  await queue.getByText(/已上传 2 份/).waitFor()
  assert.deepEqual(state.writes, [['低.txt','INTERNAL'],['高.txt','INTERNAL'],['低.txt','CONFIDENTIAL']])
}

async function versions({ page, state, button, narrow }) {
  const url = origin + '/files/' + metadata.id
  const ack = page.getByLabel('已核对权限和分享影响')
  await page.goto(url)
  await button('上传新版本').click()
  const input = page.locator('.version-form input[type=file]')
  await input.setInputFiles(fixture('新版.txt'))
  state.replies.push({ body: payroll })
  await button('检查并建议密级').click()
  await page.getByText(/个人工资明细.*51/).waitFor()
  await button('选用高度机密').click()
  await page.getByText(/原有文件授权将撤销/).waitFor()
  await ack.check()
  await input.setInputFiles(fixture('新版.txt', '正文已换'))
  assert(!(await ack.isChecked()))
  assert.equal(await page.getByLabel(/^新版密级/).inputValue(), 'INTERNAL')
  await ack.check()
  state.conflict = 'CONFIDENTIAL'
  await button('确认上传新版本').click()
  await page.getByText(/最低密级.*机密/).waitFor()
  assert(!(await ack.isChecked()) && await button('确认上传新版本').isDisabled())
  assert.equal(state.versions.length, 1)
  await narrow()
  await ack.check()
  await button('确认上传新版本').click()
  await page.getByText(/已生成版本 3/).waitFor()
  assert.equal(page.url(), url)
  await page.goto(url)
  await button('查看版本').click()
  await button('用版本 1 创建新版').click()
  await page.getByLabel('版本说明（可选）').fill('合成说明')
  await ack.check()
  state.conflict = 'RESTRICTED'
  await button('确认恢复为新版本').click()
  await page.getByText(/提高至高度机密后/).waitFor()
  assert(!(await ack.isChecked()) && await button('确认恢复为新版本').isDisabled())
  assert.equal(state.versions.length, 3)
  await ack.check()
  await button('确认恢复为新版本').click()
  await page.getByText(/已生成版本 3/).waitFor()
  assert.equal(page.url(), url)
  assert.deepEqual(state.versions, [[false,uid(4),'INTERNAL',''],[false,uid(4),'CONFIDENTIAL',''],
    [true,uid(4),'INTERNAL','合成说明'],[true,uid(4),'RESTRICTED','合成说明']])
  assert.deepEqual(state.suggestions, ['新版.txt'])
}

/** 表单打开期间同一版已获准降级，或者服务器没有给出可确认的升密档位，均不得自动重交。 */
async function outdated({ page, state, button }) {
  for (const stale of [true, false]) {
    await page.goto(origin + '/files/' + metadata.id)
    await button('上传新版本').click()
    await page.locator('.version-form input[type=file]').setInputFiles(fixture('新版.txt'))
    await page.getByLabel('已核对权限和分享影响').check()
    state.levelChanged = stale
    state.conflict = 'INVALID'
    await button('确认上传新版本').click()
    await page.getByText(stale ? /版本或密级已变化/ : /未能核对新密级/).waitFor()
    assert.equal(await button('确认上传新版本').count(), 0)
    assert(await button('刷新文件详情').isVisible())
  }
  assert.deepEqual(state.versions, [[false,uid(4),'INTERNAL',''], [false,uid(4),'INTERNAL','']])
}

/** 从带来源的详情写入时，许可只从原版指向本次创建的新编号，恢复时不能指向所选历史版。 */
async function fromSource({ page, state, button }) {
  const address = version => origin + '/files/' + metadata.id + '?sourceVersion=' + version
  const next = { ...metadata, currentVersionId: uid(5), versionNumber: 3 }
  const open = async restore => {
    state.current = metadata
    await page.goto(address(metadata.currentVersionId))
    if (restore) {
      await button('查看版本').click()
      await button('用版本 1 创建新版').click()
    } else {
      await button('上传新版本').click()
      await page.locator('.version-form input[type=file]').setInputFiles(fixture('新版.txt'))
    }
    await page.getByLabel('已核对权限和分享影响').check()
    await button(restore ? '确认恢复为新版本' : '确认上传新版本').click()
  }
  state.afterWrite = next
  for (const restore of [false, true]) {
    await open(restore)
    await page.getByText(/已生成版本 3|这份文件已经换版/).waitFor()
    assert.equal(page.url(), address(next.currentVersionId))
    await page.getByText(/已生成版本 3，原分享已终止/).waitFor()
    assert.deepEqual(state.versions.at(-1), [restore, metadata.currentVersionId, 'INTERNAL', ''])
    // 重新打开的链接应明确指向刚才创建的版本，页面刷新不能重发写请求。
    await page.reload()
    await button('上传新版本').waitFor()
  }
  assert.equal(state.versions.length, 2)

  // 同档位、版本号相同都不能代替文件和版本的完整编号。并发更新不得悄悄跟随最新版。
  for (const changed of [{ currentVersionId: uid(6), versionNumber: 4 }, { currentVersionId: uid(7) },
    { versionNumber: 4 }, { id: uid(8) }]) {
    state.afterWrite = { ...next, ...changed }
    await open(false)
    await page.getByText(/这份文件已经换版|文件信息已变化/).waitFor()
    assert.equal(await page.getByText(/已生成版本/).count(), 0)
    assert.equal(await button('上传新版本').count(), 0)
    assert.equal(page.url(), address(metadata.currentVersionId))
  }
  assert.equal(state.versions.length, 6)

  // 任何一次无法确认的写入都保留核对入口。即使刷新后刚好出现新版，也不能把它归到本次操作。
  state.afterWrite = next
  for (const [restore, receipt, status] of [[true, { restoreFromId: null }], [false, { id: '未知' }],
    [false, { number: 4 }], [false, { uploadedBy: { id: uid(8) } }], [false, {}, 202]]) {
    state.receipt = receipt
    state.receiptStatus = status
    await open(restore)
    await page.getByText(/未能确认更新结果/).waitFor()
    assert.equal(await page.locator('.version-form').count(), 0)
    await button('刷新文件详情').click()
    await page.getByText(/这份文件已经换版/).waitFor()
    assert.equal(page.url(), address(metadata.currentVersionId))
  }
  assert.equal(state.versions.length, 11)
}

const browser = await firefox.launch()
let stage = ''
try {
  for (const check of [single, qwen, researchPreview, manual, screening, batch, rejectedRow, versions, outdated, fromSource]) {
    stage = check.name
    const ui = await prepare(browser)
    try {
      await check(ui)
      assert.equal(ui.state.errors, 0)
    } finally { await ui.context.close() }
  }
  console.log('本机正文分级与版本确认通过')
} catch (cause) {
  const line = cause.stack?.match(/verify-level-advice\.mjs:(\d+)/)?.[1] ?? '0'
  console.error('分级验收未通过', stage, line, cause.name)
  process.exitCode = 1
} finally { await browser.close() }
