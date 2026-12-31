/**
 * 真实浏览器、受控回执。只检查申请人和审批人的交互、页面展示及发出的请求。
 * 所有页面及合成接口都由本脚本接管，不登录真实账号，不调用外部模型。
 * 模型的实际出站约束、事务和访问控制由后端与独立的 Dify 演练验证。
 */
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { basename, extname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR ?? '.', 'package.json'))('playwright')
const origin = 'https://ai-reviews.test'
const id = n => '26000000-0000-4000-8000-' + String(n).padStart(12, '0')
const owner = { id: id(1), name: '合成资料员', roleCodes: ['EMPLOYEE'], roleNames: ['资料员'],
  permissions: ['MANAGE_FILES'], menus: ['FILES'] }
const reviewer = { id: id(2), name: '合成负责人', roleCodes: ['ADMIN'], roleNames: ['负责人'],
  permissions: ['APPROVE_ACCESS'], menus: ['APPROVALS'] }
const policy = 'text-v1.mask-v1.siliconflow-bge-m3.dify-deepseek-flash.v1'
const now = '2026-12-01T11:10:00Z'
const proposal = {
  id: id(3), fileId: id(4), versionId: id(5), generation: id(6), policy,
  name: '合成文件' + 'A'.repeat(65) + '.txt', securityLevel: 'INTERNAL', versionNumber: 5,
  applicantId: owner.id, applicantName: owner.name, reason: '核对合成资料的交接事项',
  status: 'PENDING', requestedAt: '2026-12-01T09:00:00Z', expiresAt: '2026-12-02T09:00:00Z',
  decidedAt: null, rejectionReason: null,
}
const approved = { ...proposal, status: 'APPROVED', decidedAt: now }
const rejected = { ...proposal, status: 'REJECTED', decidedAt: now, rejectionReason: '请补充资料范围' }
const binding = { expectedGeneration: proposal.generation, expectedCurrentVersionId: proposal.versionId,
  expectedSecurityLevel: proposal.securityLevel, expectedPolicy: policy }
const button = (root, name) => root.getByRole('button', { name, exact: true })
const click = (root, name) => button(root, name).click()

