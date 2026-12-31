/** 向真实页面提供受控的合成 API 响应，验证分页边界、并发审批及权限变化期间的迟到结果。 */
import { workspaceTotals } from './workspace-fixtures.mjs'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, extname, basename } from 'node:path'
import { fileURLToPath } from 'node:url'
import { readFile } from 'node:fs/promises'

const stamp = '2026-12-05T16:00:00.000Z'
const actor = { id: 'reviewer', name: '合成审核员' }
const alternate = { id: 'other-reviewer', name: '合成复核员' }
const info = id => ({ id, name: id + '.txt', permissions: ['VIEW', 'DOWNLOAD'], previewAvailable: true,
  owner: { id: 'owner', name: '合成所有者' }, sizeBytes: 12, securityLevel: 'INTERNAL', requestApplicantId: null })

/** 与真实申请详情保持相同字段。权限只来自这笔审批创建的授权，不能用原申请的权限列表代填。 */
function decisionResult(row, decidedBy, rejection = null) {
  return { ...row, proposedPermissions: [], coveredPermissions: [], decidedBy, decidedAt: stamp, decisionReason: rejection,
    status: rejection ? 'REJECTED' : 'APPROVED', grantedPermissions: rejection ? [] : row.proposedPermissions,
    aclId: rejection ? null : 'acl-' + row.id, expiresAt: rejection ? null : '2026-12-12T16:00:00.000Z',
    grantStatus: rejection ? null : 'ACTIVE' }
}

