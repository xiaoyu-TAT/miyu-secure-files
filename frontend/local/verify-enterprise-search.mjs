/**
 * Firefox 只加载本机编译产物和内存合成回执。验证输入、提交、降级、关闭、过期和来源导航，
 * 不触发真实模型、数据库或文件读取。服务端授权与引用复核另由真实接口验收。
 */
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { workspaceTotals } from './workspace-fixtures.mjs'

const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR ?? '.', 'package.json'))('playwright')
const origin = 'https://enterprise-search.test'
const id = n => '70000000-0000-4000-8000-' + String(n).padStart(12, '0')
const actor = { id: id(1), name: '合成资料员', roleCodes: ['EMPLOYEE'], roleNames: ['资料员'],
  permissions: ['MANAGE_FILES', 'UPLOAD_FILES'], menus: ['FILES'] }
const folder = id(9)
const query = '哪些合同约定延期赔偿？'
const sources = [1, 2].map(n => ({
  fileId: id(10 + n), versionId: id(20 + n), generation: id(30 + n), number: n + 5,
  securityLevel: 'INTERNAL', versionNumber: n + 1, location: '第' + (n + 5) + '段',
  name: n === 1 ? '样例' + 'A'.repeat(120) + '.txt' : '合成交付协议.txt',
  excerpt: n === 1 ? '验收后付款。<em>原样展示</em>' : '逾期交付按约定赔偿。',
}))
const files = sources.map(source => ({ id: source.fileId, name: source.name, currentVersionId: source.versionId,
  previewAvailable: true, securityLevel: 'INTERNAL', owner: { id: id(8), name: '合成采购员' },
  permissions: ['VIEW', 'DOWNLOAD'], requestApplicantId: null, sizeBytes: 127 }))
const local = { route: 'LOCAL', reason: 'LOCAL_SELECTED', attempt: 'NONE',
  scopeCount: 2, searchableCount: 2, sources, citations: [] }
const hybrid = { ...local, route: 'HYBRID', reason: 'WITH_SOURCES', attempt: 'CONTEXT',
  answer: sources[1].excerpt + ' [2]', citations: [2] }
const button = (root, name) => root.getByRole('button', { name, exact: true })

