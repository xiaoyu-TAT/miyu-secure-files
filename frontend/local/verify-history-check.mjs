/**
 * 本地编译产物与合成任务回执的 Firefox 回归。所有请求均由内存路由接管。
 * 验证历史复检的目标、回执和权限展示。真实摘要、数据库事务和交付权限由后端验收。
 */
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { resolve, basename, extname } from 'node:path'
import { fileURLToPath } from 'node:url'

const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR ?? '.', 'package.json'))('playwright')
const origin = 'https://history-check.test'
const owner = { id: 'owner', name: '合成保管员' }
const member = { id: 'member', name: '合成读者' }
const createdAt = '2026-12-01T08:00:00Z'
const versions = [2, 1].map(number => ({
  number, id: '00000000-0000-4000-8000-00000000000' + number, current: number === 2,
  createdAt, uploadedBy: owner, sizeBytes: 64, sha256: String(number).repeat(64),
  integrityStatus: number === 2 ? 'VERIFIED' : 'FAILED',
}))
const [current, history] = versions
const historyTask = {
  id: '00000000-0000-4000-8000-000000000003', fileId: 'report', versionId: history.id,
  attempts: 0, status: 'PENDING', expectedSha256: history.sha256, actualSha256: null,
}
const errors = [], posts = [], queries = []
let managing = true, loads = 0, currentPost = 0
// 详情没有有效复查时间时，保存时的 VERIFIED 不能被当作独立复查。任务失败也不覆盖上次结论。
let latestCheckId = 'legacy', lastCheckedAt = createdAt
const currentTasks = {
  legacy: { status: 'VERIFIED', finishedAt: createdAt },
  missing: { status: 'UNAVAILABLE', reasonCode: 'FILE_CONTENT_MISSING' },
  unreadable: { status: 'UNAVAILABLE', reasonCode: 'FILE_CONTENT_UNREADABLE' },
  timeout: { status: 'UNAVAILABLE', reasonCode: 'CHECK_TIMED_OUT' },
  trashed: { status: 'SUPERSEDED', reasonCode: 'FILE_TRASHED' },
}
const browser = await firefox.launch()
try {
  const page = await browser.newPage({ locale: 'zh-CN', reducedMotion: 'reduce' })
  page.setDefaultTimeout(8000)
  page.on('pageerror', error => errors.push(error.message))
  page.on('download', () => errors.push('复检时意外触发原件下载'))
  await page.route('**/*', async route => {
    const url = new URL(route.request().url())
    if (url.origin !== origin) { errors.push('出现站外请求'); return route.abort() }
    if (!url.pathname.startsWith('/api/v1/')) {
      const name = url.pathname.startsWith('/assets/') ? 'assets/' + basename(url.pathname) : 'index.html'
      return route.fulfill({ body: await readFile(resolve(dist, name)), headers: {
        'Content-Security-Policy': "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; object-src 'none'",
      }, contentType: { '.html':'text/html', '.js':'application/javascript', '.css':'text/css',
        '.webp':'image/webp', '.svg':'image/svg+xml' }[extname(name)] })
    }
    const path = url.pathname.slice('/api/v1'.length)
    const json = (body, status = 200) => route.fulfill({ json: body, status })
    if (path === '/auth/refresh') return json({ accessToken: 'fixture', mustChangePassword: false })
    if (path === '/me') return json({ ...(managing ? owner : member), roleCodes: ['EMPLOYEE'], roleNames: ['员工'],
      permissions: ['MANAGE_FILES', 'UPLOAD_FILES'], menus: ['FILES'] })
    if (path === '/file-capabilities') return json({ approvalDefaultDays: 7 })
    if (path === '/dashboard') return json({ asOf: createdAt, availableRequests: 0, pendingReviews: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
    if (path === '/files/report') return json({
      id: 'report', name: '合成复检.txt', owner, versionNumber: 2, currentVersionId: current.id, encrypted: true,
      permissions: managing ? ['VIEW', 'DOWNLOAD', 'MANAGE_ACL', 'EDIT'] : ['VIEW', 'DOWNLOAD'],
      securityLevel: 'INTERNAL', sizeBytes: 64, integrityStatus: current.integrityStatus, sha256: current.sha256,
      latestCheckId: managing ? latestCheckId : null, lastCheckedAt,
    })
    if (path === '/files/report/acl' && managing) return json([])
    if (path === '/files/report/versions/'+current.id+'/download') {
      current.integrityStatus='FAILED'
      lastCheckedAt='2026-12-08T08:00:00Z'
      return json({code:'FILE_INTEGRITY_FAILED',message:'当前版原件未通过检查。'},503)
    }
    if (path === '/files/report/versions' && route.request().method() === 'GET') { loads++; return json(versions) }
    if (path === '/files/report/integrity-checks' && managing && route.request().method() === 'POST') {
      posts.push([...url.searchParams])
      if (!url.searchParams.has('versionId')) {
        // 在版本面板不收起的情况下，先模拟修复后复查通过，再复现损坏以及再次恢复。
        current.integrityStatus = ++currentPost === 2 ? 'FAILED' : 'VERIFIED'
        lastCheckedAt = '2026-12-0' + (3 + currentPost) + 'T08:00:00Z'
        latestCheckId=null
        return json({id:'new-'+currentPost, fileId:'report', versionId:current.id, attempts:1,
          status:current.integrityStatus, expectedSha256:current.sha256, actualSha256:null, finishedAt:lastCheckedAt},202)
      }
      return json(historyTask, 202)
    }
    if (path.startsWith('/integrity-checks/') && managing && route.request().method() === 'GET') {
      queries.push(path)
      const id = path.split('/').at(-1)
      if (currentTasks[id]) return json({
        id, fileId: 'report', versionId: current.id, attempts: 1,
        expectedSha256: current.sha256, actualSha256: null, finishedAt: '2026-12-02T08:00:00Z', ...currentTasks[id],
      })
      if (path === '/integrity-checks/' + historyTask.id) {
        history.integrityStatus = 'VERIFIED'
        return json({ ...historyTask, status: 'VERIFIED', attempts: 1, actualSha256: history.sha256, finishedAt: createdAt })
      }
    }
    errors.push(path)
    return json({}, 404)
  })

  const button = name => page.getByRole('button', { name, exact: true })
  await page.goto(origin + '/files/report')
  const currentPanel = page.getByRole('region', { name: '文件信息' })
  const checkState = currentPanel.locator('.check-state')
  const verified = '上次复查时，文件与保存时一致'
  await checkState.getByText(verified).waitFor()
  assert.equal(await checkState.locator('time').getAttribute('datetime'), createdAt)
  assert.doesNotMatch(await currentPanel.innerText(), /SHA-256|00000000-0000|加密保存/)
  await currentPanel.locator('.protection summary').click()
  await currentPanel.getByText('这次复查没有可用的实测校验值。').waitFor()
  assert.equal(await currentPanel.getByText(current.sha256, { exact: true }).isVisible(), true)
  assert.equal(await currentPanel.getByText('实测 SHA-256').count(), 0)
  await button('查看版本').click()
  const historyPanel = page.locator('#version-list .historical').filter({ has: button('复查版本 1') })
  await button('复查版本 1').waitFor()
  await historyPanel.getByText(/暂时不能预览或下载这个版本/).waitFor()
  assert.doesNotMatch(await historyPanel.innerText(), /SHA-256|00000000-0000/)
  assert.equal(await button('复查版本 2').count(), 0)
  assert.equal(await button('用版本 1 创建新版').count(), 0)
  assert.equal(await button('下载版本 1').count(), 0)
  await button('复查版本 1').click()
  await historyPanel.getByText('已提交复查，正在等待结果…').waitFor()
  assert.equal(await button('复查版本 1').isDisabled(), true)
  assert.equal(await button('复查当前版本').isEnabled(), true)
  await button('用版本 1 创建新版').waitFor()
  await button('下载版本 1').waitFor()
  await historyPanel.getByText(/本次复查时，文件与保存时一致/).waitFor()
  assert.equal(await historyPanel.locator('p[role="status"] time').getAttribute('datetime'), createdAt)
  await historyPanel.getByText('技术详情 · 版本 1').click()
  assert.equal(await historyPanel.getByText('实测 SHA-256').isVisible(), true)
  assert.equal(await historyPanel.getByText(history.sha256, { exact: true }).count(), 2)
  assert.equal(await historyPanel.getByText(history.id, { exact: true }).isVisible(), true)
  assert.equal(await historyPanel.getByText(historyTask.id, { exact: true }).isVisible(), true)
  assert.equal(await currentPanel.getByText('实测 SHA-256').count(), 0)
  assert.equal(await currentPanel.getByText(current.id, { exact: true }).count(), 1)
  assert.equal(loads, 2)
  assert.deepEqual(posts, [[['versionId', history.id]]])
  assert.deepEqual(queries, ['/integrity-checks/legacy', '/integrity-checks/' + historyTask.id])
  await page.setViewportSize({ width: 320, height: 740 })
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), true)
  await button('用版本 1 创建新版').click()
  const restore = page.getByText('将版本 1 的内容恢复为新版本')
  assert(await restore.evaluate(el => el === document.activeElement))
  await page.getByText(/旧分享不能再领取/).waitFor()
  assert(await button('确认恢复为新版本').isDisabled())
  await button('取消').click()
  assert(await button('用版本 1 创建新版').evaluate(el => el === document.activeElement))

  // 阅读与下载资格均不能自动获得复检或恢复资格。重新加载后不应再查管理者的任务。
  managing = false
  await page.reload()
  await button('查看版本').click()
  await button('下载版本 1').waitFor()
  for (const name of ['复查当前版本', '复查版本 1', '用版本 1 创建新版']) assert.equal(await button(name).count(), 0)
  await page.getByText('技术详情 · 版本 1').click()
  assert(await page.getByText(history.sha256, { exact: true }).isVisible())
  assert.equal(await page.getByText(historyTask.id, { exact: true }).count(), 0)
  assert.equal(queries.length, 2)
  assert.equal(posts.length, 1)

  managing = true
  latestCheckId = lastCheckedAt = null
  await page.reload()
  await checkState.getByText('文件已保存，尚未复查').waitFor()
  assert.equal(await checkState.locator('time').count(), 0)
  assert.equal(queries.length, 2)

  // 旧结论与本次未完成的原因并排核对。详情永远不把本次未测得的值替换成保存时的值。
  lastCheckedAt = createdAt
  for (const [id, message] of [['missing', '这次复查找不到原件'], ['unreadable', '这次复查未能读取原件'],
    ['timeout', '这次复查等待超时'], ['trashed', '文件移入回收站时，之前的复查已停止']]) {
    latestCheckId = id
    await page.reload()
    await currentPanel.getByText(message).waitFor()
    await checkState.getByText(verified).waitFor()
    assert.equal(await checkState.locator('time').getAttribute('datetime'), createdAt)
    assert.equal(await button('复查当前版本').isEnabled(), true)
    await currentPanel.locator('.protection summary').click()
    await currentPanel.getByText(currentTasks[id].reasonCode, { exact: true }).waitFor()
    assert.equal(await currentPanel.getByText('实测 SHA-256').count(), 0)
    assert.equal(queries.at(-1), '/integrity-checks/' + id)
  }
  current.integrityStatus = 'FAILED'
  lastCheckedAt = '2026-12-03T08:00:00Z'
  latestCheckId = 'legacy'
  await page.reload()
  await currentPanel.locator('.protection summary').click()
  await currentPanel.getByText('这次复查没有可用的实测校验值。').waitFor()
  await checkState.getByText('文件检查未通过').waitFor()
  assert.equal(await checkState.getByText(verified).count(), 0)
  assert.equal(await button('下载文件').count(), 0)
  assert.equal(posts.length, 1)
  // 当前版与已经展开的同版记录应同步。历史版的可取件状态始终不受这三次复查影响。
  await button('查看版本').click()
  await button('下载版本 1').waitFor()
  assert.equal(await button('下载版本 2').count(),0)
  for (const pass of [true,false,true]) {
    await button('复查当前版本').click()
    await checkState.getByText(pass?verified:'文件检查未通过').waitFor()
    await button('下载版本 2').waitFor({state:pass?'visible':'detached'})
    assert.equal(await button('下载文件').count(),pass?1:0)
    await button('下载版本 1').waitFor()
    assert.equal(await button('复查版本 2').count(),0)
  }
  assert.deepEqual(posts, [[['versionId',history.id]],[],[],[]])
  // 从版本列表读取当前版首次触发隔离时，标题区也必须停止交付。
  await button('下载版本 2').click()
  await currentPanel.getByText('文件检查未通过',{exact:true}).waitFor()
  assert.equal(await button('下载文件').count(),0)
  await button('查看版本').click()
  await button('下载版本 1').waitFor()
  assert.equal(await button('下载版本 2').count(),0)
  assert.deepEqual(errors, [])
} finally {
  await browser.close()
}
console.log('历史版本复检通过')