/** 在指定来源下创建隔离页面，按预设顺序模拟审批冲突、审计翻页、重复申请和授权变化，场景结束后关闭页面。 */
export async function verifyWorkspaceBoundaries(context, origin) {
  const page = await context.newPage()
  // 默认每页二十条。末页只放一张申请，模拟被他人处理后整页消失。
  const queue = Array.from({ length: 21 }, (_, i) => ({
    id: 'r' + i, fileId: 'f' + i, fileName: '合成记录-' + i + '.txt', applicant: i ? { id: 'member', name: '合成员工' } : actor,
    permissions: ['VIEW'], coveredPermissions: [], proposedPermissions: ['VIEW'], grantedPermissions: [], status: 'PENDING', reason: '核对合成数据', createdAt: stamp,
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
  let staleConfirmation = true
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
  let noTrace = false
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
      if (path === '/workspace/request-notices') return json(route, { items: [], page: 1, size: 5, total: 0 })
      if (path === '/dashboard') return json(route, { asOf: new Date().toISOString(), availableRequests: 0, pendingReviews: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
      if (path === '/me') return json(route, { ...actor, email: 'fixture@hutb.example', roleCodes: ['AUDITOR'], roleNames: ['校务审计员'],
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
        const sent = route.request().postDataJSON()
        assert.equal(sent.decision, 'APPROVE')
        assert.deepEqual(sent.expectedGrantPermissions, queue[index].proposedPermissions)
        if (id === 'r1' && staleConfirmation) {
          // 确认前已有查看授权到期，服务端回读将补齐两个动作，必须重新点击。
          staleConfirmation = false
          queue[index].coveredPermissions = []
          queue[index].proposedPermissions = ['VIEW', 'DOWNLOAD']
          return json(route, { code: 'GRANT_SCOPE_CHANGED', message: '拟新增的权限已变化，请重新核对。' }, 409)
        }
        const [row] = queue.splice(index, 1)
        decisionIds.push(id)
        const result = id === 'r20' ? decisionResult(row, alternate, '合成批复') : decisionResult(row, actor)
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
        if (q === 'linked-file' && noTrace && !params.has('outcome')) return json(route, paginate([], params))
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
    await page.getByLabel('申请权限').selectOption('VIEW')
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
    Object.assign(queue.find(row => row.id === 'r1'), {
      permissions: ['VIEW', 'DOWNLOAD'], coveredPermissions: ['VIEW'], proposedPermissions: ['DOWNLOAD'],
    })
    oldCapabilities = true
    await page.reload()
    await page.getByText('按服务端默认期限授权').first().waitFor()
    await similar.first().getByText('已有查看', {exact:true}).waitFor()
    await similar.first().getByText(/查看期限不变/).waitFor()
    await similar.first().getByText('本次将开通下载', {exact:true}).waitFor()
    await similar.first().getByRole('button',{name:/^批准，/}).click()
    await similar.first().getByText('本次将开通查看、下载', {exact:true}).waitFor()
    assert.deepEqual(decisionIds, ['r20'])
    await similar.first().getByRole('button',{name:/^批准，/}).click()
    await page.getByRole('status').filter({hasText:'实际新增查看、下载'}).waitFor()
    await page.getByRole('status').filter({hasText:'已批准'}).waitFor()
    await page.waitForFunction(() => document.activeElement.id === 'request-heading-r2')
    assert.deepEqual(decisionIds, ['r20', 'r1'])
    // 总量使用分页 total，已批准和已驳回都按服务端结果展示，历史中不能再次审批。
    // 小屏先显示待办总数，展开后仍要逐个核实每个状态的统计与链接。
    const breakdown = page.getByRole('button', { name:/^申请分布/ })
    if (await breakdown.isVisible()) {
      await breakdown.filter({hasText:'19 份待审'}).waitFor()
      if (await breakdown.getAttribute('aria-expanded') === 'false') await breakdown.click()
    }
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
    await verifyDecisionRecovery(page, queue, reviewHistory, rail)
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
    // 拒绝页的联查可以临时展示全部结果。再次检索会回到拒绝范围，按钮必须事先说明。
    const trace = page.locator('.audit-table summary').first()
    await trace.click()
    await btn('查看完整授权过程').click()
    await page.getByText('第 1–50 条，共 54 条').waitFor()
    assert(!auditQueries.at(-1).has('outcome'))
    await page.getByText('完整授权过程 · 全部处理结果').waitFor()
    await page.getByText(/重新检索会退出完整授权过程/).waitFor()
    await btn('仅查拒绝事件').click()
    await page.getByRole('heading',{name:'拒绝事件'}).waitFor()
    await page.getByText('第 1–50 条，共 53 条').waitFor()
    assert.equal(auditQueries.at(-1).get('outcome'), 'DENIED')
    assert.equal(await q.inputValue(), 'linked-file')
    noTrace = true
    await trace.click()
    await btn('查看完整授权过程').click()
    await page.getByText('未找到此文件的关联事件。').waitFor()
    assert(!auditQueries.at(-1).has('outcome'))
    await btn('返回原查询').click()
    await page.getByText('第 1–50 条，共 53 条').waitFor()
    assert.equal(auditQueries.at(-1).get('outcome'), 'DENIED')
    noTrace = false
    await q.fill('不存在的合成事件')
    await btn('检索').click()
    await page.getByText('未找到符合条件的拒绝事件。').waitFor()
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
    await verifyRoleRecovery(page, origin)
    assert.equal(failed,'')
    console.log('受控 Firefox 回归通过。覆盖 21 笔审批、并发回执、断线核对与队尾反馈、旧能力、自审、51 条上海日期筛选、联查范围与返回、失败重试、重复申请、等效权限、切换文件、角色保存核对及窄屏矩阵。')
  } finally { lateDownload(); await page.close() }
}

/**
 * 模拟审批结果在不同阶段丢失。写入和回读分别计数，既验证结果可见，也验证找回结果不重发决定。
 * 只拦截这些合成申请的详情和决定。分页、统计与账号仍使用上面的完整工作台夹具。
 */
async function verifyDecisionRecovery(page, queue, history, rail) {
  const viewport = page.viewportSize()
  const endpoints = /\/api\/v1\/access-requests\/r\d+(?:\/decisions)?$/
  const writes = [], reads = []
  let release, finished
  const delayed = new Promise(resolve => { release = resolve })
  const delivered = new Promise(resolve => { finished = resolve })
  const byId = id => queue.find(item => item.id === id)
  const row = id => page.locator('.review-list li').filter({ has: page.locator('#review-' + id) })
  const approve = id => row(id).getByRole('button', { name: /^批准，/ })
  const recheck = id => row(id).getByRole('button', { name: /^核对审批结果，/ })
  const receipt = page.locator('#decision-receipt')
  const pending = id => row(id).getByRole('alert').filter({ hasText: '核对时仍待审批' })
  Object.assign(byId('r19'), { permissions: ['DOWNLOAD'], proposedPermissions: ['DOWNLOAD'] })
  await page.route(endpoints, async route => {
    const request = route.request()
    const id = new URL(request.url()).pathname.split('/')[4]
    if (request.method() === 'GET') {
      reads.push(id)
      if (id === 'r17' && reads.filter(key => key === id).length === 1) return route.fulfill({ status: 503, json: {} })
      // 同名文件的旧回执不能跨申请复用。连续两次返回错误对象，必须留在只读核对。
      if (id === 'r2' && reads.filter(key => key === id).length === 1) return route.fulfill({ json: history.get('r1') })
      return route.fulfill({ json: history.get(id) ?? byId(id) })
    }
    assert.equal(request.method(), 'POST')
    writes.push(id)
    const sent = request.postDataJSON()
    if (id === 'r19') assert.deepEqual(sent, { decision: 'REJECT', reason: '查看权限已失效' })
    else assert.deepEqual(sent, { decision: 'APPROVE', expectedGrantPermissions: ['VIEW'] })
    if (id === 'r2') return route.fulfill({ json: history.get('r1') })
    if (id === 'r17') return route.fulfill({ status: 408, json: {} })
    if (id === 'r16') return route.abort('timedout')
    if (id === 'r15') {
      // 请求已发出，主管离开后才返回。此处保留待审数据，验证切回队列时只有核对入口。
      await delayed
      try { await route.fulfill({ json: decisionResult(byId(id), actor) }) }
      finally { finished() }
      return
    }
    assert(['r19', 'r18', 'r14'].includes(id))
    const [item] = queue.splice(queue.indexOf(byId(id)), 1)
    const result = id === 'r18' ? decisionResult(item, alternate, '合成复核结果') : decisionResult(item, actor, sent.reason)
    history.set(id, result)
    if (id === 'r19') return route.abort('connectionreset')
    if (id === 'r18') return route.fulfill({ status: 502, json: {} })
    return route.fulfill({ json: { ...result, grantedPermissions: [] } })
  })
  try {
    await page.setViewportSize({ width: 320, height: 844 })
    await page.getByRole('button', { name: '刷新队列' }).click()
    // 仅补下载的申请失去查看前提。不能批准或另选期限，仍可驳回。
    await row('r19').getByText(/请在查看权限生效后刷新队列/).waitFor()
    assert(await approve('r19').isDisabled())
    assert(await row('r19').getByRole('button', { name: /^其他期限，/ }).isDisabled())
    await row('r19').getByRole('button', { name: /^驳回，/ }).click()
    await row('r19').getByLabel('驳回理由').fill('查看权限已失效')
    await row('r19').getByRole('button', { name: '确认驳回' }).click()
    await receipt.filter({ hasText: '已核对申请记录。已驳回' }).filter({ hasText: '查看权限已失效' }).waitFor()
    await page.waitForFunction(() => document.activeElement.id === 'request-heading-r18')
    const nearby = page.locator('#nearby-result')
    // 不调用会滚动页面的点击或聚焦，直接核对队尾处理之后结果和相邻标题均在视口范围内。
    assert(await nearby.evaluate(node => {
      const box = node.getBoundingClientRect(), heading = document.activeElement.getBoundingClientRect()
      return box.top >= 0 && box.bottom <= innerHeight && heading.top >= 0 && heading.bottom <= innerHeight &&
        document.documentElement.scrollWidth <= innerWidth
    }))
    await nearby.getByText(/上一笔记录已驳回/).waitFor()
    await page.keyboard.press('Shift+Tab')
    assert(await nearby.getByRole('button', { name: '查看回执' }).evaluate(node => node === document.activeElement))
    await page.keyboard.press('Enter')
    await page.waitForFunction(() => document.activeElement.id === 'decision-receipt')
    assert.deepEqual(writes, ['r19'])
    assert.deepEqual(reads, ['r19'])

    // 代理错误后核对出他人的驳回，绝不沿用自己的批准动作。损坏的批准回执也从原申请取实际新增。
    await approve('r18').click()
    await receipt.filter({ hasText: '已核对申请记录。已驳回' }).filter({ hasText: '审批人 合成复核员' }).waitFor()
    assert(!(await receipt.innerText()).includes('实际新增'))
    await approve('r14').click()
    await receipt.filter({ hasText: '已核对申请记录。已批准' }).filter({ hasText: '实际新增查看' }).waitFor()

    // 未提交且核对暂时不可用。普通队列刷新不能把仍待核对的一笔变成可以直接重复审批。
    await approve('r17').click()
    await recheck('r17').waitFor()
    assert.equal(await row('r17').getByRole('button').count(), 1)
    assert.equal(await row('r17').getByText(/本次将开通/).count(), 0)
    assert.equal(await receipt.count(), 0)
    assert(await approve('r16').isEnabled())
    await page.getByRole('button', { name: '刷新队列' }).click()
    await recheck('r17').click()
    await pending('r17').waitFor()
    assert(await approve('r17').isEnabled())
    await row('r17').getByText('本次将开通查看', { exact: true }).waitFor()
    await approve('r16').click()
    await pending('r16').waitFor()
    await approve('r2').click()
    await recheck('r2').waitFor()
    assert.equal(await receipt.count(), 0)
    await recheck('r2').click()
    await pending('r2').waitFor()
    assert.deepEqual(writes, ['r19', 'r18', 'r14', 'r17', 'r16', 'r2'])

    // 延迟写入回执不能把焦点或结论带到已切换的历史页，返回也必须先核对同一笔。
    await page.setViewportSize(viewport)
    const sent = page.waitForRequest('**/access-requests/r15/decisions')
    await approve('r15').click()
    await sent
    await rail.getByRole('link', { name: '已批准', exact: true }).click()
    await page.getByRole('heading', { name: '已批准', exact: true }).waitFor()
    release()
    await delivered
    assert.equal(await receipt.count(), 0)
    await rail.getByRole('link', { name: '待审申请' }).click()
    await recheck('r15').click()
    await pending('r15').waitFor()
    assert.deepEqual(writes, ['r19', 'r18', 'r14', 'r17', 'r16', 'r2', 'r15'])
    assert.deepEqual(reads, ['r19', 'r18', 'r14', 'r17', 'r17', 'r16', 'r2', 'r2', 'r15'])
  } finally {
    release()
    await page.unroute(endpoints)
    await page.setViewportSize(viewport)
  }
}

/**
 * 只给最后一页合成管理员身份。保存中断没有版本冲突的证据，核对失败也不能放开再次保存。
 * 五个角色同时用于核对窄屏下固定首列、键盘遍历与可点击范围。
 */
async function verifyRoleRecovery(page, origin) {
  const roles = ['教务资料员', '商科任课教师', '学院审批员', '校务审计员', '校园平台管理员'].map((name, i) => ({
    code: ['EMPLOYEE', 'COLLABORATOR', 'ADMIN', 'AUDITOR', 'SUPER_ADMIN'][i], name, version: 1, editable: i !== 4,
    permissions: i === 4 ? ['MANAGE_FILES', 'MANAGE_ROLES'] : ['MANAGE_FILES'],
    menus: i === 4 ? ['FILES', 'ROLE_SETTINGS'] : ['FILES'],
  }))
  const catalog = { roles, permissions: [{ code: 'MANAGE_FILES', name: '文件与分享' }, { code: 'MANAGE_ROLES', name: '管理角色配置' }],
    menus: [{ code: 'FILES', name: '文件工作台', permission: 'MANAGE_FILES' },
      { code: 'ROLE_SETTINGS', name: '角色与权限', permission: 'MANAGE_ROLES' }] }
  const status = [0, 408, 409]
  let saves = 0, reloadUnavailable = false
  // 独立覆盖旧后端缺字段、异常数量、同数替换和审批状态变化。每次确认都要使用刚看过的核对值。
  const cloud = [
    { endingAiRequests: 1 },
    { endingAiApprovals: 2 },
    { endingAiRequests: -1, endingAiApprovals: 2 },
    { endingAiRequests: 1, endingAiApprovals: 0.5 },
    { endingAiRequests: 1, endingAiApprovals: 2, impactKey: 'b'.repeat(64) },
    { endingAiRequests: 1, endingAiApprovals: 2, impactKey: 'c'.repeat(64) },
    { endingAiRequests: 0, endingAiApprovals: 3, impactKey: 'd'.repeat(64) },
  ]
  const cloudSaves = []
  let cloudReads = 0
  await page.route('**/api/v1/me', route => route.fulfill({ json: { id: 'manager', name: roles[4].name,
    email: 'manager@example.test', roleCodes: ['SUPER_ADMIN'], roleNames: [roles[4].name],
    permissions: ['MANAGE_ROLES'], menus: ['ROLE_SETTINGS'] } }))
  await page.route('**/api/v1/role-policies**', route => {
    const request = route.request()
    if (request.method() === 'GET') return reloadUnavailable ? route.fulfill({ status: 503, json: {} }) : route.fulfill({ json: catalog })
    if (request.method() === 'POST') {
      assert(request.url().endsWith('/role-policies/EMPLOYEE/preview'))
      const removeFiles = !request.postDataJSON().permissions.includes('MANAGE_FILES')
      return route.fulfill({ json: { accounts: 1, changedAccounts: removeFiles ? 1 : 0, menuChanges: 1, gained: {},
        lost: removeFiles ? { MANAGE_FILES: 1 } : {}, endingShares: 0, endingShareReviews: 0, impactKey: 'a'.repeat(64),
        ...(removeFiles ? cloud[cloudReads++] : { endingAiRequests: 0, endingAiApprovals: 0 }) } })
    }
    assert.equal(request.method(), 'PUT')
    assert(request.url().endsWith('/role-policies/EMPLOYEE'))
    const draft = request.postDataJSON()
    if (!draft.permissions.includes('MANAGE_FILES')) {
      cloudSaves.push(draft.impactKey)
      return cloudSaves.length < 3
        ? route.fulfill({ status: 409, json: { code: 'ROLE_IMPACT_CHANGED' } })
        : route.fulfill({ json: { ...roles[0], permissions: [], menus: [], version: 2 } })
    }
    const failure = status[saves++]
    return failure === 0 ? route.abort('connectionreset') :
      route.fulfill({ status: failure, json: failure === 409 ? { code: 'ROLE_POLICY_CHANGED' } : {} })
  })
  await page.setViewportSize({ width: 320, height: 844 })
  await page.goto(origin + '/settings/roles')
  const btn = name => page.getByRole('button', { name, exact: true })
  for (const [index, failure] of status.entries()) {
    await page.getByRole('checkbox', { name: '文件工作台', exact: true }).uncheck()
    await btn('预览影响').click()
    await page.getByText('没有待审批的分享申请会被关闭。', { exact: true }).waitFor()
    await btn('确认保存').click()
    const version = failure === 409
    await page.locator('.role-list').getByText(version ? '版本冲突' : '保存结果待核对').waitFor()
    await page.getByRole('alert').filter({ hasText: version ? '配置版本已变化' : '未确认保存结果' }).waitFor()
    assert(await btn('预览影响').isDisabled())
    await page.getByRole('link', { name: '对比各角色权限' }).click()
    await page.getByRole('status').filter({ hasText: version ? '配置版本已变化' : '保存结果待核对' }).waitFor()
    assert.equal(await page.getByText(/已被其他管理员更新/).count(), 0)
    if (!index) {
      const panel = page.getByRole('region', { name: '角色对比表格' })
      for (const dimension of ['业务权限', '可见菜单']) {
        await btn(dimension).click()
        await panel.focus()
        // 不主动滚到目标链接。按键后检查整个链接可见，且中点没有被首列或面板裁掉。
        for (let step = 0; step < roles.length * 2 - 1; step++) {
          await page.keyboard.press(step < roles.length ? 'Tab' : 'Shift+Tab')
          const i = step < roles.length ? step : roles.length * 2 - 2 - step
          assert(await panel.getByRole('link').nth(i).evaluate(link => {
            const box = link.getBoundingClientRect(), container = link.closest('[role=region]').getBoundingClientRect()
            const left = link.closest('tr').querySelector('th').getBoundingClientRect().right
            return document.activeElement === link && box.height >= 44 && box.left >= left && box.right <= container.right &&
              document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2) === link
          }), dimension + '的第 ' + (i + 1) + ' 列应能完整聚焦')
        }
      }
    }
    await page.getByRole('link', { name: '返回角色配置' }).click()
    if (!index) {
      reloadUnavailable = true
      await btn('载入最新配置').click()
      await page.getByRole('alert').filter({ hasText: '未能载入最新配置' }).waitFor()
      assert(await btn('预览影响').isDisabled())
      await page.locator('.role-list').getByText('保存结果待核对').waitFor()
      reloadUnavailable = false
    }
    await btn('载入最新配置').click()
    await page.getByText('已载入最新配置。').waitFor()
    assert.equal(saves, index + 1)
    assert(await page.getByRole('checkbox', { name: '文件工作台', exact: true }).isChecked())
  }

  const files = page.getByRole('checkbox', { name: /^文件与分享/ })
  await files.uncheck()
  await page.getByText(/系统会终止其分享和云端处理许可/).waitFor()
  for (let index = 0; index < 4; index++) {
    await btn('预览影响').click()
    await page.getByRole('alert').filter({ hasText: '未能核对范围，请重新预览' }).waitFor()
    assert.equal(cloudReads, index + 1)
    assert.equal(await btn('确认保存').count(), 0)
    assert.equal(cloudSaves.length, 0)
  }
  for (const [index, preview] of cloud.slice(4).entries()) {
    await btn('预览影响').click()
    const summary = page.getByRole('region', { name: /变更影响/ })
    await summary.getByText('云端处理 · 将关闭 ' + preview.endingAiRequests + ' 份待审申请，停止 '
      + preview.endingAiApprovals + ' 份已生效的许可。', { exact: true }).waitFor()
    await summary.getByText(/如需云端处理，请重新申请/).waitFor()
    assert(await summary.evaluate(node => node.scrollWidth <= node.clientWidth + 1), '手机宽度下的影响摘要应能完整换行')
    assert.equal(cloudSaves.length, index)
    await btn('确认保存').click()
    if (index < 2) {
      await page.getByRole('alert').filter({ hasText: /云端处理情况已变化.*重新预览/ }).waitFor()
      assert.equal(await btn('确认保存').count(), 0)
      assert.equal(await files.isChecked(), false)
    } else await page.getByText('教务资料员的配置已保存。').waitFor()
    assert.deepEqual(cloudSaves, cloud.slice(4,5+index).map(item => item.impactKey))
  }
  assert.equal(saves, status.length)
  assert.equal(cloudReads, cloud.length)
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