/** 模拟真实工作台同源流程。任何未知请求（尤其是域外请求）都会使本次检查失败。 */
async function prepare(context) {
  const page = await context.newPage()
  page.setDefaultTimeout(8000)
  const state = { problems: [], queries: [], references: [], details: [], reply: local, mode: 'ok', expired: false,
    refreshes: 0, identityChecks: 0, queryOnce401: false, sourceOnce401: false, differentAccount: false }
  page.on('pageerror', () => state.problems.push('页面脚本错误'))
  page.on('console', event => {
    if (event.text().includes(query) || event.text().includes(sources[1].excerpt)) state.problems.push('控制台出现搜索内容')
  })
  await context.route('**/*', async route => {
    const req = route.request()
    const url = new URL(req.url())
    const refuse = () => { state.problems.push(url.pathname); return route.abort() }
    if (url.origin !== origin || decodeURIComponent(url.search).includes(query)) return refuse()
    if (req.isNavigationRequest() && url.pathname === '/employee') return route.fulfill({ path: resolve(dist, 'index.html') })
    if (/^\/assets\/[\w.-]+$/.test(url.pathname)) return route.fulfill({ path: resolve(dist, '.' + url.pathname) })
    if (!url.pathname.startsWith('/api/v1/')) return refuse()
    const send = (json, status = 200) => route.fulfill({ json, status })
    const path = url.pathname.slice('/api/v1'.length)
    if (path === '/auth/refresh') {
      state.refreshes += 1
      return state.expired ? send({ code: 'UNAUTHENTICATED' }, 401)
        : send({ accessToken: 'fixture-' + state.refreshes, mustChangePassword: false })
    }
    if (path === '/auth/captcha') return send({ code: 'UNAVAILABLE' }, 503)
    if (path.startsWith('/enterprise-search/')) {
      if (url.search || req.method() !== 'POST' || !req.headers().authorization
        || req.headers()['content-type'] !== 'application/json') return refuse()
      const payload = req.postDataJSON()
      if (path === '/enterprise-search/query') {
        state.queries.push(payload)
        if (state.expired || state.queryOnce401) {
          state.queryOnce401 = false
          return send({ code: 'UNAUTHENTICATED' }, 401)
        }
        if (state.pause) {
          const pause = state.pause
          state.pause = undefined
          pause.entered()
          await pause.resume
          // 允许旧请求被浏览器取消。即便迟到的是有效回执也不能覆盖新查询。
          return send(hybrid)
        }
        if (state.mode === 'changed') return send({ code: 'SEARCH_SCOPE_CHANGED' }, 409)
        if (payload.scope === 'FILE' && payload.format === 'pdf') return send({ code: 'NOT_FOUND' }, 404)
        if (state.mode === 'offline') return route.abort('connectionreset')
        return send(state.reply)
      }
      if (path === '/enterprise-search/sources/resolve') {
        state.references.push(payload)
        if (state.sourceOnce401) {
          state.sourceOnce401 = false
          return send({ code: 'UNAUTHENTICATED' }, 401)
        }
        if (state.mode === 'revoked') return send({ code: 'NOT_FOUND' }, 404)
        const source = sources.find(row => row.fileId === payload.fileId)
        return send(state.mode === 'different' ? { ...source, generation: id(99) } : source)
      }
      return refuse()
    }
    // 只有换版场景赋予当前账号所有者身份。响应各自暂停，允许测试准确控制预览或写入晚于导航。
    const owned = state.owned
    if (owned && path === '/files/' + owned.id + '/versions' && req.method() === 'POST') {
      const form = await new Response(req.postDataBuffer(), { headers: { 'content-type': req.headers()['content-type'] } }).formData()
      state.writes.push(form.get('expectedCurrentVersionId'))
      if (state.writeGate) await state.writeGate
      state.owned = { ...owned, currentVersionId: id(92), versionNumber: owned.versionNumber + 1 }
      if (state.missingReceipt) return route.abort('connectionreset')
      return send({ id: state.owned.currentVersionId, number: state.owned.versionNumber, current: true,
        uploadedBy: actor, restoreFromId: null }, 201)
    }
    if (req.method() !== 'GET') return refuse()
    if (owned && path === '/files/' + owned.id + '/preview') {
      state.previews.push(url.searchParams.get('expectedVersionId'))
      if (state.previewGate) await state.previewGate
      return route.fulfill({ contentType: 'text/plain', body: '合成正文版本 ' + owned.versionNumber })
    }
    if (path === '/me') {
      state.identityChecks += 1
      return send(state.differentAccount ? { ...actor, id: id(2) } : actor)
    }
    if (path === '/dashboard') return send({ asOf: '2026-12-30T02:00:00Z', availableRequests: 0, pendingReviews: 0,
      pendingFileReviews: 0, expiringFiles: 0, recentUpdates: 0, reviewUpdates: 0, expiring: [], updates: [] })
    if (path === '/file-capabilities') return send({ allowedExtensions: ['txt'], attachmentOnlyExtensions: [],
      maxUploadBytes: 100000, quotaBytes: 1000000, shareMaxDays: 7, localClassificationEnabled: false })
    if (path === '/workspace/summary') {
      const scope = url.searchParams.get('scope')
      return send(workspaceTotals(scope, scope === 'FILES' ? files : []))
    }
    if (path === '/folders/' + folder + '/path') return send([{ id: folder, name: '合成采购' }])
    if (path === '/files' || path === '/access-requests' || path === '/workspace/request-notices') {
      const rows = path === '/files' && !url.searchParams.has('parentId') ? files : []
      return send({ page: 1, total: rows.length, items: rows, size: Number(url.searchParams.get('size') ?? 20) })
    }
    const file = files.find(entry => path === '/files/' + entry.id)
    if (file) {
      state.details.push(file.id)
      if (file.id === owned?.id) return send(owned)
      return send(state.mode === 'newVersion' ? { ...file, currentVersionId: id(98) } : file)
    }
    return refuse()
  })
  return { page, state }
}

