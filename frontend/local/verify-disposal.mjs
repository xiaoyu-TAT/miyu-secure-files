/**
 * 在 Firefox 中只载入本机构建和合成应答。核对用户看到的范围、确认动作、请求与故障提示。
 * 真实权限、索引、事务和原件清理分别由 Destruction*Tests 和 MinioStorageDrill 验证。
 */
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const origin = 'https://archive-disposal.test'
const id = n => '40000000-0000-4000-8000-' + String(n).padStart(12, '0')
const owner = { id: id(1), name: '合成档案员', roleCodes: ['EMPLOYEE'], roleNames: ['员工'],
  permissions: ['MANAGE_FILES'], menus: ['FILES'] }
const approver = { id: id(2), name: '合成负责人', roleCodes: ['ADMIN'], roleNames: ['负责人'],
  permissions: ['APPROVE_ACCESS'], menus: ['APPROVALS'] }
const archivedAt = '2026-12-11T03:20:00Z', requestedAt = '2026-12-12T03:20:00Z', decidedAt = '2026-12-13T03:20:00Z'
const archive = { fileId: id(3), name: '模拟采购对账单' + 'A'.repeat(72) + '.txt', securityLevel: 'CONFIDENTIAL',
  versionId: id(4), versionNumber: 3, versionCount: 3, totalBytes: 780, archivedAt,
  retentionUntil: '2026-12-11T03:19:50Z', destructionStatus: null }
const expected = { expectedCurrentVersionId: archive.versionId, expectedVersionCount: 3, expectedTotalBytes: 780 }
const draft = { ...archive, id: id(5), applicantId: owner.id, applicantName: owner.name, reason: '合成凭证保留期已过',
  status: 'PENDING', requestedAt, attempt: 0, clearedCount: 0, decidedAt: null, rejectionReason: null, completedAt: null }
