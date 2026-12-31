/** 用 Firefox 打开编译后的工作台。所有路由都由本机夹具返回，便于单独控制失败、迟到和已提交后丢失回执。 */
import { workspaceTotals } from './workspace-fixtures.mjs'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { mkdtemp, readFile, rm } from 'node:fs/promises'
import { execFileSync } from 'node:child_process'
import { tmpdir } from 'node:os'
import { resolve, extname } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../../', import.meta.url))
const dist = process.env.MIYU_FRONTEND_DIST ?? resolve(root, 'frontend/dist')
const require = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR ?? root, 'package.json'))
const { firefox } = require('playwright')
const origin = 'https://file-workspace.test'
const uuid = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0')
const owner = { id: uuid(100), name: '合成所有者' }
const other = { id: uuid(101), name: '合成成员' }
const capabilities = { allowedExtensions: ['txt', 'docx'], attachmentOnlyExtensions: ['docx'], maxUploadBytes: 10000000,
  shareMaxDays: 7, quotaBytes: 250000000, classificationDemoAvailable: true, localClassificationEnabled: false }
/** 按序号生成稳定的文件编号。更换所有者后用不同数据集检查旧账号内容是否残留。 */
const makeFile = (i, name, person = owner) => ({
  id: uuid(i), name, owner: person, permissions: ['VIEW', 'DOWNLOAD'], sizeBytes: 20,
  securityLevel: 'INTERNAL', previewAvailable: false, requestApplicantId: null,
})
// 每页 20 条，专门让最后一条落在第二页，验证翻页、返回和单笔批复查询。
const files = Array.from({length: 21}, (_, i) => makeFile(i + 1, '合成工作台长文件名用于列表换行与查找' + String(i + 1).padStart(2, '0') + '.txt'))
const requests = files.map((file, i) => ({ id: uuid(i + 200), fileId: file.id, fileName: file.name, applicant: owner,
  permissions: ['VIEW'], status: 'PENDING', reason: '合成查阅用途 ' + i, createdAt: '2026-12-01T08:00:00Z' }))
requests[20] = { ...requests[20], status: 'REJECTED', decisionReason: '请补充合成项目编号', decidedAt: '2026-12-02T01:00:00Z' }
const memberFile = makeFile(99, '新账号的合成文件.txt', other)

/** 按请求页码截取模拟结果，保留筛选后的总数，确保页面没有用当前行数代替总量。 */
function paginate(url, list) {
  const page = Number(url.searchParams.get('page') ?? 1)
  const size = Number(url.searchParams.get('size') ?? 20)
  return { items: list.slice((page - 1) * size, page * size), total: list.length, page, size }
}

/** 返回等待任务及主动放行函数，用它精确安排换账号、换图和旧响应的先后顺序。 */
function deferred() {
  let release
  const wait = new Promise(resolve => { release = resolve })
  return { release, wait }
}