/** 除横向滚动，还检查下拉箭头是否遮字、触控高度和视口边界。 */
async function layout(dialog) {
  // 弹窗提交后浏览器会同时处理原生焦点、滚动和异步字体。按照用户实际看到的首帧完成状态测量。
  await dialog.evaluate(async () => {
    await document.fonts.ready
    await new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))
  })
  const report = await dialog.evaluate(node => {
    const rect = node.getBoundingClientRect()
    const field = document.createElement('canvas').getContext('2d')
    const clipped = Array.from(node.querySelectorAll('select')).some(select => {
      const style = getComputedStyle(select)
      field.font = style.fontSize + ' ' + style.fontFamily
      const text = select.selectedOptions[0].textContent
      return field.measureText(text).width + parseFloat(style.paddingLeft) + parseFloat(style.paddingRight) > select.clientWidth + 1
    })
    const first = node.querySelector('.source-footer button')?.getBoundingClientRect()
    return {
      fits: rect.left >= 0 && rect.right <= innerWidth && rect.top >= 0 && rect.bottom <= innerHeight + 1,
      overflow: node.scrollWidth > node.clientWidth + 1,
      clipped,
      splitNumber: [...node.querySelectorAll('.ordinal')].some(element =>
        element.getBoundingClientRect().height > parseFloat(getComputedStyle(element).lineHeight) + 1),
      firstOutside: !!first && (first.top < rect.top || first.bottom > rect.bottom + 1),
      tooSmall: [...node.querySelectorAll('button, select, input[type="text"], .cloud-option')]
        .some(element => element.getBoundingClientRect().height < 43.9),
    }
  })
  assert.deepEqual(report, { fits: true, overflow: false, clipped: false, splitNumber: false, firstOutside: false, tooSmall: false })
}

