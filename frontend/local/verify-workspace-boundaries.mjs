/** 向真实页面提供受控的合成 API 响应，验证分页边界、并发审批及权限变化期间的迟到结果。 */
import { workspaceTotals } from './workspace-fixtures.mjs'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, extname, basename } from 'node:path'
import { fileURLToPath } from 'node:url'
import { readFile } from 'node:fs/promises'

const stamp = '2026-12-05T16:00:00.000Z'
const actor = { id: 'reviewer', name: '合成审核员' }
const info = id => ({ id, name: id + '.txt', permissions: ['VIEW', 'DOWNLOAD'], previewAvailable: true,
  owner: { id: 'owner', name: '合成所有者' }, sizeBytes: 12, securityLevel: 'INTERNAL', requestApplicantId: null })

/** 在指定来源下创建隔离页面，按预设顺序模拟审批冲突、审计翻页、重复申请和授权变化，场景结束后关闭页面。 */
export async function verifyWorkspaceBoundaries(context, origin) {
  const page = await context.newPage()
  // 默认每页二十条。末页只放一张申请，模拟被他人处理后整页消失。
  const queue = Array.from({ length: 21 }, (_, i) => ({
    id: 'r' + i, fileId: 'f' + i, fileName: '合成记录-' + i + '.txt', applicant: i ? { id: 'member', name: '合成员工' } : actor,
    permissions: ['VIEW'], status: 'PENDING', reason: '核对合成数据', createdAt: stamp,
  }))
  // 两个同名文件的申请可以有完全相同的展示字段，仍应能在决定前核对两组编号。
  queue[2].fileName = queue[1].fileName
  const reviewHistory = new Map()
  const audit = Array.from({ length: 51 }, (_, i) => ({
    id: 'audit-' + i, action: 'FILE_VIEW', actorName: actor.name, targetId: 'linked-file', targetName: '合成审计样本',
    occurredAt: i === 50 ? stamp : '2026-12-06T15:59:59.999Z', outcome: 'DENIED',
    reasonCode: 'ACL_REVOKED', knowledgeSources: [], requestId: 'read-' + i,
  }))
  // 在上海自然日两端各放入一条相邻日期的记录，检查查询是否包含首日零点并排除次日零点。
  audit.unshift({ ...audit[0], id: 'next-midnight', occurredAt: '2026-12-06T16:00:00.000Z' })
  audit.push({ ...audit[0], id: 'earlier', occurredAt: '2026-12-05T15:59:59.999Z' },
    { ...audit[0], id: 'success', outcome: 'SUCCESS' })
  const reviewQueries = []
  const decisionIds = []
  const auditQueries = []
  const summary = {
    timeZone: 'Asia/Shanghai', from: '2026-11-30', through: '2026-12-06',
    todayOperations: 51, activeActors: 1, blockedOperations: 51,
    days: ['2026-11-30', '2026-12-01', '2026-12-02', '2026-12-03', '2026-12-04', '2026-12-05', '2026-12-06']
      .map(date => ({ date, success: 0, denied: date === '2026-12-06' ? 51 : date === '2026-12-05' ? 1 : 0, failure: 0 })),
  }
  let summaryUnavailable = false
  let onlyOverview = false
  let canRequestAccess = true
  let oldCapabilities = false
  let failAudit = true
  let downloads = 0
  let lateDownload
  const delayed = new Promise(resolve => { lateDownload = resolve })
  let application
  let pendingVisible = false
  let decidedOnRefresh = false
  let failed = ''
  const json = (route, data, status = 200) => route.fulfill({ status, json: data })
  /** 按查询参数构造分页回执。待审队列缩小时保留请求的页码，交给页面决定是否回到上一页。 */
  function paginate(rows, p) {
    const at = Number(p.get('page') ?? 1), size = Number(p.get('size') ?? 20)
    return { items: rows.slice((at - 1) * size, at * size), total: rows.length, size, page: at }
  }
  try {
    // 整页 API 全部在内存中处理。未列举的请求使本用例失败，避免意外触及其他账号或服务。
    await page.route('**/api/v1/**', async route => {
      const url = new URL(route.request().url())
      const path = url.pathname.slice('/api/v1'.length), params = url.searchParams
      if (path === '/auth/refresh') return json(route, { accessToken: 'fixture', mustChangePassword: false })
      if (path === '/dashboard') return json(route, { asOf: new Date().toISOString(), pendingReviews: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
      if (path === '/me') return json(route, { ...actor, email: 'fixture@miyu.example', roleCodes: ['AUDITOR'], roleNames: ['审计分析员'],
        permissions: ['APPROVE_ACCESS','VIEW_AUDIT','MANAGE_FILES','UPLOAD_FILES', ...(canRequestAccess ? ['REQUEST_ACCESS'] : [])],
        menus: onlyOverview ? ['AUDIT_OVERVIEW'] : ['FILES','APPROVALS','AUDIT_OVERVIEW','AUDIT_EVENTS','AUDIT_DENIED'] })
      if (path === '/audit-summary') return summaryUnavailable
        ? json(route, { message: '暂时不可用' }, 503) : json(route, summary)
      if (path === '/knowledge-bases' || path === '/directory/users') return json(route, [])
      if (path === '/file-capabilities') return json(route, oldCapabilities ? {} : { approvalDefaultDays: 7 })
      if (path === '/workspace/summary' && params.get('scope') === 'REVIEW') {
        return json(route, workspaceTotals('REVIEW', [...queue, ...reviewHistory.values()]))
      }
      if (path === '/access-requests' && params.get('scope') === 'REVIEW') {
        const state = params.get('status')
        reviewQueries.push(params)
        const term = params.get('q')
        const rows = [...queue, ...reviewHistory.values()].filter(row => (!state || row.status === state) &&
          (!term || row.fileName.includes(term)) && (!params.get('action') || row.permissions.includes(params.get('action'))))
        return json(route, paginate(rows, params))
      }
      if (path === '/access-requests' && params.get('scope') === 'MINE')
        return json(route, paginate(pendingVisible ? [application] : [], params))
      if (path.endsWith('/decisions')) {
        const id = path.split('/')[2]
        const index = queue.findIndex(row => row.id === id)
        assert.ok(index >= 0)
        const [row] = queue.splice(index, 1)
        decisionIds.push(id)
        const result = { ...row, status: id === 'r20' ? 'REJECTED' : 'APPROVED', decidedAt: stamp, decisionReason: id === 'r20' ? '合成批复' : null }
        reviewHistory.set(id, result)
        return id === 'r20' ? json(route, { code: 'REQUEST_DECIDED', message: '此申请已处理' }, 409) : json(route, result)
      }
      if (path === '/access-requests/duplicate' && decidedOnRefresh)
        return json(route, { ...application, status: 'REJECTED', decisionReason: '合成刷新批复' })
      if (path.startsWith('/access-requests/')) return json(route, reviewHistory.get(path.split('/')[2]) ?? application)
      if (path === '/audit-events') {
        auditQueries.push(new URLSearchParams(params))
        const q = params.get('q')
        if (q === '受控失败' && failAudit) { failAudit = false; return json(route, { message: '暂时不可用' }, 503) }
        const matches = audit.filter(row => (!q || row.targetName.includes(q) || row.targetId === q) &&
          (!params.get('outcome') || row.outcome === params.get('outcome')) &&
          (!params.get('from') || row.occurredAt >= params.get('from')) && (!params.get('to') || row.occurredAt < params.get('to')))
        if (q === '无关联') matches.push({ ...audit[0], action: 'LOGIN', targetId: null, targetName: null })
        return json(route, paginate(matches, params))
      }
      if (path === '/files/dup')
        return json(route, { code: 'ACCESS_REQUESTABLE', message: '当前没有查看权限，可提交申请', details: { requestablePermissions: ['VIEW','DOWNLOAD'] } }, 403)
      if (path === '/files/dup/access-requests') {
        application = { ...queue[0], id: 'duplicate', fileId: 'dup', applicant: actor }
        pendingVisible = true
        return json(route, { code: 'REQUEST_PENDING', details: { accessRequestId: 'duplicate' } }, 409)
      }
      if (path === '/files/equivalent' || path === '/files/next') return json(route, info(path.split('/').pop()))
      if (path.endsWith('/preview')) return route.fulfill({ contentType: 'text/plain', body: '合成旧预览' })
      if (path.endsWith('/download')) {
        if (++downloads === 2) await delayed
        return json(route, { code: 'ACL_REVOKED', message: '授权已撤销' }, 403)
      }
      failed = path
      return json(route, {}, 404)
    })
    const btn = name => page.getByRole('button', { name, exact: true })

    await page.goto(origin + '/admin')
    const own = page.getByRole('listitem').filter({hasText:'本人申请由其他管理员处理'})
    assert.equal(await own.getByRole('button').count(), 0)
    await page.getByText('第 1–20 条，共 21 条').waitFor()
    await btn('筛选与排序').click()
    await page.getByLabel('查找申请').fill('合成记录-1.txt')
    await page.getByLabel('申请动作').selectOption('VIEW')
    await page.getByLabel('等待时间').selectOption('24')
    await page.getByLabel('提交顺序').selectOption('OLDEST')
    await btn('应用筛选').click()
    await page.getByText('匹配 2 份').waitFor()
    const matching = reviewQueries.at(-1)
    assert.deepEqual(['q','action','sort','waitingHours','page'].map(k => matching.get(k)), ['合成记录-1.txt','VIEW','OLDEST','24','1'])
    assert(!page.url().includes('1.txt'))
    await btn('清除筛选').click()
    await page.getByText('第 1–20 条，共 21 条').waitFor()
    assert.equal(reviewQueries.at(-1).get('waitingHours'),null)
    const similar = page.getByRole('listitem').filter({hasText:'合成记录-1.txt'})
    assert.equal(await similar.count(), 2)
    for (const [index, id] of [[0, 1], [1, 2]]) {
      const row = similar.nth(index)
      const name = await row.getByRole('button',{name:/^批准 7 天，/}).getAttribute('aria-label')
      assert(name.includes('合成记录-1.txt') && name.endsWith('申请 r' + id))
      await row.locator('summary').click()
      await row.getByText('申请编号 r' + id, { exact: true }).waitFor()
      await row.getByText('文件编号 f' + id, { exact: true }).waitFor()
    }
    await btn('下一页').click()
    await page.getByText('合成记录-20.txt', {exact:true}).waitFor()
    const reject = page.getByRole('button',{name:/^驳回，合成记录-20/})
    await reject.click()
    await btn('取消').click()
    await page.waitForFunction(() => document.activeElement.id === 'reject-r20')
    await page.getByRole('button',{name:/^批准 7 天，合成记录-20/}).click()
    await page.getByRole('status').filter({hasText:'这笔申请此前已处理。'}).filter({hasText:'已驳回'}).waitFor()
    await page.getByText('第 1–20 条，共 20 条').waitFor()
    await page.waitForFunction(() => document.activeElement.id === 'request-heading-r0')
    assert.deepEqual(decisionIds, ['r20'])
    oldCapabilities = true
    await page.reload()
    await page.getByText('按服务端默认期限授权').first().waitFor()
    await similar.first().getByRole('button',{name:/^批准，/}).click()
    await page.getByRole('status').filter({hasText:'已批准'}).waitFor()
    await page.waitForFunction(() => document.activeElement.id === 'request-heading-r2')
    assert.deepEqual(decisionIds, ['r20', 'r1'])
    // 总量使用分页 total，已批准和已驳回都按服务端结果展示，历史中不能再次审批。
    await page.getByRole('link', { name: '查看待审申请，19 份' }).waitFor()
    await page.getByRole('link', { name: '查看已驳回，1 份' }).click()
    await page.getByText('驳回理由 · 合成批复').waitFor()
    const rail = page.getByRole('navigation', { name: '可用工作台' })
    await rail.getByRole('link', { name: '已批准', exact: true }).click()
    await page.getByText('合成记录-1.txt', { exact: true }).waitFor()
    assert.equal(await page.getByRole('button',{name:/^批准.*，/}).count(), 0)
    await btn('筛选与排序').click()
    assert.equal(await page.getByLabel('等待时间').count(), 0)
    await page.getByLabel('本笔授权到期').selectOption('3')
    await btn('应用筛选').click()
    await page.getByText('匹配 1 份').waitFor()
    assert.equal(reviewQueries.at(-1).get('expiresWithinDays'),'3')
    await rail.getByRole('link', { name: '待审申请' }).click()
    await page.getByText('第 1–19 条，共 19 条').waitFor()
    assert.equal(await rail.locator('[aria-current=page]').innerText(), '待审申请')
    await page.goto(origin + '/auditor')
    const q = page.getByLabel('检索审计记录')
    await q.fill('合成审计')
    await page.getByRole('combobox', { name: /^处理结果/ }).selectOption('DENIED')
    await page.getByLabel('开始日期（上海）').fill('2026-12-06')
    await page.getByLabel('结束日期（上海）').fill('2026-12-06')
    await btn('检索').click()
    await page.getByText('第 1–50 条，共 51 条').waitFor()
    await btn('下一页').click()
    await page.getByText('第 51–51 条，共 51 条').waitFor()
    const last = auditQueries.at(-1)
    assert.deepEqual([last.get('page'),last.get('from'),last.get('to')], ['2',stamp,'2026-12-06T16:00:00.000Z'])
    await page.locator('summary').click()
    await btn('查看此文件的事件').click()
    await page.getByText('第 1–50 条，共 54 条').waitFor()
    await btn('返回原查询').click()
    await page.getByText('第 51–51 条，共 51 条').waitFor()
    assert.equal(await q.inputValue(),'合成审计')
    assert.ok(await page.locator('details').evaluate(el => el.open))
    await q.fill('受控失败')
    await btn('检索').click()
    await page.getByRole('alert').filter({hasText:'审计记录读取失败'}).waitFor()
    assert.equal(await page.getByText('未找到审计记录。').count(),0)
    await btn('重试').click()
    await page.getByText('未找到审计记录。').waitFor()
    await q.fill('无关联')
    await btn('检索').click()
    await page.locator('summary').click()
    assert.equal(await page.getByRole('button',{name:/查看此.+的事件/}).count(),0)

    // 七天统计由独立的聚合接口驱动。明细按当前有效菜单和上海自然日查询，不使用日志第一页求和。
    await page.goto(origin + '/audit/overview')
    const activity = page.getByRole('region', {name: '每日事件量'})
    await activity.getByText('52', {exact:true}).waitFor()
    await page.getByRole('region',{name:'今日动态'}).getByRole('link',{name:'查看今日 51 起拒绝事件'}).waitFor()
    await activity.getByRole('link', {name:/^2026-12-06，/}).click()
    await page.getByText('第 1–50 条，共 51 条').waitFor()
    assert.equal(await page.getByLabel('开始日期（上海）').inputValue(),'2026-12-06')
    assert.equal(await page.getByLabel('结束日期（上海）').inputValue(),'2026-12-06')
    await page.goBack()
    await page.getByRole('region',{name:'处理结果分布'}).getByRole('link',{name:/已拒绝/}).click()
    await page.getByRole('heading',{name:'拒绝事件'}).waitFor()
    await page.getByText('第 1–50 条，共 52 条').waitFor()
    assert.equal(auditQueries.at(-1).get('outcome'),'DENIED')
    assert.equal(await page.getByRole('combobox',{name:/处理结果/}).count(),0)
    await page.goBack()
    summaryUnavailable = true
    await btn('刷新统计').click()
    await page.getByRole('alert').filter({hasText:'无法读取审计概览'}).waitFor()
    assert.equal(await activity.count(),0)
    summaryUnavailable = false
    onlyOverview = true
    await page.reload()
    await activity.getByText('52', {exact:true}).waitFor()
    assert.equal(await activity.getByRole('link').count(),0)
    assert.equal(await page.getByRole('region',{name:'今日动态'}).getByRole('link').count(),0)
    assert.equal(await page.getByRole('region',{name:'处理结果分布'}).getByRole('link').count(),0)
    for (const day of summary.days) day.denied = 0
    Object.assign(summary, {todayOperations:0, activeActors:0, blockedOperations:0})
    await btn('刷新统计').click()
    await activity.getByText('这七天内没有审计事件。').waitFor()
    onlyOverview = false

    // 服务端发现同类申请仍待审时，页面应链接到原申请，避免再建一张申请单。
    await page.goto(origin + '/files/dup')
    await page.getByLabel('申请理由').fill('合成并发申请')
    await btn('提交申请').click()
    const progress = page.getByRole('region',{name:'申请进度'})
    await progress.getByRole('status').filter({hasText:'待审批'}).waitFor()
    assert.ok((await progress.getByRole('link').getAttribute('href')).includes('request=duplicate'))
    await page.reload()
    await progress.getByRole('status').filter({hasText:'待审批'}).waitFor()

    decidedOnRefresh = true
    await btn('刷新进度').click()
    await progress.getByRole('status').filter({hasText:'已驳回'}).waitFor()
    await btn('提交申请').waitFor()
    // 关闭新建申请后仍能读取既有待审记录；较早服务端返回的申请提示也不能恢复表单。
    canRequestAccess = false
    decidedOnRefresh = false
    await page.reload()
    await progress.getByRole('status').filter({hasText:'待审批'}).waitFor()
    assert.equal(await btn('提交申请').count(), 0)
    decidedOnRefresh = true
    await btn('刷新进度').click()
    await progress.getByRole('status').filter({hasText:'已驳回'}).waitFor()
    assert.equal(await btn('提交申请').count(), 0)
    canRequestAccess = true
    // 撤销一条授权后仍可能有等效权限。旧正文先清空，可用动作依据最新详情重新计算。
    await page.goto(origin + '/files/equivalent')
    await btn('查看正文').click()
    await page.getByText('合成旧预览').waitFor()
    await btn('下载文件').click()
    await page.getByRole('alert').filter({hasText:'授权已撤销'}).waitFor()
    await btn('刷新权限').waitFor()
    assert.equal(await page.getByText('合成旧预览').count(),0)
    assert.equal(await btn('下载文件').isEnabled(),true)
    const requested = page.waitForRequest('**/files/equivalent/download')
    await btn('下载文件').click()
    await requested
    // 同一 Vue 工作台换文件，保留正在途中返回的旧请求。
    await page.evaluate(() => { history.pushState({}, '', '/files/next'); dispatchEvent(new PopStateEvent('popstate')) })
    await page.getByRole('heading',{name:'next.txt'}).waitFor()
    const replied = page.waitForResponse('**/files/equivalent/download')
    lateDownload()
    await replied
    assert.equal(await page.getByRole('alert').count(),0)
    assert.equal(failed,'')
    console.log('受控 Firefox 回归通过：21 笔审批、并发回执、旧能力、自审、51 条上海日期筛选、联查返回、失败重试、重复申请、等效权限和切换文件。')
  } finally { lateDownload(); await page.close() }
}

/** 也可直接在构建产物上运行。由 verify-browser 导入时沿用该脚本的独立浏览器配置。 */
if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
  const origin = 'https://workspace.test'
  const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
  const browser = await firefox.launch()
  try {
    const context = await browser.newContext({ locale:'zh-CN', timezoneId:'Asia/Shanghai', reducedMotion:'reduce' })
    context.setDefaultTimeout(6500)
    await context.route('**/*', async route => {
      const url = new URL(route.request().url())
      if (url.origin !== origin || url.pathname.startsWith('/api/')) return route.abort()
      const file = url.pathname.startsWith('/assets/') ? 'assets/' + basename(url.pathname) : 'index.html'
      await route.fulfill({ body:await readFile(resolve(dist,file)), contentType:{
        '.css':'text/css', '.js':'application/javascript', '.svg':'image/svg+xml', '.html':'text/html', '.webp':'image/webp',
      }[extname(file)] })
    })
    await verifyWorkspaceBoundaries(context, origin)
  } finally { await browser.close() }
}