async function inspect(browser, width) {
  const context = await browser.newContext({ viewport: { width, height: 760 }, locale: 'zh-CN',
    reducedMotion: 'reduce', serviceWorkers: 'block' })
  const page = await context.newPage()
  page.setDefaultTimeout(7500)
  let actor = owner
  let pending = [proposal]
  let mine = []
  const available = { fileId: proposal.fileId, versionId: proposal.versionId, generation: proposal.generation, policy,
    securityLevel: 'INTERNAL', state: 'READY', count: 2, cloudState: 'AVAILABLE', reason: 'ELIGIBLE',
    canRequest: true, canRebuild: true, reviewId: null, expiresAt: null }
  let state = available
  let mode = 'normal'
  let decision
  let ownReply
  let release
  let unavailable = false
  let unexpected = 0
  const sent = [], posted = [], removed = [], lookups = [], ownerReads = []
  page.on('pageerror', () => unexpected++)
  await context.route('**/*', async route => {
    const request = route.request()
    const { pathname, origin: target, searchParams } = new URL(request.url())
    const send = (json, status = 200) => route.fulfill({ json, status })
    if (origin !== target) { unexpected++; return route.abort() }
    if (!pathname.startsWith('/api/v1/')) {
      const path = pathname.startsWith('/assets/') ? 'assets/' + basename(pathname) : 'index.html'
      const contentType = { '.html': 'text/html', '.css': 'text/css', '.js': 'application/javascript',
        '.svg': 'image/svg+xml', '.webp': 'image/webp' }[extname(path)]
      return route.fulfill({ body: await readFile(resolve(dist, path)), contentType })
    }
    const path = pathname.slice('/api/v1'.length)
    const method = request.method()
    if (path === '/auth/refresh') return send({ accessToken: 'fixture', mustChangePassword: false })
    if (path === '/me') return send(actor)
    if (path === '/dashboard') return send({ asOf: now, pendingReviews: 0, pendingFileReviews: 0,
      pendingAiReviews: pending.length, pendingDestructions: 0,
      receivedShares: 0, reviewUpdates: 0, availableRequests: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
    if (path === '/file-capabilities') return send({ approvalDefaultDays: 7 })
    if (path === '/files/' + proposal.fileId && method === 'GET' && actor === owner) {
      return send({ id: proposal.fileId, name: proposal.name, owner: { id: owner.id, name: owner.name },
        currentVersionId: proposal.versionId, versionNumber: 5, sizeBytes: 256, securityLevel: 'INTERNAL',
        permissions: ['VIEW','DOWNLOAD'], previewAvailable: true })
    }
    if (path === '/files/' + proposal.fileId + '/index-status' && method === 'GET' && actor === owner) return send(state)
    if (path === '/files/' + proposal.fileId + '/ai-reviews' && method === 'POST' && actor === owner) {
      const body = request.postDataJSON()
      sent.push(body)
      if (mode === 'applyMissing') return route.abort()
      if (mode === 'applyConflict') return send({ code: 'OPERATION_CONFLICT' }, 409)
      const item = { ...proposal, expiresAt: body.expiresAt }
      mine = [item]
      state = { ...state, cloudState: 'PENDING', reviewId: item.id, canRequest: false, expiresAt: item.expiresAt }
      if (mode === 'applyLost') return route.abort()
      return send(item)
    }
    if (path === '/ai-reviews' && method === 'GET') {
      const scope = searchParams.get('scope')
      if (scope === 'SUBMITTED' || (scope === 'MINE' && searchParams.has('reviewId'))) {
        if (actor !== owner) unexpected++
        ownerReads.push([...searchParams])
        if (ownReply === 'outage') return route.abort()
        return send({ page: 1, size: 1, total: ownReply ? 1 : 0, items: ownReply ? [ownReply] : [] })
      }
      if (scope === 'DECIDED') {
        if (actor !== reviewer) unexpected++
        lookups.push([...searchParams])
        if (decision === 'outage') return route.abort()
        return send({ page: 1, size: 1, total: decision ? 1 : 0, items: decision ? [decision] : [] })
      }
      if (scope !== (actor === owner ? 'MINE' : 'PENDING') || searchParams.has('reviewId')
        || searchParams.get('size') !== '5') unexpected++
      if (unavailable) return route.abort()
      const list = actor === owner ? mine : pending
      const current = Number(searchParams.get('page'))
      return send({ page: current, size: 5, total: list.length, items: list.slice(5 * (current - 1), 5 * current) })
    }
    if (path === '/ai-reviews/' + proposal.id && method === 'DELETE' && actor === owner) {
      removed.push(path)
      mine = mine.map(item => item.id === proposal.id ? { ...item, status: 'WITHDRAWN' } : item)
      if (mode === 'stopLost') return route.abort()
      return route.fulfill({ status: 204 })
    }
    const item = pending.find(row => path === '/ai-reviews/' + row.id + '/decisions')
    if (item && method === 'POST' && actor === reviewer) {
      const body = request.postDataJSON()
      posted.push(body)
      if (mode === 'stale') return send({ code: 'AI_POLICY_CHANGED' }, 409)
      if (mode === 'mismatch') return send({ ...rejected, rejectionReason: body.reason, generation: id(90) })
      if (mode === 'noTime') return send({ ...rejected, rejectionReason: body.reason, decidedAt: null })
      pending = pending.filter(row => row.id !== item.id)
      if (mode === 'lost') return route.abort()
      // 使用真实浏览器时限。请求挂起时还要检查整页重开后，迟到的回执不能改写新页面。
      if (mode === 'timeout' || mode === 'leave') await new Promise(resolve => { release = resolve })
      return send(body.decision === 'APPROVE' ? { ...item, status: 'APPROVED', decidedAt: now }
        : { ...item, status: 'REJECTED', rejectionReason: body.reason, decidedAt: now })
    }
    unexpected++
    return route.abort()
  })

  const dialog = page.getByRole('dialog')
  const fits = async () => {
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
    if (await dialog.isVisible()) assert.equal(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth), true)
  }
  const disclosure = async () => {
    const text = await dialog.innerText()
    for (const hint of ['硅基流动', 'DeepSeek', '最多 8 段', '仍可能漏掉', '无法收回', '不会让其他人获得文件权限']) {
      assert.ok(text.includes(hint))
    }
    await fits()
    // 仅测页面不横向滚动还不够。窄屏不得因聚焦底部按钮跳过标题、文件名和版本。
    assert.equal(await dialog.evaluate(el => {
      const heading = el.querySelector('h2')
      return heading === document.activeElement && el.scrollTop === 0
        && heading.getBoundingClientRect().top >= el.getBoundingClientRect().top
    }), true)
  }

  try {
    // 先核对重载中的待审状态，再核对期限已过、旧批次尚在收尾的短暂阶段。
    // 两个状态只通过刷新读取，不能把按钮误标成“停止处理”或再次发送申请。
    state = { ...available, state: 'QUEUED', cloudState: 'PENDING', reason: 'NOT_READY',
      canRequest: false, canRebuild: false, reviewId: proposal.id, expiresAt: proposal.expiresAt }
    await page.goto(origin + '/files/' + proposal.fileId)
    const index = page.getByTestId('index-panel')
    await index.getByText(/^正文查找与云端处理/).click()
    await index.getByText(/申请仍在等待审批/).waitFor()
    assert.equal(await button(index, '撤回申请').count(), 1)
    assert.equal(await button(index, '停止云端处理').count(), 0)
    await fits()
    state = { ...available, cloudState: 'LOCAL_ONLY', reason: 'REVIEW_ENDING', canRequest: false }
    await click(index, '刷新处理进度')
    await index.getByText(/上次申请已到期/).waitFor()
    assert.equal(await button(index, '申请云端处理').count(), 0)
    assert.equal(sent.length + removed.length, 0)
    await fits()

    // 申请人明确选择并确认接收方和有效期。主管的审批页面不得出现阅读原件的入口。
    state = available
    await click(index, '刷新处理进度')
    await click(index, '申请云端处理')
    await disclosure()
    await dialog.getByLabel('申请用途').fill('   ')
    await click(dialog, '确认提交')
    await dialog.getByText(/请写明/).waitFor()
    assert.equal(sent.length, 0)
    await dialog.getByLabel('申请用途').fill(' ' + proposal.reason + ' ')
    await click(dialog, '确认提交')
    await index.getByText(/等待其他负责人审批/).waitFor()
    assert.equal(sent.length, 1)
    assert.match(sent[0].operationId, /^[\da-f-]{36}$/)
    assert.ok(Date.parse(sent[0].expiresAt) > Date.now())
    assert.deepEqual(sent[0], { ...binding, operationId: sent[0].operationId, expiresAt: sent[0].expiresAt, reason: proposal.reason })
    await index.getByRole('link', { name: '查看云端处理申请' }).click()
    const history = page.getByRole('region', { name: '我的处理记录' })
    const stop = async (name, feedback) => {
      await click(history, name)
      await dialog.getByText(/无法收回/).waitFor()
      await click(dialog, '确认停止')
      await history.getByText(feedback).waitFor()
      await history.getByText('已停止', { exact: true }).waitFor()
    }
    await stop('撤回申请', /已撤回这次申请/)
    mine = [approved, { ...rejected, id: id(10) }]
    await click(history, '刷新记录')
    await history.getByText(/请补充资料范围/).waitFor()
    await stop('停止云端处理', /已停止今后的云端处理/)
    assert.equal(removed.length, 2)
    assert.equal(await button(history, '核对后批准').count(), 0)
    await fits()

    // 申请人没拿到单号时用原操作号精确核对。审批人自己的回执接口不用于追踪申请人。
    const filePage = async () => {
      await page.goto(origin + '/files/' + proposal.fileId)
      await index.getByText(/^正文查找与云端处理/).click()
      await index.getByText('可以在本机查找正文。').waitFor()
    }
    const ownLookup = async (panel, scope, result, hint) => {
      ownReply = result
      const before = [sent.length, removed.length, ownerReads.length]
      await click(panel, '核对本次结果')
      await panel.getByText(hint).waitFor()
      assert.deepEqual([sent.length, removed.length, ownerReads.length], [before[0], before[1], before[2] + 1])
      const key = scope === 'SUBMITTED' ? ['operationId', sent.at(-1).operationId] : ['reviewId', proposal.id]
      assert.deepEqual(ownerReads.at(-1), [['scope', scope], key, ['page', '1'], ['size', '1']])
    }
    const submitOriginal = async kind => {
      state = available
      mode = kind
      await filePage()
      await click(index, '申请云端处理')
      await dialog.getByLabel('申请用途').fill(proposal.reason)
      await click(dialog, '确认提交')
      await index.getByText(/暂时无法确认是否已提交申请/).waitFor()
      const stored = await page.evaluate(() => JSON.stringify(sessionStorage))
      assert.ok(stored.includes(sent.at(-1).operationId))
      for (const value of [proposal.reason, proposal.name, sent.at(-1).expiresAt, owner.name]) assert.ok(!stored.includes(value))
      assert.equal(await button(index, '申请云端处理').count(), 0)
    }
    await submitOriginal('applyLost')
    await index.getByRole('link', { name: '查看云端处理申请' }).click()
    await history.getByText(/暂时无法确认是否已提交申请/).waitFor()
    await ownLookup(history, 'SUBMITTED', { ...mine[0], applicantId: id(87) }, /暂时无法核对/)
    await ownLookup(history, 'SUBMITTED', { ...mine[0], generation: id(87) }, /暂时无法核对/)
    await ownLookup(history, 'SUBMITTED', mine[0], /已查到本次申请，正在等待审批/)
    assert.equal(await history.getByTestId('ai-owner-check').count(), 0)

    // 在记录页停止，文件页核对，回执未核实前禁止同一笔停止命令重发。
    mode = 'stopLost'
    await click(history, '撤回申请')
    await click(dialog, '确认停止')
    await history.getByText(/暂时无法确认是否已停止/).waitFor()
    await filePage()
    assert.equal(await button(index, '撤回申请').count(), 0)
    await ownLookup(index, 'MINE', { ...mine[0], id: id(89) }, /暂时无法核对/)
    state = { ...available, generation: id(88) }
    await ownLookup(index, 'MINE', mine[0], /这份申请已撤回/)

    // 服务端暂未找到申请，且最新版本仍可申请。明确重填才重提，重提沿用原编号。
    await submitOriginal('applyMissing')
    const original = sent.at(-1).operationId
    await filePage()
    assert.equal(await button(index, '申请云端处理').count(), 0)
    await ownLookup(index, 'SUBMITTED', 'outage', /暂时无法核对/)
    assert.equal(await button(index, '重新确认申请').count(), 0)
    for (const retry of ['applyConflict','normal']) {
      await ownLookup(index, 'SUBMITTED', null, /暂未查到这次操作/)
      await click(index, '重新确认申请')
      assert.equal(await dialog.getByLabel('申请用途').inputValue(), '')
      await dialog.getByLabel('申请用途').fill(proposal.reason)
      mode = retry
      await click(dialog, '确认提交')
      if (retry === 'applyConflict') await index.getByText(/文件或申请已经变化/).waitFor()
      else await index.getByText(/等待其他负责人审批/).waitFor()
      assert.equal(sent.at(-1).operationId, original)
    }
    assert.equal(sent.length, 5)
    assert.equal(await index.getByTestId('ai-owner-check').count(), 0)
    mode = 'stopLost'
    await click(index, '撤回申请')
    await click(dialog, '确认撤回')
    await index.getByText(/暂时无法确认是否已停止/).waitFor()
    await index.getByRole('link', { name: '查看云端处理申请' }).click()
    await ownLookup(history, 'MINE', mine[0], /这份申请已撤回/)
    assert.equal(removed.length, 4)
    assert.equal(await history.getByTestId('ai-owner-check').count(), 0)
    await fits()

    mode = 'normal'
    actor = reviewer
    await page.goto(origin + '/admin?tab=ai-reviews')
    const queue = page.getByRole('region', { name: '待我审批' })
    const row = queue.getByRole('listitem').first()
    const check = button(queue, '核对本次结果')
    const uncertain = queue.getByRole('alert').filter({ hasText: /暂时无法确认审批结果/ })
    await row.getByText(/版本 5.*内部.*合成资料员/).waitFor()
    assert.equal(await queue.getByRole('link').count(), 0)
    await click(row, '核对后批准')
    await disclosure()
    await click(dialog, '取消')
    assert.equal(posted.length, 0)
    await click(row, '核对后批准')
    await click(dialog, '确认批准')
    await queue.getByText(/已批准这个版本.*未新增/).waitFor()
    assert.deepEqual(posted, [{ ...binding, decision: 'APPROVE', reason: null }])

    // 末页最后一笔提交后自动回到仍有申请的上一页。
    pending = [...Array.from({ length: 5 }, (_, n) => ({ ...proposal, id: id(20 + n), fileId: id(30 + n) })), proposal]
    await click(queue, '刷新记录')
    await click(queue, '下一页')
    await queue.getByText('第 2 / 2 页').waitFor()
    await click(row, '驳回')
    const reject = button(dialog, '确认驳回')
    assert.equal(await reject.isDisabled(), true)
    await dialog.getByRole('textbox').fill('   ')
    assert.equal(await reject.isDisabled(), true)
    await dialog.getByRole('textbox').fill(' 请补充资料范围 ')
    await reject.click()
    await queue.getByText(/已驳回。申请人/).waitFor()
    await queue.getByText(/第 1–5 条，共 5 条/).waitFor()
    assert.deepEqual(posted[1], { ...binding, decision: 'REJECT', reason: '请补充资料范围' })
    pending = [proposal]
    mode = 'stale'
    await click(queue, '刷新记录')
    await click(row, '核对后批准')
    await click(dialog, '确认批准')
    await queue.getByText(/文件或申请已经变化/).waitFor()
    assert.equal(await check.count(), 0)

    async function interrupt(kind) {
      pending = [proposal]
      mode = kind
      const previous = posted.length
      await click(queue, '刷新记录')
      await click(row, '驳回')
      await dialog.getByRole('textbox').fill('合成草稿，不可持久保存')
      const start = Date.now()
      await click(dialog, '确认驳回')
      if (kind === 'leave') {
        await dialog.getByText('正在提交…').waitFor()
        await page.reload()
        release()
      }
      await uncertain.waitFor({ timeout: kind === 'timeout' ? 22500 : 7500 })
      if (kind === 'timeout') {
        assert.ok(Date.now() - start >= 14500)
        release()
      }
      await check.waitFor()
      assert.equal(posted.length, previous + 1)
      assert.equal(await queue.getByText(/你已|申请人可以查看/).count(), 0)
      await fits()
      const saved = await page.evaluate(() => JSON.stringify(sessionStorage))
      for (const required of [proposal.id, proposal.fileId, proposal.versionId, proposal.generation]) assert.ok(saved.includes(required))
      for (const privateText of [proposal.name, proposal.reason, owner.name, '合成草稿', 'REJECT']) {
        assert.ok(!saved.includes(privateText))
      }
    }
    async function lookup(result, message) {
      decision = result
      const previous = posted.length
      const reads = lookups.length
      await check.click()
      await queue.getByText(message).waitFor()
      assert.equal(lookups.length, reads + 1)
      assert.deepEqual(lookups.at(-1), [['scope', 'DECIDED'], ['reviewId', proposal.id], ['page', '1'], ['size', '1']])
      assert.equal(posted.length, previous)
    }

    // 版本、处理批次、用途、申请人或时间不符都不能直接解锁。旧表单不能带入重开的确认。
    await interrupt('mismatch')
    await click(queue, '刷新记录')
    await row.getByText('审批结果待核对。').waitFor()
    assert.equal(await button(row, '驳回').count(), 0)
    for (const value of ['outage', { ...approved, id: id(87) }, { ...approved, applicantId: reviewer.id },
      { ...approved, decidedAt: null }, { ...approved, reason: '另一份用途' }, { ...approved, generation: id(92) }]) {
      await lookup(value, /暂时无法核对/)
      assert.equal(await button(row, '重新确认').count(), 0)
    }
    pending = [{ ...proposal, generation: id(98) }]
    await lookup(null, /暂未查到你的审批记录/)
    await row.getByText('审批结果待核对。').waitFor()
    assert.equal(await button(row, '重新确认').count(), 0)
    pending = [proposal]
    await click(queue, '刷新记录')
    const before = posted.length
    await click(row, '重新确认')
    await click(row, '驳回')
    assert.equal(await dialog.getByRole('textbox').inputValue(), '')
    assert.equal(posted.length, before)
    await click(dialog, '取消')

    // 原队列已清空且换了账号，既不应继承旧人的回执，也不应迫使本人依赖队列才能查证。
    await interrupt('lost')
    actor = { ...reviewer, id: id(99) }
    await page.reload()
    await queue.getByText(/暂时没有需要/).waitFor()
    assert.equal(await check.count(), 0)
    actor = reviewer
    unavailable = true
    await page.reload()
    await uncertain.waitFor()
    await queue.getByText(/暂时读不到/).waitFor()
    unavailable = false
    await lookup(null, /暂未查到你的审批记录/)
    assert.equal(await queue.getByText(/其他负责人|他人处理|你已/).count(), 0)
    assert.equal(await button(queue, '重新确认').count(), 0)
    await lookup(rejected, /你已驳回这份申请/)
    assert.equal(await check.count(), 0)

    for (const [kind, result, feedback] of [
      ['noTime', { ...approved, status: 'WITHDRAWN' }, /你曾批准.*许可现已结束/],
      ['timeout', approved, /你已批准这个版本/],
      ['leave', { ...approved, status: 'EXPIRED' }, /你曾批准.*许可现已结束/],
    ]) {
      await interrupt(kind)
      pending = []
      await lookup(result, feedback)
      assert.equal(await check.count(), 0)
      assert.equal(await page.evaluate(id => JSON.stringify(sessionStorage).includes(id), proposal.id), false)
    }

    // 旧页面没有解释过的新策略、本人申请及不合规状态均不提供审批按钮。
    for (const wrong of [{ ...proposal, policy: 'future' }, { ...proposal, applicantId: reviewer.id }, approved]) {
      pending = [wrong]
      await click(queue, '刷新记录')
      await queue.getByText(/暂时读不到/).waitFor()
      assert.equal(await button(queue, '核对后批准').count(), 0)
    }
    assert.equal(unexpected, 0)
  } finally {
    release?.()
    await context.close()
  }
}

const browser = await firefox.launch()
try {
  for (const width of [1280, 320]) await inspect(browser, width)
  console.log('云端处理申请与审批范围核对通过')
  console.log('云端审批回执与超时恢复通过')
} finally { await browser.close() }