/** 在独立浏览器上下文安装模拟路由，返回页面、可调整的接口状态和请求记录，不接触真实业务服务。 */
async function prepare(context) {
  const state = { person: owner, features: ['MANAGE_FILES', 'UPLOAD_FILES', 'REQUEST_ACCESS'], uploadPosts: 0, refreshExpired: false, directoryDown: false, policyDown: false,
    fileFailure: false, requestFailure: false, uploadMode: 'ok', unknownName: '', delayedSearch: undefined, captchaCount: 0 }
  const routes = []
  const page = context.pages()[0] ?? await context.newPage()
  // 这个 .test 域的接口全部由本文件模拟，用可见的合成 PNG 检查表单收发字段与失败后换图。
  const fixtureImage = await page.evaluate(() => {
    const canvas = document.createElement('canvas')
    canvas.width = 112
    canvas.height = 36
    const pen = canvas.getContext('2d')
    pen.fillStyle = '#202124'
    pen.fillRect(0, 0, 112, 36)
    pen.font = 'bold 24px monospace'
    pen.fillStyle = '#eeeeef'
    pen.fillText('A2B6', 18, 27)
    return canvas.toDataURL('image/png')
  })
  await context.route('**/*', async route => {
    const req = route.request()
    const url = new URL(req.url())
    assert.equal(url.origin, origin)
    const path = url.pathname.replace(/^\/api\/v1/, '')
    const json = (body, status = 200) => route.fulfill({ json: body, status })
    if (!url.pathname.startsWith('/api/v1/')) {
      const file = url.pathname.startsWith('/assets/') ? url.pathname.slice(1) : 'index.html'
      await route.fulfill({ body: await readFile(resolve(dist, file)), contentType: { '.html':'text/html', '.css':'text/css', '.js':'application/javascript', '.svg':'image/svg+xml' }[extname(file)] })
      return
    }
    // 复现两个跨组件场景。这里返回服务器已经计算出的组合，防止页面自行扩展动作。
    if (state.split && path === '/files/' + memberFile.id) return json({
      code: 'ACL_REVOKED', message: '这项授权已撤销。', details: { requestablePermissions:['VIEW'],
        requestOptions:[['VIEW']], downloadRestoresUntil:'2030-01-02T08:00:00Z', previewAvailable:false },
    },403)
    if (state.temporaryAccess && path === '/files/' + memberFile.id) return json({
      ...memberFile, ...state.temporaryAccess,
    })
    if (state.sharing && path === '/files/' + files[0].id) return json({ ...files[0], currentVersionId:uuid(800), versionNumber:1,
      requestApplicantId:other.id, requestApplicant:state.noApplicant ? null : { ...other, memberCode:'M000032' }, permissions:['VIEW','DOWNLOAD','SHARE'], previewAvailable:true })
    if (state.sharing && path === '/directory/users' && !state.directoryDown) return json([
      { ...other, memberCode:'M000032' }, { ...other, id:uuid(333), memberCode:'M000037' },
    ])
    if (state.sharing && path === '/shares' && req.method() === 'POST') {
      assert.equal(req.postDataJSON().expectedCurrentVersionId, uuid(800))
      assert(req.postDataJSON().operationId)
      state.sent.push(req.postDataJSON().inviteeIds)
      return json({ url:origin + '/s#' + 'A'.repeat(43), id:uuid(310), fileId:files[0].id },201)
    }
    routes.push({ path, query: url.search, method: req.method() })
    if (path === '/auth/refresh' && state.lateRefresh) {
      state.lateRefresh.started.release()
      await state.lateRefresh.done.wait
    }
    if (path === '/auth/captcha') {
      state.captchaCount++
      if (state.failNextImage) {
        state.failNextImage = false
        return json({ message: '合成图片暂不可用' }, 503)
      }
      const challengeId = uuid(state.captchaCount)
      state.challenge = challengeId
      const expiresIn = state.nextLifetime ?? 120
      state.nextLifetime = undefined
      const slow = state.slowImage
      if (slow) {
        state.slowImage = undefined
        slow.started.release()
        await slow.done.wait
      }
      await json({ challengeId, image: fixtureImage, expiresIn })
      slow?.finished.release()
      return
    }
    if (path === '/auth/login') {
      const proof = req.postDataJSON()
      const ok = !!proof.loginName && proof.captchaId === state.challenge && proof.captchaAnswer?.toUpperCase() === 'A2B6'
      state.challenge = undefined
      return ok ? json({ accessToken: 'synthetic-workspace-session', mustChangePassword: false })
        : json({ code: 'INVALID_CAPTCHA', message: '验证码无效，请重新填写。' }, 400)
    }
    if (path === '/auth/refresh') return state.refreshExpired
      ? json({code: 'UNAUTHENTICATED', message: '会话失效'}, 401)
      : json({ accessToken: 'synthetic-workspace-session', mustChangePassword: false })
    if (path === '/auth/logout') return json({})
    if (path === '/workspace/request-notices') return json({ items: [], page: 1, size: 5, total: 0 })
    if (path === '/dashboard') {
      if (state.reminderDown) return json({ message: '合成提醒服务暂不可用' }, 503)
      const at = '2026-12-20T02:11:00Z'
      const updates = state.reminder && state.person === owner
        ? [{ kind:'REJECTED', fileId:files[20].id, name:state.reminder, requestId:requests[20].id, at }] : []
      return json({ asOf: at, availableRequests: 0, pendingReviews: 0, expiringFiles: 0, recentUpdates: updates.length,
        expiring: [], updates: url.searchParams.get('view') === 'DETAIL' ? updates : [] })
    }
    if (path === '/me') return json({ ...state.person, email: 'synthetic@example.test', permissions: state.features, roleCodes: ['EMPLOYEE'], roleNames: ['教务资料员'], menus: ['FILES','SHARES'] })
    if (path === '/workspace/summary') {
      const scope = url.searchParams.get('scope')
      if (scope === 'FILES') {
        if (state.partialFailure) return json({message:'合成统计故障'}, 503)
        if (state.largeTotals) return json({scope, total:100001, counts:{ PUBLIC:1, INTERNAL:100000, CONFIDENTIAL:0, RESTRICTED:0 }})
        return json(workspaceTotals(scope, state.person === owner ? files : [memberFile]))
      }
      return json(workspaceTotals(scope, state.person === owner ? requests : []))
    }
    if (path === '/access-requests') return state.requestFailure ? json({message:'合成申请查询故障'}, 503) : json(paginate(url, state.person === owner
      ? requests.filter(row => !url.searchParams.has('status') || row.status === url.searchParams.get('status')) : []))
    if (path.startsWith('/access-requests/')) {
      const row = requests.find(item => path.endsWith(item.id))
      return row && row.applicant.id === state.person.id ? json(row) : json({code: 'NOT_FOUND',message: '资源不可用'}, 404)
    }
    if (path === '/directory/users') return state.directoryDown ? json({ message: '合成目录暂不可用' }, 503) :
      json([other].filter(item => item.name.includes(url.searchParams.get('q') ?? '')))
    if (path === '/file-capabilities') return state.policyDown ? json({ message: '合成策略暂不可用' }, 503) : json(capabilities)
    if (path === '/file-classification-suggestions') return json({requestId:uuid(900), source:'LOCAL_MOCK', status:'AVAILABLE',
      suggestedSecurityLevel:'CONFIDENTIAL', reason:'合成场景', modelVersion:null, expiresAt:null})
    if (path === '/files' && req.method() === 'POST') {
      ++state.uploadPosts
      if (state.queue) {
        const { names, first, complete } = state.queue
        const n = state.uploadPosts - 1
        if (n === 0) {
          first.release()
          await complete.wait
        }
        const receipt = { ...makeFile(800 + n, names[n]), updatedAt:'2030-01-02T08:00:30Z', parentId:null }
        if (n === 1) {
          state.queue.candidate = receipt
          return route.abort('connectionreset')
        }
        if (n === 2) return json({ ...receipt, name:'另一份文件.txt' },201)
        return json(receipt,201)
      }
      if (state.uploadMode === 'needsAuth') return json({code:'UNAUTHENTICATED',message:'凭据过期'}, 401)
      if (state.uploadMode === 'fail') return json({message:'合成拒绝提交'}, 503)
      const file = makeFile(500 + state.uploadPosts, state.unknownName)
      files.push(file)
      if (state.uploadMode === 'lost') return route.abort('connectionreset')
      return json(file, 201)
    }
    if (path === '/files') {
      const term = url.searchParams.get('q') ?? ''
      if (state.queue && url.searchParams.get('scope') === 'PERSONAL' && term) {
        const row = state.queue.candidate
        return json(paginate(url, row?.name === term ? [row] : []))
      }
      if (term === '过期') return json({code:'UNAUTHENTICATED',message:'会话失效'}, 401)
      if (state.fileFailure) return json({message:'合成查询故障'}, 503)
      const level = url.searchParams.get('securityLevel')
      const scope = url.searchParams.get('scope')
      const rows = (state.person === owner ? files : [memberFile]).filter(file => file.name.includes(term) &&
        (!level || file.securityLevel === level) && (scope === 'ALL' || (scope === 'MINE') === (file.owner.id === state.person.id)))
      if (state.delayedSearch?.term === term) {
        const barrier = state.delayedSearch
        barrier.started.release()
        await barrier.done.wait
      }
      const visible = state.sharing ? rows.map(row => row.id === files[0].id
        ? { ...row, permissions:[...row.permissions,'SHARE'] } : row) : rows
      return json(paginate(url, visible))
    }
    if (path.startsWith('/files/')) {
      const target = '/files/' + files[0].id
      if (state.bodyTest && path === target) {
        if (state.bodyTest.denied) return json({ code:'FORBIDDEN', message:'当前账号无权执行此操作' }, 403)
        return json({ ...files[0], previewAvailable:true, currentVersionId:uuid(800),
          integrityStatus:state.bodyTest.isolated ? 'FAILED' : 'VERIFIED' })
      }
      if (state.bodyTest && [target + '/preview', target + '/download'].includes(path)) {
        assert.equal(url.searchParams.get('expectedVersionId'), uuid(800))
        assert([...url.searchParams.keys()].every(key => ['expectedVersionId', 'page'].includes(key)))
        const mode = path.endsWith('/preview') ? state.bodyTest.preview : state.bodyTest.download
        if (mode === 'missing') return json({code:'FILE_CONTENT_MISSING', message:'工作台找不到这份文件的原件。请联系平台管理员恢复原件。', requestId:uuid(700)}, 503)
        if (mode === 'render') return json({code:'PREVIEW_UNAVAILABLE', message:'暂时无法生成预览，请稍后重试。', requestId:uuid(702)}, 503)
        if (mode === 'integrity') state.bodyTest.isolated=true
        if (mode === 'integrity') return route.fulfill({status:503, headers:{'X-Request-Id':uuid(701)}, json:{code:'FILE_INTEGRITY_FAILED', message:'文件原件未通过完整性校验。请联系平台管理员核对原件。'}})
        if (mode === 'network') return route.abort('connectionreset')
        if (mode === 'denied') {
          state.bodyTest.denied = true
          return json({code:'FORBIDDEN', message:'当前账号无权执行此操作'}, 403)
        }
        return route.fulfill({body:'合成正文', contentType:'text/plain;charset=utf-8'})
      }
      const file = [...files, memberFile].find(f => path === '/files/' + f.id)
      if (file) return json(file)
    }
    return json({code:'NOT_FOUND',message:'资源不可用'}, 404)
  })
  page.setDefaultTimeout(5000)
  await page.goto(origin + '/employee')
  await page.getByRole('link', {name: files[0].name, exact:true}).waitFor()
  return { state, page, routes }
}

