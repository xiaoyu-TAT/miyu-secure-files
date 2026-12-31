/**
 * Firefox 只加载本机构建产物和合成回执，核对审计员在同一文件的多个审批单之间如何定位、返回。
 * 这里只验证页面请求与展示。数据库中的同名冲突、审批编号归属和权限另由后端集成测试验证。
 */
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { basename, extname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR ?? '.', 'package.json'))('playwright')
const origin = 'https://audit-reviews.test'
const uid = n => '10000000-0000-4000-8000-' + String(n).padStart(12, '0')
const review = uid(91)
const file = uid(9)
function event(n, action, fileReviewId, extra = {}) {
  return {
    id: uid(n), requestId: uid(n + 100), fileReviewId, action, outcome: 'SUCCESS',
    targetId: file, targetName: '合成报表.txt', actorName: '合成成员', knowledgeSources: [],
    occurredAt: '2026-12-01T00:00:00Z', reasonCode: null, ...extra,
  }
}
const events = [
  event(1, 'SHARE_REVIEW_APPROVED', review, { shareId: uid(71) }),
  event(2, 'FILE_REVIEW_DECIDED', review, { outcome: 'DENIED', reasonCode: 'SELF_APPROVAL_FORBIDDEN' }),
  event(3, 'SHARE_REVIEW_SUBMITTED', review),
  event(4, 'LEVEL_REVIEW_REJECTED', uid(92)),
  event(5, 'FILE_REVIEW_CLOSED', uid(93), { reasonCode: 'LEVEL_RAISED' }),
  event(6, 'SHARE_REVIEW_EXPIRED', uid(94), { reasonCode: 'SHARE_EXPIRED' }),
  event(7, 'DOWNLOAD_ALERT', null, { alertId: uid(72), reasonCode: 'SENSITIVE_DOWNLOAD_VOLUME' }),
  event(8, 'FILE_ARCHIVED', null, { actorName: null }),
  event(9, 'FILE_LEVEL_ADVICE', null, { classificationStatus: 'UNAVAILABLE', reasonCode: 'UNAVAILABLE' }),
  event(11, 'FILE_AI_APPROVED', null, { aiReviewId: uid(95) }),
  event(12, 'FILE_SEARCH_CONTEXT', null, { aiReviewId: uid(95), reasonCode: 'CONTEXT_PERMITTED' }),
  event(13, 'FILE_DESTRUCTION_REQUEST', null, { destructionReviewId: uid(96) }),
  event(14, 'FILE_DESTRUCTION_APPROVE', null, { destructionReviewId: uid(96) }),
  event(10, 'ACCESS_REQUEST_APPROVED', null, { accessRequestId: uid(73) }),
]

/** 浏览器只允许读取打包文件和列出的回执。不得用审批编号去拉取正文或审批表单。 */
async function prepare(browser, width) {
  const context = await browser.newContext({ viewport: { width, height: 820 }, serviceWorkers: 'block',
    reducedMotion: 'reduce', locale: 'zh-CN' })
  const page = await context.newPage()
  page.setDefaultTimeout(8500)
  const seen = []
  let errors = 0
  page.on('pageerror', () => errors++)
  await context.route('**/*', async route => {
    const request = route.request()
    const { pathname, searchParams: query, origin: source } = new URL(request.url())
    if (source !== origin) { errors++; return route.abort() }
    if (pathname === '/api/v1/auth/refresh') {
      return route.fulfill({ json: { accessToken: 'fixture', mustChangePassword: false } })
    }
    if (!pathname.startsWith('/api/v1/')) {
      const path = pathname.startsWith('/assets/') ? 'assets/' + basename(pathname) : 'index.html'
      const type = { '.html': 'text/html', '.css': 'text/css', '.js': 'application/javascript',
        '.svg': 'image/svg+xml', '.webp': 'image/webp' }[extname(path)]
      return route.fulfill({ body: await readFile(resolve(dist, path)), contentType: type })
    }
    if (request.method() !== 'GET') { errors++; return route.abort() }
    if (pathname === '/api/v1/me') return route.fulfill({ json: { id: uid(70), name: '合成审计员',
      roleCodes: ['AUDITOR'], roleNames: ['审计员'], permissions: ['VIEW_AUDIT'], menus: ['AUDIT_EVENTS', 'AUDIT_DENIED'] } })
    if (pathname !== '/api/v1/audit-events') { errors++; return route.abort() }
    seen.push(query)
    const q = query.get('q')
    const entries = events.filter(item => (!q || [item.fileReviewId,item.aiReviewId,item.destructionReviewId].includes(q) || item.targetName === q) &&
      (!query.has('action') || item.action === query.get('action')) &&
      (!query.has('outcome') || item.outcome === query.get('outcome')))
    return route.fulfill({ json: { items: entries, page: 1, size: 50, total: entries.length } })
  })
  return { page, context, seen, checks: () => assert.equal(errors, 0) }
}

