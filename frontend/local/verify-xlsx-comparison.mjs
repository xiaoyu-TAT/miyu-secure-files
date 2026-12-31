/**
 * 用编译后的工作台与合成 XLSX 核对差异。全部路由在本机拦截，不接触真实文件和账号。
 * 验证版本下载次序与失败后的界面状态，服务端实际鉴权和审计由后端测试覆盖。
 */
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { resolve, basename, extname } from 'node:path'
import { fileURLToPath } from 'node:url'
import { baseline, headers, kind, revision, workbook } from './xlsx-fixtures.mjs'

const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR ?? '.', 'package.json'))('playwright')
const origin = 'https://xlsx-comparison.test'
const owner = { id: 'owner', name: '合成保管员' }
const binaries = { v1: await workbook(baseline), v2: await workbook(revision, true) }
const history = [1, 2, 3].map(number => ({
  number, id: 'v' + number, current: number === 3, sizeBytes: number === 3 ? 2097153 : binaries['v' + number].length,
  integrityStatus: 'VERIFIED', createdAt: '2026-12-01T08:00:00Z', uploadedBy: owner,
}))
const requests = [], errors = []
let refused, delay, release, checking=false
const browser = await firefox.launch()
try {
  const page = await browser.newPage({ locale: 'zh-CN', reducedMotion: 'reduce' })
  page.setDefaultTimeout(6000)
  page.on('pageerror', error => errors.push(error.message))
  page.on('download', () => errors.push('核对时意外另存原件'))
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
    if (path === '/me') return json({ ...owner, roleCodes: ['EMPLOYEE'], roleNames: ['员工'], permissions: ['MANAGE_FILES'], menus: ['FILES'] })
    if (path === '/file-capabilities') return json({ approvalDefaultDays: 7 })
    if (path === '/dashboard') return json({ asOf: new Date().toISOString(), availableRequests: 0, pendingReviews: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
    if (path === '/files/sheet' || path === '/files/next') return json({
      id: path.split('/').pop(), name: path === '/files/sheet' ? '合成对账单.xlsx' : '其他文件.txt',
      owner, versionNumber: 3, currentVersionId: 'v3', permissions: checking ? ['VIEW', 'DOWNLOAD', 'MANAGE_ACL'] : ['VIEW', 'DOWNLOAD'], securityLevel: 'INTERNAL', sizeBytes: 200,
    })
    if (path === '/files/sheet/versions') return json(history)
    if (checking && path==='/files/sheet/acl') return json([])
    if (checking && path==='/files/sheet/integrity-checks' && route.request().method()==='POST'
      && url.searchParams.get('versionId')==='v2') {
      history[1].integrityStatus='FAILED'
      return json({id:'checked',fileId:'sheet',versionId:'v2',status:'FAILED',attempts:1,
        finishedAt:'2026-12-13T01:00:00Z'},202)
    }
    const version = /^\/files\/sheet\/versions\/(v[12])\/download$/.exec(path)?.[1]
    if (version) {
      requests.push(version)
      if (version === refused) return json({ code: 'ACL_REVOKED', message: '授权已撤销' }, 403)
      if (version === 'v2' && delay) await delay
      return route.fulfill({ body: binaries[version], contentType: kind + '.sheet' })
    }
    errors.push(path)
    return json({}, 404)
  })

  const button = name => page.getByRole('button', { name, exact: true })
  const start = () => button('开始核对').click()
  const changes = page.getByRole('list', { name: '表格差异' })
  const base = page.getByLabel('基准版本'), target = page.getByLabel('对照版本')
  const selectPair = async () => {
    await button('查看版本').click()
    await base.selectOption('v1')
    await target.selectOption('v2')
  }
  await page.goto(origin + '/files/sheet')
  await button('查看版本').click()
  await start()
  await page.getByText('核对时每版文件不能超过 2 MiB。').waitFor()
  assert.deepEqual(requests, [])
  await target.selectOption('v2')
  assert.equal(await button('开始核对').isDisabled(), true)
  await base.selectOption('v1')
  await start()
  await page.getByText('新增 1 · 删除 1 · 改动 1 · 未变 1').waitFor()
  assert.deepEqual(requests.splice(0), ['v1', 'v2'])
  const text = (await changes.innerText()).replace(/\s+/g, '')
  assert.match(text, /删除·003/)
  assert.match(text, /新增·004/)
  assert.match(text, /改动·002数量原值30新值29备注原值待核对新值已核对/)
  assert.doesNotMatch(text, /001/)
  await page.setViewportSize({ width: 375, height: 820 })
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
  await target.selectOption('v3')
  assert.equal(await changes.count(), 0)
  await target.selectOption('v2')
  await page.setViewportSize({ width: 1240, height: 880 })

  // 数值相同、顺序不同应保留相同结论。拒绝错列、重复和缺失编号，异常时前一次结果也不保留。
  binaries.v2 = await workbook([headers, ...baseline.slice(1).reverse()], true)
  await start()
  await page.getByText('两版记录一致。').waitFor()
  for (const [rows, prompt] of [
    [[headers, ['01'], ['01']], '第 3 行的业务编号重复'],
    [[headers, [null, 5]], '第 2 行的业务编号为空'],
    [[['编号', '数量']], '首行缺少'],
    [[['业务编号', '数量', '数量']], '首行列名不能留空或重复'],
    [[['业务编号', '重量', '备注']], '两版列名不一致'],
    [[headers, ['01', '=1']], '暂不支持公式'],
    [[headers, ['01', 1, '字'.repeat(4097)]], '单元格内容过长'],
    [[['业务编号', ...Array.from({ length: 64 }, (_, i) => '字段' + i)]], '单版文件限'],
    [[headers, ...Array(2001).fill([])], '单版文件限'],
  ]) {
    binaries.v2 = await workbook(rows)
    await start()
    await page.getByRole('alert').filter({ hasText: prompt }).waitFor()
    assert.equal(await changes.count(), 0)
    assert.equal(await page.getByText('两版记录一致。').count(), 0)
  }
  binaries.v2 = await workbook([headers, ...Array.from({ length: 12 }, (_, i) => ['A' + i])])
  await start()
  await button('下一页').click()
  await changes.getByText('新增 · A11').waitFor()
  await button('清除结果').click()
  assert.equal(await changes.count(), 0)

  // 第一版被拒绝则没有第二次交付。第二版被拒绝时同样不能显示先前已成功核对的内容。
  binaries.v2 = await workbook(revision)
  for (const version of ['v1', 'v2']) {
    await start()
    await changes.waitFor()
    requests.length = 0
    refused = version
    const denial = page.waitForResponse(response => response.status() === 403
      && response.url().endsWith('/versions/' + version + '/download'))
    await start()
    await denial
    await page.getByText('版本或权限已变化，本次核对已停止。').waitFor()
    assert.deepEqual(requests.splice(0), version === 'v1' ? ['v1'] : ['v1', 'v2'])
    assert.equal(await changes.count(), 0)
    refused = undefined
    await selectPair()
  }
  await start()
  await changes.waitFor()
  await button('收起版本').click()
  await selectPair()
  assert.equal(await changes.count(), 0)
  // 取消操作应立即恢复可用状态，即使第二份原件尚未返回，旧任务也不能覆盖后续选择。
  delay = new Promise(done => { release = done })
  const pending = page.waitForRequest('**/versions/v2/download')
  await start()
  await pending
  await button('取消核对').click()
  assert.equal(await button('开始核对').isEnabled(), true)
  release()
  await page.waitForLoadState('networkidle')
  assert.equal(await changes.count(), 0)
  delay = new Promise(done => { release = done })
  const second = page.waitForRequest('**/versions/v2/download')
  await start()
  await second
  await page.evaluate(() => { history.pushState({}, '', '/files/next'); dispatchEvent(new PopStateEvent('popstate')) })
  await page.getByRole('heading', { name: '其他文件.txt' }).waitFor()
  release()
  await page.waitForLoadState('networkidle')
  assert.equal(await page.getByText('核对两版表格').count(), 0)
  assert.equal(await changes.count(), 0)
  // 三版中一版在核对完成后被隔离。仍有两版可选，旧结果和失效的选择也必须清空。
  checking = true
  await page.goto(origin+'/files/sheet')
  await selectPair()
  requests.length=0
  await start()
  await changes.waitFor()
  assert.deepEqual(requests.splice(0),['v1','v2'])
  await button('复查版本 2').click()
  // 结果段还会显示实测时间。必须等历史版本的复查结果，不能误命中整页提示。
  await page.locator('#version-list .historical p[role="status"]').filter({ hasText: /^本次复查未通过/ }).waitFor()
  await changes.waitFor({state:'detached'})
  assert.equal(await base.inputValue(),'v1')
  assert.equal(await target.inputValue(),'v3')
  assert.equal(await button('下载版本 2').count(),0)
  assert.equal(await target.locator('option[value="v2"]').count(),0)
  assert.deepEqual(requests,[])
  assert.deepEqual(errors, [])
  console.log('Firefox 表格核对通过。已核对两次下载顺序、拒绝与清理、行列重排、差异明细、格式限制、分页和窄屏。')
} finally {
  release?.()
  await browser.close()
}