/** 多文件选择遇到慢请求、断线及错配的 201。核对目录只 GET，暂停后不得发送下一件。 */
async function exerciseUploadQueue(browser) {
  const context = await browser.newContext({viewport:{width:390,height:844},locale:'zh-CN'})
  try {
    const { page, state } = await prepare(context)
    const button = name => page.getByRole('button',{name,exact:true})
    const names = ['交付清单.txt','待核对的交付材料.txt','错配回执.txt','待处理的较长文件名'.repeat(6) + '.txt']
    const first = deferred(), complete = deferred()
    state.queue = {names,first,complete}
    await button('上传文件').click()
    const input = page.getByLabel('选择文件',{exact:true})
    await page.locator('#designated-applicant option').filter({hasText:other.name}).waitFor({state:'attached'})
    await page.locator('#designated-applicant').selectOption(other.id)
    await input.setInputFiles([...names.map(name => ({ name, mimeType:'text/plain', buffer:Buffer.from('合成资料') })),
      {name:'空文件.txt',mimeType:'text/plain',buffer:Buffer.alloc(0)}])
    const queue = page.getByRole('region',{name:'上传清单'})
    assert.equal(await page.getByLabel('指定申请人',{exact:true}).count(),0)
    assert.equal(await page.locator('.suggestion-tools').count(),0)
    await queue.getByText('空文件，请移除后重新选择。').waitFor()
    await button('移除，空文件.txt').click()
    await queue.getByLabel('统一填入密级').selectOption('INTERNAL')
    const confirm = queue.getByRole('checkbox',{name:/我已核对待上传文件/})
    await confirm.check()
    await button('上传 4 份文件').click()
    await first.wait
    await button('当前文件完成后暂停').click()
    complete.release()
    await queue.getByText(/已暂停/).waitFor()
    assert.equal(state.uploadPosts,1)
    assert(!(await confirm.isChecked()))
    await confirm.check()
    await button('上传 3 份文件').click()
    await queue.getByText(/暂时无法确认是否已上传/).waitFor()
    assert.equal(state.uploadPosts,2)
    await button('核对原目录，' + names[1]).click()
    await queue.getByText(/原目录有同名文件/).waitFor()
    assert.equal(await queue.locator('li[data-state=unknown]').count(),1)
    assert.equal(await queue.locator('li[data-state=saved]').count(),1)
    assert.equal(state.uploadPosts,2)
    assert.equal(await queue.getByRole('button',{name:/重试/}).count(),0)
    await confirm.check()
    await button('上传 2 份文件').click()
    await queue.getByText(/待核对 2 份/).waitFor()
    await button('核对原目录，' + names[2]).click()
    await queue.getByText(/还没有找到同名文件/).waitFor()
    assert.equal(state.uploadPosts,3)
    await page.setViewportSize({width:320,height:640})
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth+1))
    await confirm.check()
    await button('上传 1 份文件').click()
    await queue.getByText(/已上传 2 份.*待核对 2 份/).waitFor()
    assert.equal(state.uploadPosts,4)
    await button('清空选择').click()
    await button('取消').click()
    assert.equal(await queue.locator('li').count(),4)
    await button('清空选择').click()
    await button('确认清空选择').click()
    await input.waitFor()
    assert.equal(await input.evaluate(el=>el.files.length),0)
    assert.equal(state.uploadPosts,4)
    console.log('通过多选预检、主动暂停、失联和错配回执、同名核对、长文件名以及只发送剩余项。')
  } finally { await context.close() }
}

/** 后台刷新不夺走键盘焦点。失去范围或故障时清除旧提醒，恢复后可抵达本人进度。 */
async function exerciseReminders(browser) {
  const context = await browser.newContext({ viewport:{width: 320, height: 640}, locale:'zh-CN' })
  try {
    const active = await context.newPage()
    await active.clock.install()
    const { page, state, routes } = await prepare(context)
    const bell = page.getByRole('button', { name:'协作提醒' })
    const dialog = page.getByRole('dialog', { name:'协作提醒' })
    const reminder = dialog.locator('.notice-link')
    const retry = dialog.getByRole('button', { name:'刷新提醒' })
    const tick = async () => {
      const reply = page.waitForResponse('**/dashboard?view=DETAIL')
      await page.clock.fastForward(61_000)
      await reply
    }
    assert(routes.some(row => row.path === '/dashboard' && row.query === '?view=SUMMARY'))
    assert(!routes.some(row => row.query === '?view=DETAIL'))
    state.reminder = '待修订的合成附件.txt'
    await bell.click()
    await reminder.focus()
    state.reminder = '重命名后的合成附件.txt'
    await tick()
    await reminder.filter({hasText:state.reminder}).waitFor()
    assert(await reminder.evaluate(el => document.activeElement === el))
    state.reminder = ''
    await tick()
    await reminder.waitFor({state:'detached'})
    assert(!(await dialog.innerText()).includes('合成附件'))
    state.reminder = '临时登记的合成附件.txt'
    await retry.click()
    await reminder.waitFor()
    state.reminderDown = true
    await tick()
    await dialog.getByRole('alert').waitFor()
    assert.equal(await reminder.count(),0)
    state.reminderDown = false
    await retry.click()
    await reminder.click()
    await page.waitForURL('**/employee?tab=requests&request=' + requests[20].id)
    await page.getByText(requests[20].decisionReason, {exact:false}).first().waitFor()
    assert.equal(await page.locator('#workspace-reminders .notice-link').count(),0)
    console.log('通过提醒摘要、聚焦后台刷新、权限收回、错误恢复和本人申请定位。')
  } finally { await context.close() }
}

