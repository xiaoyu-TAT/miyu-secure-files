/**
 * 负责人和审计员的受控浏览器回归。测试范围仅限合成响应下的界面分支与实际发出的请求。
 * 审批资格、事务和审计结果由真实服务及 EnterpriseFlowTests 独立核对。
 */
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { basename, extname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR ?? '.', 'package.json'))('playwright')
const origin = 'https://file-reviews.test'
const id = n => '20000000-0000-4000-8000-' + String(n).padStart(12, '0')
const reviewer = { id: id(1), name: '合成负责人', roleCodes: ['ADMIN'], roleNames: ['负责人'],
  permissions: ['APPROVE_ACCESS', 'VIEW_AUDIT'], menus: ['APPROVALS', 'AUDIT_OVERVIEW', 'AUDIT_EVENTS'] }
const before = '2026-12-01T09:00:00Z'
const after = '2026-12-02T09:00:00Z'
const now = '2026-12-01T11:10:00Z'
const share = {
  id: id(2), fileId: id(3), kind: 'SHARE', status: 'PENDING', fileName: '合成财务台账' + 'A'.repeat(48) + '.txt',
  versionId: id(4), versionNumber: 3, applicant: { id: id(5), name: '合成财务', memberCode: 'M000005' },
  reason: '核对差旅预算是否一致', securityLevel: 'CONFIDENTIAL', targetLevel: null, permission: 'PREVIEW',
  invitees: [{ id: id(6), name: '合成出纳', memberCode: 'M000006' }], expiresAt: after, maxAccessCount: 2,
  watermark: true, passwordRequired: true, createdAt: before, decidedAt: null, comment: null, shareId: null,
}
const lower = { ...share, id: id(7), fileName: '合成公开通知.txt', kind: 'DOWNGRADE', permission: null,
  reason: '发布稿已去除明细', targetLevel: 'INTERNAL', invitees: [], expiresAt: null,
  maxAccessCount: null, watermark: false, passwordRequired: false }
const alert = { id: id(20), fileId: id(3), versionId: id(4), checkId: null, type: 'DOWNLOAD_VOLUME',
  reasonCode: 'SENSITIVE_DOWNLOAD_VOLUME', risk: 'HIGH', status: 'OPEN', title: '短时间内多次下载机密文件',
  occurrences: 2, revision: 2, occurredAt: before, latestAt: now, downloadActorId: id(6),
  windowSeconds: 60, downloadCount: 4, resolution: null, handledAt: null, handledBy: null }
const click = (entry, name) => entry.getByRole('button', { name, exact: true }).click()