async function verify(ui) {
  const { page, seen } = ui
  const records = page.locator('.audit-table tbody tr')
  const row = n => page.locator('#trace-' + uid(n))
  const button = name => page.getByRole('button', { name, exact: true })
  const keyword = page.getByLabel('检索审计记录')
  await page.goto(origin + '/auditor')
  await row(10).locator('summary').waitFor()
  for (const label of ['批准分享机密文件', '驳回降低密级申请', '文件密级已提高',
    '审批前已到分享截止时间，未发出邀请', '短时间内多次下载机密或高度机密文件', '到期归档文件', '建议不可用']) {
    await page.locator('.audit-table').getByText(label, { exact: true }).waitFor()
  }
  await records.filter({ hasText: '到期归档文件' }).locator('.actor').filter({ hasText: '系统自动处理' }).waitFor()
  assert.equal(await page.getByText('原因见追踪详情').count(), 0)
  assert.equal(await button('导出 CSV').count(), 0)
  assert.equal(await row(10).getByText('文件审批编号').count(), 0)

  // 展开批准记录后可区分审批编号、已发分享编号及单次请求编号。编辑中的搜索词返回后仍可继续使用。
  await row(1).locator('summary').click()
  for (const [tag, id] of [['文件审批编号', review], ['分享编号', uid(71)], ['请求编号', uid(101)]]) {
    const pair = row(1).locator('.audit-details > div').filter({ has: page.getByText(tag, { exact: true }) })
    assert.equal(await pair.locator('dd').textContent(), id)
  }
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth))
  await keyword.fill('未提交的草稿')
  await button('查看本单审批记录').click()
  await row(3).locator('summary').waitFor()
  assert.equal(seen.at(-1).get('q'), review)
  assert.equal(seen.at(-1).get('outcome'), null)
  assert.equal(await records.count(), 3)
  assert(!page.url().includes(review))
  assert(!page.url().includes(encodeURIComponent('未提交的草稿')))
  await button('返回原查询').click()
  await row(10).locator('summary').waitFor()
  assert.equal(seen.at(-1).get('q'), '')
  assert.equal(await keyword.inputValue(), '未提交的草稿')
  assert.equal(await row(1).evaluate(element => element.open), true)
  // 云处理和处置使用两类单号，关联查询不得跳转到保存理由的业务表单或正文。
  for (const [n, next, id, label, action] of [
    [11,12,uid(95),'云端处理申请编号','查看云端处理记录'],
    [13,14,uid(96),'销毁申请编号','查看销毁记录'],
  ]) {
    await row(n).locator('summary').click()
    await row(n).getByText(label, { exact: true }).waitFor()
    await button(action).first().click()
    await row(next).locator('summary').waitFor()
    await button('返回原查询').waitFor()
    assert.equal(seen.at(-1).get('q'), id)
    assert.equal(await records.count(), 2)
    assert(!page.url().includes(id))
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1))
    await button('返回原查询').click()
    await row(10).locator('summary').waitFor()
    assert.equal(await keyword.inputValue(), '未提交的草稿')
  }
  await keyword.fill(review)
  await button('检索').click()
  await row(3).locator('summary').waitFor()
  assert.equal(await records.count(), 3)
  assert.equal(seen.at(-1).get('q'), review)
  assert(!page.url().includes(review))

  // 拒绝事件页的单据联查保留拒绝条件，不能无提示地扩大检索结果范围。
  await page.goto(origin + '/audit/denied')
  await row(2).locator('summary').click()
  await page.getByText('申请人和收件人不能审批本单', { exact: true }).waitFor()
  await button('查看本单拒绝事件').click()
  await row(2).locator('summary').waitFor()
  assert.equal(seen.at(-1).get('outcome'), 'DENIED')
  assert.equal(seen.at(-1).get('q'), review)
  assert.equal(await records.count(), 1)
  assert(!page.url().includes(review))
  ui.checks()
}

const browser = await firefox.launch()
let width
try {
  for (width of [1280, 320]) {
    const ui = await prepare(browser, width)
    try { await verify(ui) }
    finally { await ui.context.close() }
  }
  console.log('审批编号与事件检索通过')
} catch (error) {
  const line = error.stack?.match(/verify-audit-reviews\.mjs:(\d+)/)?.[1] ?? '0'
  console.error('审批联查未通过', width, line, error.name)
  process.exitCode = 1
} finally { await browser.close() }