/** 覆盖 430px 断点外的首个宽度。长姓名、大小与三个操作同时出现时，数字和单位不能挤成竖排。 */
async function exerciseLongOwner(browser) {
  const context = await browser.newContext({viewport:{width:431,height:844}, locale:'zh-CN'})
  try {
    const {page} = await prepare(context)
    const file = { ...files[0], owner:{...owner,name:'合成资料交接协调与归档同事'}, sizeBytes:10000000,
      permissions:['VIEW','DOWNLOAD','SHARE','EDIT','DELETE'] }
    await page.route(origin + '/api/v1/files?*', route => route.fulfill({json:paginate(new URL(route.request().url()), [file])}))
    await page.reload()
    const row = page.locator('.file-list li').filter({hasText:file.owner.name})
    await row.getByRole('link',{name:'分享此文件，' + file.name}).waitFor()
    assert.equal(await row.getByRole('button').count(), 2)
    const size = row.locator('.bytes')
    assert.equal(await size.innerText(), '10 MB')
    assert(await size.evaluate(el => {
      const rect = el.getBoundingClientRect()
      return rect.width >= 4.5 * parseFloat(getComputedStyle(document.documentElement).fontSize)
        && rect.height <= Math.ceil(parseFloat(getComputedStyle(el).lineHeight))
        && document.documentElement.scrollWidth <= innerWidth
    }))
    console.log('通过 431px 长所有者、文件大小及三项文件操作同列可读性检查。')
  } finally { await context.close() }
}

/** 同一张申请在翻页期间获批，回到第一页时不能用旧的单笔待审覆盖列表，也不能继续允许撤回。 */
async function exerciseApplicationProgress(browser) {
  const context = await browser.newContext({viewport:{width:390,height:844}, locale:'zh-CN'})
  try {
    const {page} = await prepare(context)
    const rows = requests.map(item => ({...item}))
    const first = rows[0]
    const button = name => page.getByRole('button', {name, exact:true})
    const progress = page.locator('.record-detail')
    const row = page.locator('.request-list li').first()
    const view = row.getByRole('button', {name:/查看进度/})
    let detailReads = 0
    await page.route(origin + '/api/v1/access-requests?*', route =>
      route.fulfill({json:paginate(new URL(route.request().url()),rows)}))
    await page.route(origin + '/api/v1/access-requests/' + first.id, route => {
      ++detailReads
      return route.fulfill({json:first})
    })
    await button('我的申请').click()
    await view.click()
    await button('撤回申请').waitFor()
    Object.assign(first,{status:'APPROVED',grantStatus:'ACTIVE',grantedPermissions:['VIEW'],decidedAt:'2026-12-02T01:00:00Z'})
    await button('下一页').click()
    await page.getByText('第 21–21 条，共 21 条').waitFor()
    await button('上一页').click()
    await row.getByText('已批准',{exact:true}).waitFor()
    await progress.getByText('已批准',{exact:true}).waitFor()
    assert.equal(await button('撤回申请').count(), 0)
    await row.getByRole('link',{name:/打开文件/}).waitFor()
    // 再点同一笔时 URL 没变，仍要重新查授权状态，并同时更新列表入口。
    first.grantStatus = 'REVOKED'
    const before = detailReads
    await view.click()
    await progress.getByText('已撤销',{exact:true}).waitFor()
    assert.equal(detailReads, before + 1)
    await row.getByRole('link',{name:/核对当前权限/}).waitFor()
    assert.equal(await row.getByRole('link',{name:/打开文件/}).count(), 0)
    console.log('通过翻页期间获批、同一笔再次核对撤权和单笔进度同步。')
  } finally { await context.close() }
}

/** 大写手输及混合大小写直达必须匹配服务端的小写 UUID。相同交接号的另一文件、其他申请人都不能混入。 */
async function exerciseFileEntryCase(browser) {
  const context = await browser.newContext({viewport:{width:320,height:844}, locale:'zh-CN'})
  try {
    const {page} = await prepare(context)
    const id = 'aabbccdd-aaaa-4aaa-8aaa-bbccddeeffff'
    const own = {...requests[0], fileId:id}
    const mismatches = [{...own, fileId:'ffffffff' + id.slice(8)}, {...own, applicant:other}]
    let pending = [], response = own, posts = 0
    const submit = page.getByRole('button',{name:'提交申请',exact:true})
    const progress = page.getByRole('region',{name:'申请进度',exact:true})
    await page.route(origin + '/api/v1/files/*', route => {
      assert.equal(new URL(route.request().url()).pathname.toLowerCase(), '/api/v1/files/' + id)
      return route.fulfill({status:403,json:{code:'ACCESS_REQUESTABLE',message:'当前无权查看，可提交申请。',
        details:{requestOptions:[['VIEW']],previewAvailable:true}}})
    })
    await page.route(origin + '/api/v1/access-requests?*', route => {
      const url = new URL(route.request().url())
      assert.equal(url.searchParams.get('fileId')?.toLowerCase(), id)
      assert.equal(url.searchParams.get('scope'), 'MINE')
      return route.fulfill({json:paginate(url,pending)})
    })
    await page.route(origin + '/api/v1/files/*/access-requests', route => {
      ++posts
      assert.equal(route.request().method(),'POST')
      assert.equal(new URL(route.request().url()).pathname.toLowerCase(), '/api/v1/files/' + id + '/access-requests')
      return route.fulfill({status:201,json:response})
    })
    await page.locator('summary').filter({hasText:'通过编号'}).click()
    const input = page.locator('#file-lookup')
    await input.fill(id.toUpperCase())
    await input.press('Enter')
    await page.getByLabel('申请理由').fill('核对合成资料')
    const refresh = page.waitForResponse('**/dashboard?view=SUMMARY')
    await submit.click()
    await refresh
    await progress.getByText(/待审批/).waitFor()
    pending = [own]
    const direct = origin + '/files/AA' + id.slice(2)
    await page.goto(direct)
    await progress.getByText(/待审批/).waitFor()
    assert.equal(await submit.count(),0)
    assert.equal(posts,1)
    // 即使非预期列表或 201 带回别的文件和账号，也不能展示进度或报告提交成功。
    for (const wrong of mismatches) {
      pending = [wrong]
      response = wrong
      await page.goto(direct)
      await page.getByLabel('申请理由').fill('核对合成资料')
      await submit.click()
      await page.getByRole('alert').filter({hasText:'未能确认申请结果'}).waitFor()
      assert.equal(await progress.count(),0)
    }
    assert.equal(posts,3)
    console.log('通过手输与直达编号大小写核对、本人提醒刷新、跨文件及跨账号回执拒绝。')
  } finally { await context.close() }
}