async function inspect(browser, width) {
  const context = await browser.newContext({ viewport: { width, height: 770 }, reducedMotion: 'reduce',
    locale: 'zh-CN', serviceWorkers: 'block' })
  const page = await context.newPage()
  page.setDefaultTimeout(7000)
  let pending = [share, lower]
  let mode = 'normal'
  let decision = null
  let pendingUnavailable = false
  let release
  const lookups = []
  const approved = { ...share, fileName: '文件已不可见', shareId: id(8), status: 'APPROVED', decidedAt: now }
  let unexpected = 0
  const submitted = []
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
    if (path === '/auth/refresh') return send({ accessToken: 'fixture', mustChangePassword: false })
    if (path === '/me') return send(reviewer)
    if (path === '/dashboard') return send({ asOf: now, pendingReviews: 0, pendingFileReviews: pending.length,
      pendingAiReviews: 0, pendingDestructions: 0,
      receivedShares: 0, reviewUpdates: 0, availableRequests: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
    if (path === '/file-capabilities') return send({ approvalDefaultDays: 7 })
    if (path === '/access-requests' && searchParams.get('scope') === 'REVIEW' && request.method() === 'GET')
      return send({ page: 1, size: Number(searchParams.get('size')), total: 0, items: [] })
    if (path === '/workspace/summary' && searchParams.get('scope') === 'REVIEW')
      return send({ scope: 'REVIEW', total: 0, counts: { PENDING: 0, APPROVED: 0, REJECTED: 0, WITHDRAWN: 0, CLOSED: 0 } })
    if (path === '/security-alerts') return send({ page: 1, size: 20, total: 1, items: [alert] })
    if (path === '/security-alerts/' + alert.id) return send(alert)
    if (path === '/file-reviews' && request.method() === 'GET') {
      if (searchParams.get('scope') === 'DECIDED') {
        // 查询始终只核对一笔原申请，不应携带意见、收件人、账号或自定筛选项。
        lookups.push([...searchParams])
        if (decision === 'outage') return route.abort()
        return send({ page: 1, size: 1, total: decision ? 1 : 0, items: decision ? [decision] : [] })
      }
      if (searchParams.get('scope') !== 'PENDING') unexpected++
      if (pendingUnavailable) return route.abort()
      return send({ page: 1, size: 5, total: pending.length, items: pending })
    }
    const row = pending.find(item => path === '/file-reviews/' + item.id + '/decisions')
    if (row && request.method() === 'POST') {
      const body = request.postDataJSON()
      submitted.push(body)
      if (mode === 'stale') return send({ code: 'REQUEST_DECIDED', message: '已由其他负责人处理' }, 409)
      if (mode === 'version') return send({ code: 'VERSION_CHANGED', message: '文件版本已变化' }, 409)
      if (mode === 'mismatch') return send({ ...row, id: id(13), shareId: id(99), status: 'APPROVED', decidedAt: now })
      pending = pending.filter(item => item !== row)
      if (mode === 'lost') return route.abort()
      // 保持 POST 挂起，分别由浏览器的真实 15 秒期限和组件卸载取消，之后才补发迟到回执。
      if (mode === 'timeout' || mode === 'leave') await new Promise(resolve => { release = resolve })
      return send({ ...row, decidedAt: now, comment: body.comment || null,
        status: body.decision === 'APPROVE' ? 'APPROVED' : 'REJECTED',
        shareId: body.decision === 'APPROVE' && row.kind === 'SHARE' ? id(8) : null })
    }
    unexpected++
    return route.abort()
  })

  try {
    await page.goto(origin + '/admin?tab=file-reviews')
    const panel = page.getByRole('region', { name: '待我处理的文件审批' })
    const top = panel.getByRole('article').first()
    await top.getByText('仅限预览', { exact: true }).waitFor()
    assert.match(await top.innerText(), /合成出纳/)
    assert.match(await top.innerText(), /合计 2 次/)
    assert.match(await top.innerText(), /核对差旅预算/)
    await click(top, '批准分享')
    assert.equal(submitted.length, 0)
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
    await click(top, '确认批准')
    await panel.getByText(/已批准分享/).waitFor()
    assert.deepEqual(submitted, [{ expectedCurrentVersionId: share.versionId, decision: 'APPROVE', comment: '' }])
    await top.getByText(/机密.*内部/).waitFor()
    await click(top, '驳回')
    const reject = top.getByRole('button', { name: '确认驳回' })
    assert.equal(await reject.isDisabled(), true)
    await top.getByRole('textbox').fill('   ')
    assert.equal(await reject.isDisabled(), true)
    await top.getByRole('textbox').fill(' 请先核对发布范围 ')
    await reject.click()
    await panel.getByText(/已驳回，申请人/).waitFor()
    assert.deepEqual(submitted[1], { expectedCurrentVersionId: lower.versionId, decision: 'REJECT', comment: '请先核对发布范围' })
    pending = [lower]
    await click(page, '刷新队列')
    await click(top, '批准降密')
    await click(top, '确认批准')
    await panel.getByText(/密级已调整为/).waitFor()

    // 明确业务冲突仍然要求读新列表，不能直接批准先前版本。
    pending = [share]
    for (const state of ['stale', 'version']) {
      mode = state
      const previous = submitted.length
      await click(page, '刷新队列')
      await click(top, '批准分享')
      await click(top, '确认批准')
      await panel.getByRole('alert').filter({ hasText: /状态或审批权限/ }).waitFor()
      await top.getByRole('button', { name: '批准分享', exact: true }).waitFor()
      assert.equal(submitted.length, previous + 1)
      assert.equal(await panel.getByText(/已批准分享/).count(), 0)
    }

    const check = panel.getByRole('button', { name: '核对本次结果' })
    const blocked = panel.getByRole('alert').filter({ hasText: /暂时无法确认/ })
    async function uncertain(state) {
      pending = [share]
      mode = state
      const previous = submitted.length
      await click(page, '刷新队列')
      await click(top, '批准分享')
      await top.getByRole('textbox').fill('合成意见，仅在表单中填写')
      const start = Date.now()
      await click(top, '确认批准')
      if (state === 'leave') {
        // 工作台内部跳转触发组件卸载，不触发整页刷新，不能让迟到的批准回执改写新页面。
        await page.getByRole('link', { name: '处理文件访问申请' }).click()
        await page.getByRole('heading', { name: '审批工作台' }).waitFor()
        release()
        await page.getByRole('link', { name: '处理分享与密级审批' }).click()
      }
      await blocked.waitFor({ timeout: state === 'timeout' ? 22500 : 7000 })
      if (state === 'timeout') {
        assert.ok(Date.now() - start >= 14500)
        release()
      }
      await check.waitFor()
      assert.equal(submitted.length, previous + 1)
      assert.equal(await panel.getByText(/已批准分享/).count(), 0)
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
      const saved = await page.evaluate(() => JSON.stringify(sessionStorage))
      assert.ok(saved.includes(share.id))
      for (const detail of ['合成意见', share.fileName, share.reason, share.invitees[0].name]) assert.ok(!saved.includes(detail))
    }

    async function lookup(result, message) {
      decision = result
      const previous = submitted.length
      const reads = lookups.length
      await check.click()
      await panel.getByText(message).waitFor()
      assert.equal(lookups.length, reads + 1)
      assert.deepEqual(lookups.at(-1), [['scope', 'DECIDED'], ['reviewId', share.id], ['page', '1'], ['size', '1']])
      assert.equal(submitted.length, previous)
    }

    // 不可信 POST 回执后，同一行仍然可见但不得重批。核对失败、换版记录、手动刷新均不能解锁。
    await uncertain('mismatch')
    await click(page, '刷新队列')
    await top.getByText('审批结果待核对。').waitFor()
    assert.equal(await top.getByRole('button', { name: '批准分享' }).count(), 0)
    await lookup({ ...approved, versionId: id(77) }, /暂时无法核对/)
    assert.equal(await top.getByRole('button', { name: '重新确认' }).count(), 0)
    await lookup('outage', /暂时无法核对/)
    pending = [{ ...share, versionId: id(77) }]
    await lookup(null, /暂未查到你的审批记录/)
    await top.getByText('审批结果待核对。').waitFor()
    assert.equal(await top.getByRole('button', { name: '重新确认' }).count(), 0)
    pending = [share]
    await click(page, '刷新队列')
    const beforeReopen = submitted.length
    await click(top, '重新确认')
    await click(top, '批准分享')
    assert.equal(await top.getByRole('textbox').inputValue(), '')
    assert.equal(submitted.length, beforeReopen)
    await click(top, '取消')

    // 队列为空、刷新页面后仍能只读核对。空回执不推断处理人，已有驳回也不误报批准。
    await uncertain('lost')
    pendingUnavailable = true
    await page.reload()
    await blocked.waitFor()
    await panel.getByText(/暂时无法读取待审申请/).waitFor()
    pendingUnavailable = false
    await lookup(null, /暂未查到你的审批记录/)
    assert.equal(await panel.getByText(/其他负责人|他人处理|已批准/).count(), 0)
    assert.equal(await panel.getByRole('button', { name: '重新确认' }).count(), 0)
    await lookup({ ...share, status: 'REJECTED', comment: '合成驳回意见', decidedAt: now }, /你的审批记录显示，机密分享申请已驳回/)
    assert.equal(await check.count(), 0)
    for (const state of ['timeout', 'leave']) {
      await uncertain(state)
      await lookup(approved, /你的审批记录显示，机密分享申请已批准/)
      assert.equal(await check.count(), 0)
      assert.equal(await page.evaluate(id => JSON.stringify(sessionStorage).includes(id), share.id), false)
    }
    pending = [{ ...share, invitees: [reviewer] }]
    await click(page, '刷新队列')
    await panel.getByText(/审批范围已变化/).waitFor()
    assert.equal(await panel.getByRole('article').count(), 0)
    await page.goto(origin + '/audit/overview?view=alerts')
    await click(page, '查看记录')
    await page.getByText(/同一账号在 1 分钟内触发了 4 次下载/).waitFor()
    assert.equal(await page.getByText(/无法确认对方是否保存/).count(), 1)
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
    assert.equal(unexpected, 0)
  } finally { await context.close() }
}

const browser = await firefox.launch()
try {
  for (const width of [1280, 320]) await inspect(browser, width)
  console.log('负责人审批范围与回执核对通过')
  console.log('审批结果待核对与超时恢复通过')
} finally { await browser.close() }