async function inspect(browser, width) {
  const context = await browser.newContext({ viewport: { width, height: width < 400 ? 660 : 760 },
    reducedMotion: 'reduce', locale: 'zh-CN', serviceWorkers: 'block' })
  try {
    const { page, state } = await prepare(context)
    const modal = page.getByTestId('enterprise-search-dialog')
    const launch = page.getByTestId('enterprise-search-trigger')
    const text = modal.getByRole('textbox', { name: '关键词或问题' })
    const scope = modal.getByRole('combobox', { name: '搜索范围' })
    const level = modal.getByRole('combobox', { name: '密级' })
    const format = modal.getByRole('combobox', { name: '文件类型' })
    const cloud = modal.getByRole('checkbox', { name: '本次使用云端辅助' })
    const submit = button(modal, '搜索')
    const rows = modal.getByTestId('enterprise-search-source')
    const status = modal.getByTestId('enterprise-search-status')
    const attempt = modal.getByTestId('enterprise-search-attempt')
    const problem = modal.getByRole('alert')
    const open = () => launch.click()
    const reset = async () => {
      await page.keyboard.press('Escape')
      await modal.waitFor({ state: 'detached' })
      assert(await launch.evaluate(node => document.activeElement === node))
      await open()
      assert.equal(await text.inputValue(), '')
      assert.equal(await rows.count(), 0)
      assert.equal(await cloud.isChecked(), false)
    }
    const submitAndRead = async () => {
      await submit.click()
      await status.waitFor()
    }

    await page.goto(origin + '/employee')
    await launch.focus()
    await page.keyboard.press('Enter')
    await text.waitFor()
    assert(await text.evaluate(el => document.activeElement === el))
    assert.equal(await scope.inputValue(), 'READABLE')
    assert.equal(await scope.locator('option').count(), 2)
    assert(await submit.isDisabled())
    assert(!(await cloud.isChecked()))
    await text.fill('文'.repeat(513))
    await problem.waitFor()
    assert(await submit.isDisabled())
    assert.equal(state.queries.length, 0)
    await text.fill(query)
    await text.press('Enter')
    await status.waitFor()
    assert.match(await status.innerText(), /本机结果/)
    assert.match(await attempt.innerText(), /未尝试向云端发送/)
    assert.deepEqual(state.queries.at(-1), { question: query, scope: 'READABLE', cloud: false })
    assert.equal(await rows.count(), 2)
    assert.match(await rows.first().innerText(), /<em>原样展示<\/em>/)
    assert.equal(await rows.locator('em').count(), 0)
    await layout(modal)

    // 云端需逐次勾选。输入改变时撤去上一轮同意，机密和不支持外发的文件类型只能在本机搜。
    await cloud.check()
    await scope.selectOption('MINE')
    assert(!(await cloud.isChecked()))
    assert.equal(await rows.count(), 0)
    await level.selectOption('RESTRICTED')
    await format.selectOption('xlsx')
    assert(await cloud.isDisabled())
    await layout(modal)
    await level.selectOption('INTERNAL')
    await format.selectOption('txt')
    await cloud.check()
    await modal.getByText(/发出后无法收回/).waitFor()
    state.reply = hybrid
    await submitAndRead()
    assert.deepEqual(state.queries.at(-1), { question: query, scope: 'MINE', level: 'INTERNAL', format: 'txt', cloud: true })
    assert.match(await status.innerText(), /云端辅助/)
    assert.match(await attempt.innerText(), /问题和文件摘录，云端可能已收到/)
    assert(!(await cloud.isChecked()))
    assert.equal(await rows.count(), 2)
    assert.match(await rows.first().innerText(), /逾期交付/)
    assert.match(await rows.first().innerText(), /第 3 版 · 第7段/)
    await layout(modal)
    const saved = await page.evaluate(() => JSON.stringify([localStorage, sessionStorage, history.state, location.href]))
    assert(!saved.includes(query) && !saved.includes(sources[1].excerpt))

    // 引文编号为 2，原件中段号为 7。后端返回另一批次时，不能误开当前文件。
    state.mode = 'different'
    await button(modal, '查看来源 2').click()
    await problem.waitFor()
    const { fileId, versionId, generation, number } = sources[1]
    assert.deepEqual(state.references.at(-1), { fileId, versionId, generation, number })
    assert.equal(await rows.count(), 0)
    assert.equal(state.details.length, 0)
    assert.match(await problem.innerText(), /重新搜索/)
    assert.match(await attempt.innerText(), /问题和文件摘录，云端可能已收到/)
    state.mode = 'ok'

    // 保护范围、模型无依据、未命中、覆盖不全不可混成同一个成功提示。
    state.reply = { ...local, reason: 'PROTECTED_SCOPE', searchableCount: 1, sources: [sources[0]] }
    await level.selectOption('')
    await cloud.check()
    await submitAndRead()
    await modal.getByText(/范围内有机密/).waitFor()
    assert.match(await status.innerText(), /可读 2 份，已查 1 份/)
    assert.match(await attempt.innerText(), /未尝试向云端发送/)
    state.reply = { ...local, reason: 'MODEL_UNAVAILABLE', attempt: 'QUESTION' }
    await cloud.check()
    await submitAndRead()
    assert.match(await status.innerText(), /本机结果/)
    assert.match(await attempt.innerText(), /问题，云端可能已收到。未发送文件摘录/)
    state.reply = { ...local, reason: 'NO_EVIDENCE', attempt: 'CONTEXT', sources: [] }
    await cloud.check()
    await submitAndRead()
    await modal.getByText(/没找到相关内容/).waitFor()
    assert.match(await status.innerText(), /本机结果/)
    assert.match(await attempt.innerText(), /问题和文件摘录，云端可能已收到/)
    assert.equal(await rows.count(), 0)

    // 回执丢失时不得假定没发出去。不勾选时若返回尝试记录、缺字段或混排只有问题，也拒绝显示。
    state.mode = 'offline'
    await cloud.check()
    await submit.click()
    await problem.waitFor()
    assert.match(await attempt.innerText(), /无法确认发送进度。云端可能已收到/)
    assert(!(await cloud.isChecked()))
    state.mode = 'ok'
    state.reply = { ...local, attempt: 'QUESTION' }
    await submit.click()
    await problem.waitFor()
    assert.match(await problem.innerText(), /记录与本次选择不符/)
    for (const reply of [{ ...local, attempt: undefined }, { ...local, attempt: 'OTHER' }, { ...hybrid, attempt: 'QUESTION' }]) {
      state.reply = reply
      await cloud.check()
      await submit.click()
      await problem.waitFor()
      assert.match(await problem.innerText(), /结果不完整/)
      assert.match(await attempt.innerText(), /无法确认发送进度/)
      assert.equal(await rows.count(), 0)
    }

    // 无来源的回答不能显示；无论请求失败还是关闭后再打开，都不能自动重发用户的问题。
    state.reply = { ...hybrid, answer: '没有对应依据', citations: [8] }
    await cloud.check()
    const count = state.queries.length
    await submit.click()
    await problem.waitFor()
    assert.equal(state.queries.length, count + 1)
    assert.equal(await rows.count(), 0)
    assert(!(await cloud.isChecked()))
    assert(!(await modal.innerText()).includes('没有对应依据'))
    await reset()

    if (width === 320 || width === 1280) {
      // 用明确的路由同步点释放第一次检索。新弹窗只能展示第二次搜索的结果。
      let release, received
      // 浏览器报告发出请求时，模拟服务未必已经接手。等它明确锁定第一条，再关闭弹窗，
      // 避免第二条正常请求意外拿到属于第一条的暂停条件。
      const entered = new Promise((resolve, reject) => {
        const timeout = setTimeout(() => reject(new Error('模拟服务未收到首轮检索')), 8000)
        received = () => { clearTimeout(timeout); resolve() }
      })
      state.pause = { entered: received, resume: new Promise(resolve => { release = resolve }) }
      await text.fill(query)
      await cloud.check()
      await Promise.all([submit.click(), entered])
      await reset()
      state.reply = { ...local, reason: 'EMPTY_SCOPE', scopeCount: 0, searchableCount: 0, sources: [] }
      await text.fill('第二次查询')
      await submitAndRead()
      await modal.getByText(/没有可读文件/).waitFor()
      release()
      await layout(modal)
      assert.equal(await rows.count(), 0)
      assert.equal(await text.inputValue(), '第二次查询')
    }

    await page.goto(origin + '/employee?scope=PERSONAL&folder=' + folder)
    await open()
    assert.equal(await scope.inputValue(), 'FOLDER')
    await modal.getByText(/不含子文件夹/).waitFor()
    state.reply = local
    await text.fill(query)
    await submitAndRead()
    assert.deepEqual(state.queries.at(-1), { question: query, scope: 'FOLDER', targetId: folder, cloud: false })
    state.mode = 'revoked'
    await button(modal, '查看来源 1').click()
    await problem.waitFor()
    assert.equal(await rows.count(), 0)
    assert.equal(state.details.length, 0)
    state.mode = 'ok'
    await submitAndRead()
    // 来源复核仅携带四个定位字段，允许登录恢复后自动重试，不得重新发起检索。
    const beforeSource = { queries: state.queries.length, references: state.references.length, refreshes: state.refreshes }
    state.sourceOnce401 = true
    await button(modal, '查看来源 2').click()
    await page.waitForURL(origin + '/files/' + fileId + '?sourceVersion=' + versionId)
    assert.equal(state.refreshes, beforeSource.refreshes + 1)
    assert.equal(state.queries.length, beforeSource.queries)
    assert.deepEqual(state.references.slice(beforeSource.references), Array(2).fill({ fileId, versionId, generation, number }))
    await open()
    assert.equal(await scope.inputValue(), 'FILE')
    state.reply = { ...local, scopeCount: 1, searchableCount: 1, sources: [sources[1]] }
    await text.fill(query)
    await submitAndRead()
    assert.deepEqual(state.queries.at(-1), { question: query, scope: 'FILE', targetId: fileId, cloud: false })
    assert.equal(state.details.at(-1), fileId)
    await layout(modal)
    await format.selectOption('pdf')
    await submit.click()
    await problem.waitFor()
    assert.match(await problem.innerText(), /核对密级、文件类型和查看权限/)
    assert.equal(await rows.count(), 0)
    await format.selectOption('')

    // 详情可以切回全部范围。点击另一份文件后，若实际加载详情时已换版，应看到提示而非新正文。
    await scope.selectOption('READABLE')
    state.reply = local
    state.mode = 'changed'
    await submit.click()
    await problem.waitFor()
    assert.match(await problem.innerText(), /重新搜索/)
    state.mode = 'newVersion'
    await submitAndRead()
    await button(modal, '查看来源 1').click()
    await page.getByText(/这份文件已经换版/).waitFor()
    assert.equal(state.details.at(-1), sources[0].fileId)
    assert.equal(await page.getByTestId('enterprise-search-trigger').count(), 0)

    await page.goto(origin + '/employee')
    await open()
    // 只让第一次请求失败。若仍沿用通用请求的自动重试，第二次会成功并错误展示云端结果。
    await text.fill(query)
    await cloud.check()
    const beforeQuery = { queries: state.queries.length, refreshes: state.refreshes, checks: state.identityChecks }
    state.queryOnce401 = true
    state.reply = hybrid
    await submit.click()
    await problem.or(status).waitFor()
    assert.equal(state.queries.length, beforeQuery.queries + 1)
    assert.equal(state.refreshes, beforeQuery.refreshes + 1)
    assert.equal(state.identityChecks, beforeQuery.checks + 1)
    assert.equal(await rows.count(), 0)
    assert.match(await problem.innerText(), /登录已恢复.*没有重发问题.*重新勾选/)
    assert.match(await attempt.innerText(), /无法确认发送进度/)
    assert.equal(await text.inputValue(), query)
    assert(!(await cloud.isChecked()))
    state.reply = local
    await submitAndRead()
    assert.equal(state.queries.length, beforeQuery.queries + 2)
    assert.deepEqual(state.queries.at(-1), { question: query, scope: 'READABLE', cloud: false })
    await cloud.check()
    state.reply = hybrid
    await submitAndRead()
    assert.equal(state.queries.length, beforeQuery.queries + 3)
    assert.deepEqual(state.queries.at(-1), { question: query, scope: 'READABLE', cloud: true })
    assert.match(await status.innerText(), /云端辅助/)
    // 恢复登录也不替员工重发本机问题。此时没有勾选云端，不应出现可能已向云端发送的提示。
    state.queryOnce401 = true
    await submit.click()
    await problem.or(status).waitFor()
    assert.equal(state.queries.length, beforeQuery.queries + 4)
    assert.match(await problem.innerText(), /登录已恢复.*没有重发问题/)
    assert.doesNotMatch(await problem.innerText(), /云端/)
    assert.equal(await attempt.count(), 0)
    await text.fill('核对登录有效期')
    state.expired = true
    await submit.click()
    await page.getByText(/会话已失效，请重新登录/).waitFor()
    assert.equal(await modal.count(), 0)
    if (width === 320 || width === 1280) {
      // 刷新本身成功但账号已变时，必须离开旧工作台，不能保留问题给下一位员工。
      state.expired = false
      await page.goto(origin + '/employee')
      await open()
      await text.fill(query)
      await cloud.check()
      const prior = state.queries.length
      state.queryOnce401 = true
      state.differentAccount = true
      await submit.click()
      await page.getByText(/会话已失效，请重新登录/).waitFor()
      assert.equal(await modal.count(), 0)
      assert.equal(state.queries.length, prior + 1)
    }
    assert.deepEqual(state.problems, [])
  } finally {
    await context.close()
  }
}