/** 仅剩下载时最多补查看。目录加载、策略加载先后失败都必须能独立恢复，同名人员按成员号核对。 */
async function exerciseGrantAndShare(page, state) {
  state.split = true
  await page.goto(origin+'/files/'+memberFile.id)
  const choices = page.getByRole('combobox',{ name:'申请权限' })
  await choices.waitFor()
  assert.deepEqual(await choices.getByRole('option').allTextContents(), ['仅查看'])
  await page.getByText(/原下载授权至/).waitFor()
  await page.getByText(/此格式需要下载后阅读/).waitFor()
  state.split = false
  // 两种授权同时截止只提示一次。即使在同一分钟内，较早截止的下载也要单独列出。
  const when = '2030-01-02T08:00:30Z'
  state.temporaryAccess = { viewUntil:when, downloadUntil:when }
  await page.reload()
  const windowOfAccess = page.locator('.access-window')
  await windowOfAccess.getByText(/查看及下载至 .*16:00:30/).waitFor()
  assert.equal(await windowOfAccess.getByText(/至 /).count(),1)
  state.temporaryAccess.downloadUntil = '2030-01-02T08:00:10Z'
  await page.getByRole('button', {name:'刷新权限'}).click()
  await windowOfAccess.getByText(/下载至 .*16:00:10/).waitFor()
  await windowOfAccess.getByText(/查看至 .*16:00:30/).waitFor()
  state.temporaryAccess = undefined
  state.sharing = true
  state.sent = []
  const submit = page.getByRole('button',{name:'创建分享', exact:true})
  const address = origin + '/files/' + files[0].id
  await page.goto(address)
  const openForm = page.getByRole('button', {name:'设置限时邀请'})
  await openForm.waitFor()
  assert.equal(await submit.count(),0)
  await page.getByText('合成成员 · M000032', {exact:true}).waitFor()
  // 仅在页面内模拟剪贴板，检查无查询串、无分享凭证的普通入口及浏览器拒绝时的完整选区。
  await page.evaluate(() => Object.defineProperty(navigator, 'clipboard', {
    configurable:true, value:{writeText:async value => { window.copiedEntry = value }}
  }))
  const copy = page.getByRole('button',{name:'复制申请入口'})
  await copy.click()
  await page.getByText('已复制申请入口。').waitFor()
  assert.equal(await page.evaluate(() => window.copiedEntry), address)
  await page.evaluate(() => { navigator.clipboard.writeText = async () => { throw new Error('模拟拒绝') } })
  await copy.click()
  await page.getByText('请手动复制已选中的内容。').waitFor()
  assert(await page.getByLabel('申请入口链接').evaluate(input => document.activeElement === input &&
    input.selectionStart === 0 && input.selectionEnd === input.value.length))
  await openForm.click()
  await page.getByRole('checkbox',{name:'合成成员 · M000037'}).check()
  await page.getByLabel('分享口令').fill('用于检查取消清空')
  await page.getByLabel('最多领取次数').fill('3')
  await page.getByRole('button',{name:'取消设置'}).click()
  await openForm.click()
  await page.getByRole('checkbox',{name:'合成成员 · M000037'}).waitFor()
  assert(!(await page.getByRole('checkbox',{name:'合成成员 · M000037'}).isChecked()))
  assert.equal(await page.getByLabel('分享口令').inputValue(),'')
  assert.equal(await page.getByLabel('最多领取次数').inputValue(),'')
  assert(await submit.isDisabled())
  state.noApplicant = true
  await page.reload()
  await page.getByText(/当前无法核实指定成员/).waitFor()
  assert.equal(await copy.count(),0)
  state.noApplicant = false
  for (const failure of ['directoryDown','policyDown']) {
    state[failure] = true
    await page.goto(origin + '/employee')
    await page.locator('.file-list').getByRole('link',{name:/^分享此文件/}).click()
    await page.locator('#share-create').getByRole('alert').waitFor()
    const otherMember = page.getByRole('checkbox',{name:'合成成员 · M000037'})
    if (failure === 'policyDown') await otherMember.check()
    assert(await submit.isDisabled())
    state[failure] = false
    await page.getByRole('button',{name:failure === 'directoryDown' ? '搜索成员' : '重试分享规则'}).click()
    if (failure === 'directoryDown') await otherMember.check()
    await page.locator('#share-create button.primary-button:enabled').waitFor()
    await page.getByText('已选 合成成员 · M000037').waitFor()
  }
  await submit.click()
  await page.getByText('指定收件人分享已创建。').waitFor()
  assert.deepEqual(state.sent, [[uuid(333)]])
  state.sharing = false
}

/** 文件目录可读时，按正文请求的实际错误提示；重试成功、访问旧引用或失权后清除旧提示及正文。 */
async function exerciseFileDetails(page, state, routes) {
  state.bodyTest = { preview:'missing', download:'integrity' }
  await page.goto(origin + '/files/' + files[0].id)
  const panel = page.getByRole('region', { name:'文件信息', exact:true })
  const open = panel.getByRole('button', {name:'查看正文'})
  const notice = panel.getByRole('alert')
  await open.click()
  await notice.getByText('预览未打开。工作台找不到这份文件的原件。请联系平台管理员恢复原件。',{exact:true}).waitFor()
  await notice.locator('summary').click()
  await notice.getByText(uuid(700),{exact:true}).waitFor()
  state.bodyTest.preview = 'ok'
  await open.click()
  await panel.getByText('合成正文',{exact:true}).waitFor()
  assert.equal(await notice.count(), 0)
  await panel.getByRole('button',{name:'下载文件'}).click()
  await notice.getByText('下载未开始。文件原件未通过完整性校验。请联系平台管理员核对原件。',{exact:true}).waitFor()
  await notice.locator('summary').click()
  await notice.getByText(uuid(701),{exact:true}).waitFor()
  assert.equal(await panel.locator('pre').count(), 0)
  // 确证隔离后清空旧正文、预览、下载和分享。模拟管理员已修复并通过复查，刷新后才可恢复访问。
  await panel.getByText('文件检查未通过',{exact:true}).waitFor()
  assert.equal(await open.count(),0)
  assert.equal(await panel.getByRole('button',{name:'下载文件'}).count(),0)
  assert.equal(await page.getByRole('button',{name:'创建分享'}).count(),0)
  state.bodyTest.isolated = false
  await page.reload()
  await open.waitFor()
  state.bodyTest.preview = 'render'
  await open.click()
  await notice.getByText('预览未打开。暂时无法生成预览，请稍后重试。',{exact:true}).waitFor()
  await notice.locator('summary').click()
  await notice.getByText(uuid(702),{exact:true}).waitFor()
  state.bodyTest.preview = 'ok'
  await open.click()
  await panel.getByText('合成正文',{exact:true}).waitFor()
  assert.equal(await notice.count(), 0)
  state.bodyTest.preview = 'network'
  await open.click()
  await notice.getByText('预览未打开。请检查与工作台的连接后再试。',{exact:true}).waitFor()
  assert.equal(await notice.locator('code').count(), 0)
  assert.equal(await panel.locator('pre').count(), 0)
  state.bodyTest.preview = 'denied'
  await open.click()
  await page.getByRole('alert').filter({hasText:'当前账号无权打开这个文件入口。请联系文件所有者核对访问权限。'}).waitFor()
  assert.equal(await panel.count(), 0)
  state.bodyTest.denied = false
  // 旧版引用即使指向仍能访问的文件也不得回退到普通文件详情。
  const previousCount = routes.length
  await page.goto(origin + '/files/' + files[0].id + '?version=' + uuid(799))
  await page.getByRole('alert').filter({ hasText:'此引用链接已失效' }).waitFor()
  assert(!routes.slice(previousCount).some(request => request.path.startsWith('/files/')))
  assert.equal(await panel.count(), 0)
  state.bodyTest = undefined
  await page.goto(origin + '/employee')
  await page.getByRole('link', {name: files[0].name, exact:true}).waitFor()
  console.log('通过文件详情的原件缺失、完整性校验、断线、恢复预览、过期引用、收回权限及错误请求号校验。')
}