const queued = { ...draft, status: 'QUEUED', decidedAt, attempt: 1 }
const approved = { ...expected, decision: 'APPROVE' }
const hidden = '不应出现的其他员工申请'
const button = (area, name) => area.getByRole('button', { name, exact: true })
const browser = await firefox.launch()
let release
try {
  const errors = [], downloads = [], writes = [], checkCalls = [], lookups = []
  const measured = 'a'.repeat(64)
  let task
  const page = await browser.newPage({ locale: 'zh-CN', timezoneId: 'America/New_York',
    viewport: { width: 320, height: 800 }, reducedMotion: 'reduce' })
  page.setDefaultTimeout(7_000)
  page.on('pageerror', () => errors.push('页面出错'))
  page.on('download', file => downloads.push(file.suggestedFilename()))
  let actor = owner, item, mode = '', calls = 0, expired = false, filtered = null
  let operation = id(12), lookupReply, otherAccount = false, currentArchive = archive
  // 仅申请人收到操作号，仅审批人收到自己的决定者编号。其余位置即便是合法 UUID 也不能接受。
  const mineRow = row => ({ ...row, operationId: operation, decidedBy: null })
  const managerRow = row => ({ ...row, operationId: null, decidedBy: row.status === 'PENDING' ? null : approver.id })
  await page.route('**/*', async route => {
    const request = route.request()
    const { origin: host, pathname, searchParams } = new URL(request.url())
    const reject = () => { errors.push(pathname); return route.abort() }
    const send = (json, status = 200) => route.fulfill({ json, status })
    const fail = (code, status) => send({ code, message: hidden }, status)
    if (host !== origin) return reject()
    if (request.isNavigationRequest() && ['/employee','/admin'].includes(pathname)) {
      return route.fulfill({ path: resolve(dist,'index.html') })
    }
    if (/^\/assets\/[\w.-]+$/.test(pathname)) return route.fulfill({ path: resolve(dist,'.' + pathname) })
    if (!pathname.startsWith('/api/v1/')) return reject()
    const path = pathname.slice('/api/v1'.length)
    if (path === '/auth/captcha') return send({ challengeId: id(20), expiresIn: 45, image: '' })
    if (expired) return fail('UNAUTHENTICATED',401)
    if (path === '/auth/refresh') return send({ accessToken: 'fixture', mustChangePassword: false })
    if (path === '/me') return send(otherAccount ? { ...actor, id: id(97) } : actor)
    if (path === '/file-capabilities') return send({ approvalDefaultDays: 7 })
    if (path === '/dashboard') return send({ asOf: decidedAt, availableRequests: 0, pendingReviews: 0, pendingFileReviews: 0,
      pendingAiReviews: 0, pendingDestructions: actor === approver && item?.status === 'PENDING' ? 1 : 0,
      reviewUpdates: 0, receivedShares: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
    // 发起和查询分开记录，检查页面不会在打开归档时或查看进度时再次发起写请求。
    if (path === '/files/' + archive.fileId + '/integrity-checks') {
      if (actor !== owner || request.method() !== 'POST' || searchParams.toString() !== 'versionId=' + archive.versionId
        || request.postData() || ['QUEUED','FAILED','COMPLETED'].includes(item?.status)) return reject()
      checkCalls.push('POST')
      if (mode === 'check-conflict') { item = { ...queued }; return fail('DESTRUCTION_APPROVED',409) }
      task = { fileId: archive.fileId, versionId: archive.versionId, requestedBy: owner.id, id: id(100 + checkCalls.length),
        expectedSha256: measured, actualSha256: null, attempts: 0, reasonCode: null, alertId: null,
        status: 'PENDING', createdAt: requestedAt, finishedAt: null }
      return send(mode === 'check-mismatch' ? { ...task, versionId: id(90) } : task,202)
    }
    if (request.method() === 'GET') {
      if (task && path === '/integrity-checks/' + task.id && actor === owner) {
        checkCalls.push('GET')
        if (mode === 'check-wrong-id') return send({ ...task, id: id(99) })
        if (mode === 'check-failed') return send({ ...task, status: 'FAILED', attempts: 1, finishedAt: decidedAt,
          reasonCode: 'FILE_INTEGRITY_FAILED', alertId: id(42) })
        return send({ ...task, status: 'VERIFIED', attempts: 1, finishedAt: decidedAt,
          actualSha256: mode === 'check-empty' ? null : measured })
      }
      if (path === '/workspace/archives' && actor === owner) {
        const destructionStatus = !otherAccount && ['PENDING','FAILED','QUEUED'].includes(item?.status) ? item.status : null
        const items = item?.status === 'COMPLETED' ? [] : [{ ...currentArchive, destructionStatus }]
        return send({ page: 1, size: 5, total: items.length, items })
      }
      if (path === '/workspace/archives/' + archive.fileId + '/download' && actor === owner) {
        if (searchParams.get('versionId') !== archive.versionId) return reject()
        if (mode === 'wrong-response') return send({ code: 'wrong-type' })
        if (mode === 'damaged') return fail('FILE_INTEGRITY_FAILED',503)
        return route.fulfill({ body: 'synthetic', contentType: 'application/octet-stream',
          headers: { 'Content-Disposition': 'attachment; filename="synthetic.txt"' } })
      }
      if (path === '/destruction-reviews') {
        const scope = searchParams.get('scope')
        if (scope === 'SUBMITTED' || scope === 'DECIDED') {
          if (otherAccount || scope !== (actor === owner ? 'SUBMITTED' : 'DECIDED')) return reject()
          lookups.push([...searchParams])
          if (lookupReply === 'offline') return route.abort()
          if (lookupReply === 'malformed') return send({ page: 1, size: 1, items: [], total: 1 })
          const items = lookupReply ? [lookupReply] : []
          return send({ page: 1, size: 1, total: items.length, items })
        }
        calls++
        filtered = searchParams.get('fileId')
        if (filtered !== null && (actor !== owner || filtered !== archive.fileId)) return reject()
        if (searchParams.get('scope') !== (actor === owner ? 'MINE' : 'PENDING')) return reject()
        const visible = !otherAccount && item && (actor === owner || item.status === 'PENDING')
        const record = mode === 'mismatch' ? { ...item, applicantId: actor === owner ? approver.id : actor.id, name: hidden }
          : visible && (actor === owner ? mineRow(item) : managerRow(item))
        return send({ page: 1, size: 5, total: visible ? 1 : 0, items: visible ? [record] : [] })
      }
      return reject()
    }
    if (request.method() !== 'POST') return reject()
    const body = request.postDataJSON()
    writes.push(body)
    if (path === '/files/' + archive.fileId + '/destruction-reviews' && actor === owner) {
      operation = body.operationId
      if (mode === 'refresh') return fail('UNAUTHENTICATED',401)
      if (mode === 'wrong-operation') return send({ ...mineRow(draft), operationId: id(81) })
      item = { ...draft }
      if (mode === 'leave') await new Promise(resolve => { release = resolve })
      return mode === 'lost' ? route.abort() : send(mineRow(item))
    }
    if (path === '/destruction-reviews/' + draft.id + '/decisions' && actor === approver) {
      if (mode === 'changed') return fail('DESTRUCTION_CHANGED',409)
      if (mode === 'wrong-receipt') return send({ ...managerRow(queued), id: id(99) })
      item = body.decision === 'APPROVE' ? { ...queued } : { ...draft, status: 'REJECTED', decidedAt, rejectionReason: body.reason }
      if (mode === 'timeout') await new Promise(resolve => { release = resolve })
      if (mode === 'wrong-actor') return send({ ...managerRow(item), decidedBy: id(45) })
      return send(managerRow(item))
    }
    if (path === '/destruction-reviews/' + draft.id + '/retries' && actor === owner) {
      item = { ...item, status: 'QUEUED', attempt: item.attempt + 1 }
      return mode === 'lost' ? route.abort() : send(mineRow(item),202)
    }
    return reject()
  })

  /** 同时核对页面、面板与按钮内部的内容宽度，窄屏按钮不能遮住文案或只显示一半。 */
  async function layout(area) {
    for (const width of [320,390,768,1280]) {
      await page.setViewportSize({ width, height: 800 })
      const fits = await area.evaluate(panel => [document.documentElement, panel, ...panel.querySelectorAll('button,textarea')]
        .filter(node => node.clientWidth).every(node => node.scrollWidth <= node.clientWidth + 1))
      assert.equal(fits,true,'布局超出可见范围，宽度 ' + width)
    }
    await page.setViewportSize({ width: 320, height: 800 })
  }

  const mine = page.locator('.archives'), pending = page.locator('.destruction')
  const open = async profile => {
    actor = profile
    await page.goto(origin + (actor === owner ? '/employee?tab=archive' : '/admin?tab=destruction'))
  }
  const stored = () => page.evaluate(() => JSON.stringify(sessionStorage))
  async function retained(...ids) {
    const memory = await stored()
    for (const value of ids) assert.ok(memory.includes(value))
    for (const value of [archive.name, draft.reason, owner.name, '合成对账待复核', 'fixture', measured]) {
      assert.ok(!memory.includes(value))
    }
  }

  /** 每次点击必须发且只发同一账号名下的一次精确查询，不能自动重放原来的写操作。 */
  async function lookup(panel, reply, hint) {
    const before = [writes.length, lookups.length]
    const card = panel.getByRole('region', { name: '待核对的销毁记录' })
    lookupReply = reply
    const call = page.waitForRequest(req => req.url().includes('/destruction-reviews?scope=' +
      (panel === mine ? 'SUBMITTED' : 'DECIDED')))
    await button(card, '核对本次结果').click()
    await call
    await panel.getByText(hint).waitFor()
    await button(card, '正在核对…').waitFor({ state: 'hidden' })
    assert.deepEqual([writes.length, lookups.length], [before[0], before[1] + 1])
    const target = panel === mine ? [['scope','SUBMITTED'],['operationId',operation]]
      : [['scope','DECIDED'],['reviewId',draft.id]]
    assert.deepEqual(lookups.at(-1), [...target, ['page','1'], ['size','1']])
    assert.ok(!(await panel.innerText()).includes(hidden))
  }
  await open(owner)
  await button(mine,'取回原件').waitFor()
  assert.equal(calls,0)
  await layout(mine)
  assert.match(await mine.innerText(),/11:20/)
  for (mode of ['wrong-response','damaged']) {
    await button(mine,'取回原件').click()
    await mine.getByText(mode === 'damaged' ? /文件与保存时不一致/ : /暂时无法取回/).waitFor()
    assert.equal(downloads.length,0)
  }
  assert.deepEqual(checkCalls,[])
  const start = button(mine,'复检原件'), result = button(mine,'查看复检结果')
  // 错误版本、错误任务、缺失实测值均不得显示复检成功。拿到正确编号后再点击只读查询。
  mode = 'check-mismatch'
  await start.click()
  await mine.getByText(/暂时无法确认复检是否已提交/).waitFor()
  mode = ''
  await start.click()
  await result.waitFor()
  // 复检任务只属于原账号、文件、版本和归档时刻。仅差一微秒也不能误接另一轮复检。
  await retained(task.id, archive.fileId, archive.versionId, archivedAt, owner.id)
  otherAccount = true
  await open(owner)
  await start.waitFor()
  assert.equal(await result.count(),0)
  otherAccount = false
  for (const change of [{ fileId: id(71) }, { versionId: id(72) }, { archivedAt: '2026-12-11T03:20:00.000001Z' }]) {
    currentArchive = { ...archive, ...change }
    await open(owner)
    await start.waitFor()
    assert.equal(await result.count(),0)
  }
  currentArchive = archive
  await open(owner)
  await result.waitFor()
  assert.deepEqual(checkCalls,['POST','POST'])
  await layout(mine)
  for (mode of ['check-wrong-id','check-empty']) {
    const received = page.waitForResponse(response => response.url().endsWith('/integrity-checks/' + task.id))
    await result.click()
    await received
    await mine.getByText(/暂时无法核对复检结果/).waitFor()
    assert.equal(await mine.getByText(/与保存时一致/).count(),0)
  }
  mode = 'check-failed'
  await result.click()
  await mine.getByText(/修复原件后再复检/).waitFor()
  assert.ok(!(await stored()).includes(task.id))
  mode = ''
  await start.click()
  await result.click()
  await mine.getByText(/与保存时一致，仍处于归档状态/).waitFor()
  assert.ok(!(await mine.innerText()).includes(measured))
  await layout(mine)
  assert.deepEqual(checkCalls,['POST','POST','GET','GET','GET','POST','GET'])
  assert.equal(downloads.length,0)
  const download = page.waitForEvent('download')
  await button(mine,'取回原件').click()
  assert.equal((await download).suggestedFilename(),archive.name)
  await button(mine,'申请销毁').click()
  await layout(mine)
  const apply = button(mine,'提交销毁申请')
  assert.equal(await apply.isDisabled(),true)
  await mine.getByRole('textbox').fill(draft.reason)
  mode = 'lost'
  await apply.click()
  await mine.getByText(/暂时无法确认结果/).waitFor()
  await mine.getByText('等待审批',{ exact: true }).waitFor()
  assert.equal(filtered,archive.fileId)
  assert.equal(writes.length,1)
  assert.match(writes[0].operationId,/^[0-9a-f-]{36}$/)
  assert.deepEqual(writes[0],{ operationId: writes[0].operationId, ...expected, reason: draft.reason })
  await retained(operation, owner.id, archive.fileId, archive.versionId)
  // 即使文件的历史列表能看到一份同名申请，也要按原操作号查证。禁止根据列表直接说已提交。
  await layout(mine)
  await open(owner)
  await button(mine,'核对本次结果').waitFor()
  await button(mine,'我的销毁申请').click()
  await mine.getByText('等待审批',{ exact: true }).waitFor()
  for (const wrong of [{ operationId: id(40) }, { decidedBy: approver.id }, { applicantId: id(42) },
    { fileId: id(43) }, { versionId: id(44) }]) {
    await lookup(mine, { ...mineRow(item), ...wrong, name: hidden }, /暂时无法核对/)
    await retained(operation)
  }
  await lookup(mine, mineRow(item), /已核对.*等待审批/)
  assert.ok(!(await stored()).includes(operation))
  assert.equal(await button(mine,'核对本次结果').count(),0)
  mode = 'mismatch'
  await button(mine,'刷新归档记录').click()
  await mine.getByText(/未能读取归档记录/).waitFor()
  assert.equal(await mine.getByText(hidden).count(),0)

  mode = ''
  await button(mine,'归档文件').click()
  await button(mine,'查看申请').waitFor()
  await start.waitFor()
  await open(approver)
  await pending.getByText(draft.reason).waitFor()
  // 从提醒重新进入同一页时，重新查询待办总数，不能继续用刚才的旧队列。
  const originalCalls = calls
  await button(page,'协作提醒').click()
  const dialog = page.getByRole('dialog', { name: '协作提醒' })
  const reread = page.waitForResponse(response => response.url().includes('/destruction-reviews?scope=PENDING'))
  await dialog.getByRole('button', { name: /销毁待审/ }).click()
  await reread
  assert.ok(calls > originalCalls)
  await pending.getByText(draft.reason).waitFor()
  await button(pending,'驳回').click()
  assert.equal(await button(pending,'确认驳回').isDisabled(),true)
  await pending.getByRole('textbox').fill('合成对账待复核')
  await button(pending,'确认驳回').click()
  await pending.getByText(/原件仍保留/).waitFor()
  assert.deepEqual(writes.at(-1),{ decision: 'REJECT', reason: '合成对账待复核' })
  await open(owner)
  await button(mine,'我的销毁申请').click()
  await mine.getByText(/合成对账待复核/).waitFor()
  await button(mine,'归档文件').click()
  await button(mine,'申请销毁').click()
  await mine.getByRole('textbox').fill(draft.reason)
  await apply.click()
  await mine.getByText('等待审批',{ exact: true }).waitFor()
  assert.notEqual(writes[0].operationId,writes.at(-1).operationId)

  mode = 'mismatch'
  await open(approver)
  await pending.getByText(/未能读取销毁申请/).waitFor()
  assert.equal(await pending.getByText(hidden).count(),0)
  mode = ''
  await button(page,'刷新队列').click()
  await pending.getByText(draft.reason).waitFor()
  for (mode of ['changed','wrong-receipt','normal']) {
    await button(pending,mode === 'normal' ? '重新核对并批准' : '批准销毁').click()
    const confirm = button(pending,'确认批准销毁')
    assert.equal(await confirm.isDisabled(),true)
    await layout(pending)
    await pending.getByRole('checkbox').check()
    const before = writes.length
    await confirm.click()
    await pending.getByText(mode === 'changed' ? /审批权限已变化/ : mode === 'wrong-receipt'
      ? /暂时无法确认审批结果/ : /取件已停止/).waitFor()
    assert.equal(writes.length,before + 1)
    assert.deepEqual(writes.at(-1),approved)
    if (mode === 'wrong-receipt') {
      await retained(draft.id, owner.id, approver.id, archive.fileId, archive.versionId)
      await open(approver)
      await pending.getByText('审批结果待核对').waitFor()
      assert.equal(await button(pending,'批准销毁').count(),0)
      assert.equal(await button(pending,'驳回').count(),0)
      await layout(pending)
      for (const wrong of [{ id: id(40) }, { operationId: operation }, { decidedBy: id(41) },
        { applicantId: id(42) }, { versionId: id(43) }, { fileId: id(44) }]) {
        await lookup(pending, { ...managerRow(queued), ...wrong, name: hidden }, /暂时无法核对/)
        assert.equal(await button(pending,'重新核对并批准').count(),0)
      }
      await lookup(pending, null, /暂未查到你的审批记录/)
      assert.ok(!(await pending.innerText()).includes('其他负责人已'))
      await button(pending,'重新核对并批准').waitFor()
    }
  }
  await pending.getByText(/暂无待你处理/).waitFor()
  // 模拟当前页原本可用，点击时审批刚完成。刷新后不能再提交或继续查旧任务。
  item = { ...draft }
  await open(owner)
  mode = 'check-conflict'
  await start.click()
  await mine.getByText(/无法继续复检/).waitFor()
  await mine.getByText('已批准，正在清理',{ exact: true }).waitFor()
  assert.equal(await start.count(),0)
  assert.equal(await result.count(),0)
  mode = ''
  item = { ...queued, status: 'FAILED', clearedCount: 1 }
  await open(owner)
  await button(mine,'查看申请').waitFor()
  assert.equal(await button(mine,'取回原件').count(),0)
  assert.equal(await button(mine,'申请销毁').count(),0)
  assert.equal(await start.count(),0)
  assert.equal(await result.count(),0)
  await button(mine,'查看申请').click()
  await mine.getByText(/已清理 1 \/ 3 个版本/).waitFor()
  assert.equal(filtered,archive.fileId)
  await button(mine,'查看全部').click()
  await button(mine,'重试清理').waitFor()
  assert.equal(filtered,null)
  await button(mine,'重试清理').click()
  await layout(mine)
  const beforeRetry = writes.length
  mode = 'lost'
  await button(mine,'确认重试').click()
  await mine.getByText('已批准，正在清理',{ exact: true }).waitFor()
  assert.equal(writes.length,beforeRetry + 1)
  assert.deepEqual(writes.at(-1),{ expectedAttempt: 1 })
  await retained(operation, draft.id)
  await lookup(mine,{ ...mineRow(item), id: id(72) },/暂时无法核对/)
  await lookup(mine,mineRow(item),/已核对.*正在清理/)
  mode = ''
  item = { ...item, status: 'COMPLETED', clearedCount: 3, completedAt: '2026-12-13T03:21:00Z' }
  await button(mine,'刷新归档记录').click()
  await mine.getByText(/清理完成于/).waitFor()
  assert.equal(await button(mine,'重试清理').count(),0)

  // 同一申请人对同一版本连续有多份历史时，旧操作号即使其他内容都相同也不能当成成功。
  item = undefined
  await open(owner)
  await button(mine,'申请销毁').click()
  await mine.getByRole('textbox').fill(draft.reason)
  mode = 'refresh'
  const beforeRefresh = writes.length
  await apply.click()
  await mine.getByText(/登录已恢复/).waitFor()
  assert.equal(writes.length,beforeRefresh + 1,'恢复登录不能自动重发销毁申请')
  mode = 'wrong-operation'
  await apply.click()
  await mine.getByText(/暂时无法确认结果/).waitFor()
  const originalOperation = operation
  await retained(originalOperation)
  await button(mine,'归档文件').click()
  await mine.getByText('销毁申请待核对').waitFor()
  assert.equal(await button(mine,'申请销毁').count(),0)
  await lookup(mine,'offline',/暂时无法核对/)
  await lookup(mine,'malformed',/暂时无法核对/)
  await lookup(mine,null,/暂未查到本次申请/)
  await button(mine,'重新核对申请').waitFor()
  assert.equal(writes.length,beforeRefresh + 2)
  await button(mine,'重新核对申请').click()
  assert.equal(await mine.getByRole('textbox').inputValue(),'')
  await mine.getByRole('textbox').fill(draft.reason)

  // 确认后直接离开，不等待服务端回执。原操作者回来仍能找到同一编号，其他账号无入口。
  mode = 'leave'
  const submitted = page.waitForRequest(req => req.method() === 'POST' && req.url().endsWith('/destruction-reviews'))
  await apply.click()
  await submitted
  await retained(originalOperation)
  otherAccount = true
  await open(owner)
  await button(mine,'申请销毁').waitFor()
  release()
  release = undefined
  assert.equal(await button(mine,'核对本次结果').count(),0)
  assert.equal(operation,originalOperation)
  otherAccount = false
  await open(owner)
  await lookup(mine,mineRow(item),/已核对.*等待审批/)
  assert.equal(writes.length,beforeRefresh + 3)

  // 负责人发出驳回，错误决定者回执不能结束跟踪。空待办、空回执都不说明其他负责人已经处理。
  mode = 'wrong-actor'
  await open(approver)
  await button(pending,'驳回').click()
  await pending.getByRole('textbox').fill('合成对账待复核')
  await button(pending,'确认驳回').click()
  await pending.getByText(/暂时无法确认审批结果/).waitFor()
  await pending.getByText(/暂无待你处理/).waitFor()
  await retained(draft.id, owner.id, approver.id)
  await lookup(pending,null,/暂未查到你的审批记录/)
  assert.equal(await button(pending,'重新核对并批准').count(),0)
  await lookup(pending,managerRow(item),/你已驳回.*原件仍保留/)
  assert.ok(!(await stored()).includes(draft.id))

  // 用真实的等待上限复现批准请求已送达、页面没等到回执。迟到的“已排队”不得覆盖刚核对的“已清理”。
  item = { ...draft }
  mode = 'timeout'
  await open(approver)
  await button(pending,'批准销毁').click()
  await pending.getByRole('checkbox').check()
  const beforeTimeout = writes.length
  await button(pending,'确认批准销毁').click()
  await pending.getByText(/暂时无法确认审批结果/).waitFor({ timeout: 35_000 })
  assert.equal(writes.length,beforeTimeout + 1)
  await retained(draft.id)
  otherAccount = true
  await open(approver)
  await pending.getByText(/暂无待你处理/).waitFor()
  assert.equal(await button(pending,'核对本次结果').count(),0)
  otherAccount = false
  await open(approver)
  const completed = { ...queued, status: 'COMPLETED', clearedCount: 3, completedAt: '2026-12-13T03:21:00Z' }
  await lookup(pending,managerRow(completed),/你已批准销毁.*全部版本已清理/)
  release()
  release = undefined
  await pending.getByText(/暂无待你处理/).waitFor()
  assert.ok(!(await pending.innerText()).includes('正在清理'))
  assert.equal(writes.length,beforeTimeout + 1)
  assert.equal(await button(pending,'核对本次结果').count(),0)
  mode = ''
  item = completed
  await open(owner)
  await mine.getByText(/还没有到期归档/).waitFor()
  expired = true
  await button(mine,'刷新归档记录').click()
  await page.getByRole('heading',{ name: '登录工作台' }).waitFor()
  assert.equal(await page.getByText(archive.name).count(),0)
  assert.deepEqual(errors,[])
  assert.equal(downloads.length,1)
  console.log('归档取回、独立销毁审批、清理重试及 4 种宽度检查通过')
  console.log('销毁回执、账号隔离与归档复检恢复检查通过')
} finally {
  release?.()
  await browser.close()
}