/** 串联真实来源入口和版本表单。切换文件或收到旧版正文时，不允许异步回执覆盖此刻正在看的内容。 */
async function ownerFromSource(browser, scenario) {
  const context = await browser.newContext({ viewport: { width: 390, height: 840 }, reducedMotion: 'reduce',
    locale: 'zh-CN', serviceWorkers: 'block' })
  let release
  try {
    const { page, state } = await prepare(context)
    const current = sources[1]
    state.owned = { ...files[1], versionNumber: current.versionNumber, owner: actor,
      permissions: ['VIEW', 'DOWNLOAD', 'EDIT'] }
    state.writes = []
    state.previews = []
    const openSource = async index => {
      await page.getByTestId('enterprise-search-trigger').click()
      const dialog = page.getByTestId('enterprise-search-dialog')
      await dialog.getByRole('combobox', { name: '搜索范围' }).selectOption('READABLE')
      await dialog.getByRole('textbox', { name: '关键词或问题' }).fill(query)
      await button(dialog, '搜索').click()
      await button(dialog, '查看来源 ' + (index + 1)).click()
      await page.waitForURL(origin + '/files/' + sources[index].fileId + '?sourceVersion=' + sources[index].versionId)
      await button(page, '查看正文').waitFor()
    }
    await page.goto(origin + '/employee')
    await openSource(1)
    const original = page.url()
    const preview = button(page, '查看正文')
    const reader = page.getByRole('region', { name: '预览阅读区' })
    if (scenario === 'latePreview') {
      state.previewGate = new Promise(resolve => { release = resolve })
      await Promise.all([page.waitForRequest('**/preview?*'), preview.click()])
    } else {
      await preview.click()
      await reader.getByText('合成正文版本 3').waitFor()
    }
    await button(page, '上传新版本').click()
    await page.locator('.version-form input[type=file]').setInputFiles({
      name: '合成新版.txt', mimeType: 'text/plain', buffer: Buffer.from('合成新版'),
    })
    await page.getByLabel('已核对权限和分享影响').check()
    state.missingReceipt = scenario === 'missingReceipt'
    if (scenario === 'otherFile') state.writeGate = new Promise(resolve => { release = resolve })
    await Promise.all([page.waitForRequest('**/versions'), button(page, '确认上传新版本').click()])
    if (scenario === 'otherFile') {
      await openSource(0)
      const other = page.url()
      const completed = page.waitForResponse('**/versions')
      release()
      await completed
      await button(page, '刷新权限').click()
      await page.getByRole('heading', { name: sources[0].name, exact: true }).waitFor()
      assert.equal(page.url(), other)
      assert.equal(await page.getByText(/已生成版本/).count(), 0)
    } else if (state.missingReceipt) {
      await page.getByText(/未能确认更新结果/).waitFor()
      assert.equal(page.url(), original)
      assert.equal(await button(page, '确认上传新版本').count(), 0)
      assert(await button(page, '刷新文件详情').isVisible())
    } else {
      await page.getByText(/已生成版本 4|这份文件已经换版/).waitFor()
      assert.equal(page.url(), origin + '/files/' + current.fileId + '?sourceVersion=' + id(92))
      await page.getByText(/已生成版本 4/).waitFor()
      release?.()
      // 正文请求完成后按钮才会重新可用，迟到结果此时仍须丢弃。
      await page.waitForFunction(() => Array.from(document.querySelectorAll('button'))
        .some(node => node.textContent.trim() === '查看正文' && !node.disabled))
      assert.equal(await reader.count(), 0)
      await preview.click()
      await reader.getByText('合成正文版本 4').waitFor()
      assert.deepEqual(state.previews, [current.versionId, id(92)])
    }
    assert.equal(await page.getByText('合成正文版本 3').count(), 0)
    assert.deepEqual(state.writes, [current.versionId])
    assert.deepEqual(state.problems, [])
  } finally { release?.(); await context.close() }
}

const browser = await firefox.launch()
try {
  for (const width of [320, 390, 768, 1280]) await inspect(browser, width)
  for (const scenario of ['created', 'latePreview', 'missingReceipt', 'otherFile']) await ownerFromSource(browser, scenario)
  console.log('企业文件检索界面通过。已核对四种宽度、范围和逐次云端选择、异常降级、撤权与来源换版（合成响应）。')
} finally {
  await browser.close()
}