/** 使用同一页面依次核对文件与本人申请、分页返回、上传回执、登录切换和验证码更新。 */
async function exercise(page, state, routes) {
  const button = name => page.getByRole('button', {name, exact:true})
  const text = name => page.getByText(name, {exact:true})
  const filesRegion = page.getByRole('region', { name: '可访问的文件',exact:true })
  const requestRegion = page.getByRole('region', { name:'我的申请',exact:true })
  const search = page.getByLabel('搜索文件')
  for (const [width,height] of [[1440,900],[1280,800],[900,800],[390,844]]) {
    await page.setViewportSize({width,height})
    const positions = await taskPositions(page)
    assert(positions.bottom <= height && positions.width === width)
    console.log(width + '×' + height, positions)
  }
  await page.setViewportSize({width:1280,height:800})
  // 粘贴的外站入口和重复的版本参数不可降级为有效的本站编号。
  const lookup = page.getByLabel('文件入口', {exact:true})
  await filesRegion.locator('summary').filter({hasText:'通过编号'}).click()
  for (const value of ['https://other.test/files/' + files[0].id,
    '/files/' + files[0].id + '?version=' + uuid(799) + '&version=' + uuid(801)]) {
    await lookup.fill(value)
    await lookup.press('Enter')
    await page.getByRole('alert').filter({hasText:'当前工作台的文件入口'}).waitFor()
  }
  await lookup.fill(origin + '/files/' + files[0].id + '?version=' + uuid(799))
  await button('管理授权').click()
  await page.getByRole('alert').filter({hasText:'当前工作台的文件入口'}).waitFor()
  await lookup.fill(origin + '/files/' + files[0].id)
  await lookup.press('Enter')
  await page.waitForURL(origin + '/files/' + files[0].id)
  await page.goBack()
  await page.waitForFunction(() => document.activeElement.id === 'file-lookup')
  await filesRegion.locator('summary').filter({hasText:'通过编号'}).click()
  // 统计有 21 项，但列表只返回 20。图表下钻和侧栏快捷入口复用服务端筛选。
  const nav = page.getByRole('navigation', { name: '可用工作台' })
  // 任意密级读取失败时，隐藏不完整的占比并允许单独重试，正常列表继续可用。
  const total = page.getByRole('img', { name: '可访问文件共 21 份' })
  await total.waitFor()
  assert(routes.some(r => r.path === '/workspace/summary' && r.query.includes('scope=FILES')))
  assert(!routes.some(r => r.path === '/files' && new URLSearchParams(r.query).get('size') === '1'))
  state.partialFailure = true
  await button('刷新可访问文件的密级分布').click()
  await button('重试统计').waitFor()
  assert.equal(await total.count(), 0)
  await filesRegion.getByText('第 1–20 条，共 21 条').waitFor()
  state.partialFailure = false
  // 大量文件中仅有一份公开时，窄屏也要能区分「少于千分之一」和零。
  state.largeTotals = true
  await page.setViewportSize({width:320, height:740})
  await button('重试统计').click()
  await button('筛选公开，1 份，占<0.1%').waitFor()
  await button('筛选内部，100000 份，占>99.9%').waitFor()
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 320)
  await page.setViewportSize({width:1280,height:800})
  state.largeTotals = false
  await button('刷新可访问文件的密级分布').click()
  await total.waitFor()
  await page.getByRole('button', { name: '筛选内部，21 份，占100%' }).click()
  assert.equal(await page.getByLabel('按密级筛选').inputValue(), 'INTERNAL')
  await page.getByLabel('文件排序').selectOption('SIZE_DESC')
  await filesRegion.getByText('第 1–20 条，共 21 条').waitFor()
  assert(routes.some(r => r.path === '/files' && r.query.includes('sort=SIZE_DESC') && r.query.includes('securityLevel=INTERNAL')))
  await nav.getByRole('link', { name: '授权给我的' }).click()
  await page.getByText(/暂无他人授权的文件/).waitFor()
  await nav.getByRole('link', { name: '我上传的' }).click()
  await filesRegion.getByText('第 1–20 条，共 21 条').waitFor()
  await nav.getByRole('link', { name: '我的申请' }).click()
  await page.getByRole('button', { name: /^筛选已驳回，1 份/ }).click()
  await requestRegion.getByText('第 1–1 条，共 1 条').waitFor()
  await nav.getByRole('link', { name: '文件工作台' }).click()
  await filesRegion.getByText('第 1–20 条，共 21 条').waitFor()
  // 长列表底部进入详情，再返回原行。验证实际滚动距离与键盘焦点。
  const bottom = page.getByRole('link', {name: files[19].name, exact:true})
  await bottom.scrollIntoViewIfNeeded()
  const beforeScroll = await page.evaluate(() => window.scrollY)
  assert(beforeScroll > 0)
  await bottom.click()
  await page.getByRole('heading',{name:files[19].name}).waitFor()
  await page.goBack()
  await page.waitForFunction(id => document.activeElement.id === 'open-' + id, files[19].id)
  assert(Math.abs((await page.evaluate(() => window.scrollY)) - beforeScroll) < 3)
  await search.fill('合成工作台')
  await search.press('Enter')
  await filesRegion.getByText('第 1–20 条，共 21 条').waitFor()
  await filesRegion.getByRole('button', {name:'下一页'}).click()
  const last = page.getByRole('link', {name: files[20].name, exact:true})
  await last.click()
  await page.getByRole('heading', {name:files[20].name}).waitFor()
  await page.goBack()
  await last.waitFor()
  await page.waitForFunction(id => document.activeElement.id === 'open-' + id, files[20].id)
  assert.equal(await search.inputValue(), '合成工作台')
  await button('上传文件').click()
  await button('关闭上传').click()
  assert.equal(await button('上传文件').evaluate(el => el === document.activeElement), true)
  await filesRegion.getByText('第 21–21 条，共 21 条').waitFor()
  state.requestFailure = true
  await page.reload()
  await search.waitFor()
  await button('我的申请').focus()
  await page.keyboard.press('Enter')
  await button('重试申请列表').waitFor()
  state.requestFailure = false
  await button('重试申请列表').click()
  await requestRegion.getByRole('button',{name:'下一页'}).click()
  const progress = button('查看进度，' + files[20].name + '，申请 ' + requests[20].id.slice(-8))
  await progress.click()
  await text('请补充合成项目编号').waitFor()
  await button('收起进度').click()
  await page.waitForFunction(() => document.activeElement.id.startsWith('progress-'))
  await progress.click()
  await text('请补充合成项目编号').waitFor()
  await text('决定时间').waitFor()
  assert(routes.some(r => r.path === '/directory/users' && new URLSearchParams(r.query).get('purpose') === 'REQUEST_APPLICANT'))
  state.features = ['MANAGE_FILES']
  const directoryRequests = routes.filter(r => r.path === '/directory/users').length
  await page.reload()
  await text('请补充合成项目编号').waitFor()
  assert.equal(await button('上传文件').count(), 0)
  assert.equal(await page.getByRole('link',{name:'前往文件查看能否重新申请'}).count(), 0)
  await page.getByRole('link',{name:'前往文件', exact:true}).waitFor()
  assert.equal(routes.filter(r => r.path === '/directory/users').length, directoryRequests)
  state.features = ['MANAGE_FILES', 'UPLOAD_FILES', 'REQUEST_ACCESS']
  await page.reload()
  await page.getByRole('link',{name:'前往文件查看能否重新申请'}).waitFor()
  requests[20].status = 'APPROVED'
  requests[20].decisionReason = null
  requests[20].grantStatus = 'EXPIRED'
  requests[20].expiresAt = '2026-12-05T00:00:00Z'
  await button('刷新进度').click()
  await text('已到期').waitFor()
  await text('授权截止').waitFor()
  await button('可访问的文件').click()
  await search.fill('旧的关键词')
  await search.press('Enter')
  await text('没有匹配的文件。').waitFor()
  assert(routes.some(r=>r.path === '/files' && new URLSearchParams(r.query).get('page') === '1' && new URLSearchParams(r.query).get('q') === '旧的关键词'))
  state.fileFailure = true
  await button('清除搜索').click()
  await button('重试文件列表').waitFor()
  assert(!(await text('没有匹配的文件。').isVisible()))
  state.fileFailure = false
  await button('重试文件列表').click()
  await filesRegion.getByText('第 1–20 条，共 21 条').waitFor()

  // 分别控制四组依赖；策略故障时不能提交，目录故障不妨碍阅读与不指定成员的上传。
  state.directoryDown = state.policyDown = true
  await page.reload()
  await page.getByRole('link', {name: files[0].name, exact:true}).waitFor()
  await button('我的申请').click()
  await requestRegion.getByText('第 1–20 条，共 21 条').waitFor()
  await button('上传文件').click()
  await button('重试成员目录').waitFor()
  await button('重试上传要求').waitFor()
  const pick = name => page.getByLabel('选择文件',{exact:true}).setInputFiles({name, mimeType:'text/plain',buffer:Buffer.from('合成内容')})
  const level = page.getByLabel(/^文件密级/)
  const confirmed = page.getByRole('checkbox',{name:'我已确认最终密级'})
  await pick('合成策略测试.txt')
  await level.selectOption('INTERNAL')
  await confirmed.check()
  assert(await button('上传').isDisabled())
  state.policyDown = false
  await button('重试上传要求').click()
  await page.getByText(/单个文件上限 10 MB · 账号配额 250 MB/).waitFor()
  assert(await button('上传').isEnabled())
  state.directoryDown = false
  await button('重试成员目录').click()
  await page.getByLabel('指定申请人',{exact:true}).selectOption(other.id)
  state.directoryDown = true
  await button('查找成员').click()
  await button('重试成员目录').waitFor()
  assert(await button('上传').isDisabled())
  await page.getByLabel('指定申请人',{exact:true}).selectOption('')
  assert(await button('上传').isEnabled())
  await page.getByText('合成样例与分级建议',{exact:true}).click()
  await page.getByLabel('演示场景').selectOption('CONFIDENTIAL_RECORD')
  await button('获取分级建议').click()
  await button('采用建议').click()
  assert.equal(await level.inputValue(),'CONFIDENTIAL')
  assert(!(await confirmed.isChecked()))
  await confirmed.check()
  await pick('新合成样例.txt')
  assert.equal(await level.inputValue(),'')
  assert(!(await confirmed.isChecked()))
  assert(!(await button('采用建议').count()))
  assert(await text('DOCX仅在获准后作为附件下载。').isVisible())

  for (const mode of ['fail','lost']) {
    state.uploadMode = mode
    const name = state.unknownName = '合成回执-' + mode + '.txt'
    const before = state.uploadPosts
    await pick(name)
    await level.selectOption('INTERNAL')
    await confirmed.check()
    await button('上传').click()
    await button('查看我的文件').waitFor()
    assert.equal(state.uploadPosts, before + 1)
    assert(await button('核对后重新上传').isDisabled())
    await button('查看我的文件').click()
    // 等待读回完成再断言，避免把前一查询误作已核对。
    if (mode === 'lost') await page.getByRole('link',{name, exact:true}).waitFor()
    else await text('没有匹配的文件。').waitFor()
    assert(routes.some(r => r.path === '/files' && r.query.includes('scope=MINE') && new URLSearchParams(r.query).get('q') === name))
    assert.equal(state.uploadPosts, before + 1)
    if (mode === 'fail') {
      await button('上传文件').click()
      assert.equal(await level.inputValue(),'INTERNAL')
      assert(await confirmed.isChecked())
      assert.equal(await page.getByLabel('选择文件',{exact:true}).evaluate(el=>el.files[0].name), name)
      state.uploadMode = 'ok'
      await button('核对后重新上传').click()
      await page.getByRole('heading',{name}).waitFor()
      await page.getByRole('link',{name:'文件工作台',exact:true}).click()
      await button('上传文件').click()
    }
    assert.equal(files.filter(f=>f.name === name).length, 1)
  }

  // 读取开始后退出。旧账号返回得再晚，也不能覆盖新会话或恢复前一次查询。
  const late = { term:'合成工作台', started:deferred(), done:deferred() }
  state.delayedSearch = late
  await search.fill(late.term)
  await search.press('Enter')
  await late.started.wait
  await text('正在读取文件…').waitFor()
  await button('退出登录').click()
  await page.getByLabel('账号或邮箱').waitFor()
  state.person = other
  await page.getByLabel('账号或邮箱').fill('js')
  await page.getByLabel('密码',{exact:true}).fill('synthetic-only')
  const captcha = page.getByLabel('图片验证码', { exact: true })
  await captcha.fill('A')
  const priorLogins = routes.filter(item => item.path === '/auth/login').length
  await button('登录').click()
  await text('请输入图中的 4 位字母和数字。').waitFor()
  assert.equal(routes.filter(item => item.path === '/auth/login').length, priorLogins)
  const priorImages = state.captchaCount
  await captcha.fill('C2B6')
  await button('登录').click()
  await text('验证码无效，请重新填写。').waitFor()
  await captcha.fill('a2b6')
  assert.equal(state.captchaCount, priorImages + 1)
  assert.equal(await page.getByLabel('密码',{exact:true}).inputValue(),'synthetic-only')
  await button('登录').click()
  await page.getByRole('link', {name: memberFile.name, exact:true}).waitFor()
  late.done.release()
  assert.equal(await search.inputValue(),'')
  assert.equal(await page.getByRole('link', {name: files[0].name, exact:true}).count(), 0)
  await button('我的申请').click()
  await text('暂无申请。').waitFor()
  await page.goto(origin + '/employee?tab=requests&request=' + requests[20].id)
  await text('资源不可用').waitFor()
  assert.equal(await text(requests[20].reason).count(), 0)
  // 旧写入收到 401，刷新响应滞后至另一个人登录之后。旧上传不得借用新身份重发。
  const refresh = { started:deferred(), done:deferred() }
  state.lateRefresh = refresh
  state.uploadMode = 'needsAuth'
  const beforeRefresh = state.uploadPosts
  await button('上传文件').click()
  await pick('合成换身份时的上传.txt')
  await level.selectOption('INTERNAL')
  await confirmed.check()
  await button('上传').click()
  await refresh.started.wait
  await button('退出登录').click()
  await page.getByLabel('账号或邮箱').waitFor()
  state.person = owner
  await page.getByLabel('账号或邮箱').fill('owner@example.test')
  await page.getByLabel('密码',{exact:true}).fill('synthetic-only')
  await captcha.fill('A2B6')
  await button('登录').click()
  await button('可访问的文件').click()
  await page.getByRole('link', {name: files[0].name, exact:true}).waitFor()
  const resumed = page.waitForEvent('requestfinished', { predicate:req=>new URL(req.url()).pathname === '/api/v1/auth/refresh' })
  refresh.done.release()
  await resumed
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
  assert.equal(state.uploadPosts, beforeRefresh+1)
  assert(await page.getByRole('link', {name: files[0].name, exact:true}).isVisible())
  state.lateRefresh = undefined
  state.refreshExpired = true
  await search.fill('过期')
  await search.press('Enter')
  await page.getByRole('heading',{name:'登录工作台'}).waitFor()
  await text('会话已失效，请重新登录。').waitFor()

  // 依次模拟换图失败和有效期很短的成功回执，两种情况都必须废弃旧答案。
  const refreshImage = button('换一张验证码')
  await captcha.fill('A2B6')
  state.failNextImage = true
  await refreshImage.focus()
  await refreshImage.press('Enter')
  await text('图片未能加载，请换一张重试。').waitFor()
  assert(await captcha.isDisabled())
  assert.equal(await captcha.inputValue(), '')
  state.nextLifetime = 1
  await refreshImage.click()
  await text('验证码已过期，请换一张。').waitFor()
  assert(await captcha.isDisabled())

  // 换图尚未完成时重载登录页。上一页迟到的挑战不得替换新页面取得的编号。
  const slow = { started: deferred(), done: deferred(), finished: deferred() }
  state.slowImage = slow
  await refreshImage.click()
  await slow.started.wait
  assert(await refreshImage.isDisabled())
  await page.reload()
  await captcha.fill('A2B6')
  slow.done.release()
  await slow.finished.wait
  await page.getByLabel('账号或邮箱').fill('owner@example.test')
  await page.getByLabel('密码',{exact:true}).fill('synthetic-only')
  await button('登录').click()
  await page.getByRole('link', {name: files[0].name, exact:true}).waitFor()
}

/** 测量任务按钮组底部、页面宽度与可视区大小，用于判断缩放后能否直接看到全部三个入口。 */
async function taskPositions(page) {
  // 搜正文独立于文件、申请和上传，紧邻标题。四个入口都应在首屏完整可见。
  const contentSearch = page.getByRole('button', {name:'搜文件内容', exact:true})
  await contentSearch.waitFor()
  assert(await contentSearch.evaluate(b => {
    const box = b.getBoundingClientRect()
    return box.left >= 0 && box.right <= innerWidth && box.top >= 0 && box.bottom <= innerHeight
  }), '搜正文的入口应留在首屏')
  return page.getByRole('navigation',{name:'文件工作台任务'}).evaluate(nav => {
    const buttons = [...nav.querySelectorAll('button')]
    if (buttons.length !== 3) throw new Error('缺少任务入口')
    return { bottom:Math.ceil(Math.max(...buttons.map(b=>b.getBoundingClientRect().bottom))),
      width:document.documentElement.scrollWidth, viewport:[innerWidth,innerHeight] }
  })
}

const browser = await firefox.launch()
try {
  await exerciseReminders(browser)
  await exerciseLongOwner(browser)
  await exerciseApplicationProgress(browser)
  await exerciseFileEntryCase(browser)
  await exerciseUploadQueue(browser)
  const context = await browser.newContext({viewport:{width:1440,height:900}, locale:'zh-CN', timezoneId:'Asia/Shanghai'})
  const { page, state, routes } = await prepare(context)
  await exerciseGrantAndShare(page, state)
  await exerciseFileDetails(page, state, routes)
  await exercise(page, state, routes)
  console.log('通过文件及本人申请第 21 项、返回位置与焦点、两条上传恢复路径、局部 503、验证码错误/换图/到期/迟到响应及 401 登录恢复。')
} finally { await browser.close() }

// Firefox 的站点 full zoom 持久保存在独立配置的 content-prefs。这里仅创建夹具专用域名的临时数据库。
const profile = await mkdtemp(resolve(tmpdir(), 'miyu-workspace-zoom-'))
try {
  execFileSync('python3', ['-c', `
import sqlite3,sys
db=sqlite3.connect(sys.argv[1])
db.executescript("""
PRAGMA user_version=6;
CREATE TABLE groups(id INTEGER PRIMARY KEY,name TEXT NOT NULL);
CREATE TABLE settings(id INTEGER PRIMARY KEY,name TEXT NOT NULL);
CREATE TABLE prefs(id INTEGER PRIMARY KEY,groupID INTEGER,settingID INTEGER NOT NULL,value BLOB,timestamp INTEGER NOT NULL DEFAULT 0);
INSERT INTO groups VALUES(1,'file-workspace.test');
INSERT INTO settings VALUES(1,'browser.content.full-zoom');
INSERT INTO prefs VALUES(1,1,1,2.0,0);
""")
db.close()`,resolve(profile,'content-prefs.sqlite')])
  const context = await firefox.launchPersistentContext(profile,{headless:true,viewport:{width:1440,height:900}})
  try {
    const {page} = await prepare(context)
    const positions = await taskPositions(page)
    assert.deepEqual(positions.viewport,[720,450])
    assert(positions.width === 720 && positions.bottom <= 450)
    console.log('Firefox 站点原生 200%',positions)
  } finally { await context.close() }
} finally { await rm(profile,{recursive:true,force:true}) }
