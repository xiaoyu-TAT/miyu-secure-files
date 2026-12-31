/**
 * 五岗位的只读界面验收。拦截全部请求，只有本机编译产物与合成响应可以进入页面。
 * 默认不写截图。需要检查布局时将 MIYU_BROWSER_EVIDENCE_DIRECTORY 指向本地忽略目录。
 */
import { workspaceTotals } from './workspace-fixtures.mjs'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { mkdir } from 'node:fs/promises'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const output = process.env.MIYU_BROWSER_EVIDENCE_DIRECTORY
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const menus = [
  ['FILES', '文件工作台', 'MANAGE_FILES'], ['SHARES', '我的分享', 'MANAGE_FILES'],
  ['APPROVALS', '审批工作台', 'APPROVE_ACCESS'], ['AUDIT_OVERVIEW', '审计概览', 'VIEW_AUDIT'],
  ['AUDIT_EVENTS', '事件检索', 'VIEW_AUDIT'], ['AUDIT_DENIED', '拒绝事件', 'VIEW_AUDIT'],
  ['CAMPUS_KNOWLEDGE', '湖南工商大学知识库', 'USE_KNOWLEDGE'],
  ['ROLE_SETTINGS', '角色与权限', 'MANAGE_ROLES'],
].map(([code, name, permission]) => ({ code, name, permission }))
const permissions = [
  ['MANAGE_FILES', '文件与分享'], ['UPLOAD_FILES', '上传文件'], ['REQUEST_ACCESS', '提交访问申请'],
  ['APPROVE_ACCESS', '审批访问申请'], ['VIEW_AUDIT', '查阅审计'], ['USE_KNOWLEDGE', '使用知识库'],
  ['MANAGE_KNOWLEDGE', '管理知识库'], ['MANAGE_ROLES', '管理角色配置'],
].map(([code, name]) => ({ code, name }))

/** 用功能索引生成一组已授权菜单，同时保存这个岗位预期的默认落点，供后续导航断言比较。 */
function makeRole(code, name, keys, landing) {
  const enabled = keys.map(key => permissions[key].code)
  return { code, name, landing, editable: code !== 'SUPER_ADMIN', version: 1, permissions: enabled,
    menus: menus.filter(menu => enabled.includes(menu.permission)).map(menu => menu.code) }
}
const roles = [
  makeRole('EMPLOYEE', '教务资料员', [0,1,2,5], '文件工作台'),
  makeRole('COLLABORATOR', '商科任课教师', [0,1,2,5], '我的申请'),
  makeRole('ADMIN', '学院审批员', [0,1,2,3,4,5,6], '审批工作台'),
  makeRole('AUDITOR', '校务审计员', [4], '审计概览'),
  makeRole('SUPER_ADMIN', '校园平台管理员', [0,1,2,3,4,5,6,7], '角色与权限'),
]
const samples = ['跨班选课容量核对表.xlsx', '零售订单对账案例.pdf', '仓储盘点操作指引.txt', '秋季课程排期表.xlsx',
  '实训室开放安排.docx', '财务管理案例分析.pdf', '教学资料交接清单.docx', '物流成本核算底稿.xlsx']
const files = Array.from({ length: 52 }, (_, i) => ({
  id: 'file-' + i, name: samples[i % 8], owner: { id: i % 3 ? 'owner' : 'teacher', name: i % 3 ? roles[0].name : roles[1].name },
  permissions: i % 3 ? ['VIEW', 'DOWNLOAD', 'SHARE'] : ['VIEW'],
  securityLevel: ['PUBLIC','INTERNAL','CONFIDENTIAL','INTERNAL','RESTRICTED','INTERNAL','INTERNAL','CONFIDENTIAL'][i % 8],
  sizeBytes: 23300 + (i * 394567) % 2345760,
}))
const requests = Array.from({ length: 30 }, (_, i) => ({
  id: 'request-' + i, fileId: files[i].id, fileName: files[i].name, applicant: { id: 'teacher', name: roles[1].name },
  status: ['PENDING','APPROVED','REJECTED','APPROVED','APPROVED'][i % 5],
  coveredPermissions: [],
  proposedPermissions: i % 5 === 0 ? (i % 2 ? ['VIEW'] : ['VIEW','DOWNLOAD']) : [],
  grantedPermissions: [1,3,4].includes(i % 5) ? (i % 2 ? ['VIEW'] : ['VIEW','DOWNLOAD']) : [],
  grantStatus: i % 5 === 1 ? 'ACTIVE' : i % 5 > 2 ? 'EXPIRED' : null,
  reason: ['整理选课名单，准备下周课程。','核对课堂练习中的订单数据。','备课时需要引用操作步骤。'][i % 3],
  permissions: i % 2 ? ['VIEW'] : ['VIEW','DOWNLOAD'], createdAt: new Date(Date.UTC(2026,11,12,6-i,30)).toISOString(),
  expiresAt: i % 5 === 1 ? '2026-12-18T01:00:00Z' : null,
}))
const days = [91,75,120,183,119,182,147].map((success, index) => ({
  date: '2026-12-' + String(index+6).padStart(2,'0'), success, denied: [7,6,10,12,9,18,7][index], failure: index % 4,
}))
/** 先按条件过滤，再为模拟接口截取指定页。总量仍涵盖当前条件下的所有记录。 */
function paginate(values, query) {
  const page = Number(query.get('page')), size = Number(query.get('size'))
  return { items: values.slice((page-1)*size,page*size), page, size, total: values.length }
}

/** 一页对应一种合成身份。未传岗位时进入 HTTP 预览，其余页面走模拟登录后的 HTTPS 工作台。 */
class RolePage {
  constructor(page, role) {
    this.page = page
    this.role = role
    this.nav = page.getByRole('navigation', { name: '可用工作台' })
    this.errors = []
    this.menuCodes = role?.menus
    this.origin = (role ? 'https' : 'http') + '://roles.test'
  }
  /** 安装资源及接口拦截后打开入口。记录页面异常和未定义路径，场景结束时统一断言。 */
  async start() {
    const { role, page } = this
    page.setDefaultTimeout(6500)
    page.on('pageerror', error => this.errors.push(error.message))
    await page.route('**/*', async route => {
      const request = route.request()
      const { origin, pathname, searchParams } = new URL(request.url())
      const reject = () => { this.errors.push(pathname); return route.abort() }
      if (origin !== this.origin) return reject()
      if (request.isNavigationRequest()) return route.fulfill({ path: resolve(dist, 'index.html') })
      if (/^\/assets\/[\w.-]+$/.test(pathname)) return route.fulfill({ path: resolve(dist, '.' + pathname) })
      const send = json => route.fulfill({ json })
      if (!role) return pathname === '/actuator/health' ? send({ status: 'UP' }) : reject()
      const path = pathname.replace(/^\/api\/v1/, '')
      const can = code => this.menuCodes.includes(code)
      if (path === '/auth/refresh') return send({ accessToken: 'synthetic', mustChangePassword: false })
      if (request.method() !== 'GET') return reject()
      if (path === '/workspace/request-notices') return send({ items: [], page: 1, size: 5, total: 0 })
      if (path === '/dashboard') return send({ asOf: new Date().toISOString(), availableRequests: 0, pendingReviews: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
      if (path === '/me') return send({ id: role.code === 'COLLABORATOR' ? 'teacher' : 'owner', name: role.name,
        email: 'sample@example.test', roleCodes: [role.code], roleNames: [role.name], menus: this.menuCodes, permissions: role.permissions })
      if (path === '/knowledge-bases') return send([{ id:'hutb-public', name:'湖南工商大学知识库', canRead:true,
        manage:role.permissions.includes('MANAGE_KNOWLEDGE') }])
      if (path === '/directory/users') return send([])
      if (path === '/file-capabilities') return send({ approvalDefaultDays: 7, allowedExtensions: ['pdf'], attachmentOnlyExtensions: [] })
      if (path === '/role-policies' && can('ROLE_SETTINGS')) return send({ roles, permissions, menus })
      if (path === '/workspace/summary') {
        const scope = searchParams.get('scope')
        if (!can(scope === 'REVIEW' ? 'APPROVALS' : 'FILES')) return reject()
        return send(workspaceTotals(scope, scope === 'FILES' ? files : requests))
      }
      if (path === '/files' && can('FILES')) {
        const level = searchParams.get('securityLevel')
        return send(paginate(files.filter(item => !level || item.securityLevel === level), searchParams))
      }
      if (path === '/access-requests' && can(searchParams.get('scope') === 'REVIEW' ? 'APPROVALS' : 'FILES')) {
        const state = searchParams.get('status')
        const applicant = role.code === 'COLLABORATOR' ? 'teacher' : 'owner'
        const rows = searchParams.get('scope') === 'REVIEW' ? requests
          : requests.map(row => ({ ...row, applicant: { id: applicant, name: role.name } }))
        return send(paginate(rows.filter(item => !state || item.status === state), searchParams))
      }
      if (path.startsWith('/security-alerts') && can('AUDIT_OVERVIEW')) {
        const alert = { id: 'a0000001-0000-4000-9000-000000000004', fileId: '合成文件', versionId: '合成版本',
          status: 'OPEN', title: '合成存储故障', description: '请核对存储', risk: 'HIGH', occurrences: 2, revision: 2,
          latestAt:'2026-12-12T02:30:00Z', occurredAt:'2026-12-12T01:20:00Z' }
        return send(path === '/security-alerts' ? paginate([alert], searchParams) : alert)
      }
      if (path === '/audit-summary' && can('AUDIT_OVERVIEW')) return send({ days, from: days[0].date,
        through: days.at(-1).date, timeZone:'Asia/Shanghai', todayOperations:156, activeActors:5, blockedOperations:7 })
      if (path === '/audit-events' && can('AUDIT_EVENTS')) {
        this.lastAudit = searchParams
        return send(paginate([],searchParams))
      }
      return reject()
    })
    await page.goto(this.origin + (role ? '/' : '/employee'))
  }
  /** 调整视窗并等待有限次过渡结束，核对页面宽度。只有显式指定输出目录才保存选定尺寸的截图。 */
  async view(label, width) {
    const { page } = this
    await page.setViewportSize({width, height: width < 500 ? 844 : width === 1280 ? 720 : 900})
    await page.evaluate(() => Promise.all(document.getAnimations().filter(a => a.effect.getTiming().iterations === 1)
      .map(a => a.finished.catch(() => {}))))
    const size = await page.evaluate(() => document.documentElement.scrollWidth)
    assert(size <= width, label + ' 页面宽度 ' + size + ' > ' + width)
    // 量实际可点击区域。角色勾选项由包裹文字的 label 响应，不能只量内部的方框。
    if (label === 'SUPER_ADMIN') {
      const targets = page.locator('label.policy-option')
      await targets.first().waitFor()
      assert(await targets.evaluateAll((items, min) => items.every(item => item.control
        && item.getBoundingClientRect().height >= min), width <= 730 ? 44 : 40), '角色项没有足够的点击区域')
    }
    if (label === 'ADMIN' || label === 'EMPLOYEE') {
      const action = label === 'ADMIN' ? page.locator('.page-intro.review-head p a') : page.locator('.file-row .file-share-link')
      await action.first().waitFor()
      assert(await action.evaluateAll((links, min) => links.every(link => link.getBoundingClientRect().height >= min),
        width <= 730 ? 44 : 32), '审批或文件入口难以点按，宽度 ' + width)
    }
    // 横向没有溢出也可能遮住选项末字。检查最宽的筛选项和下拉箭头各自所需的空间。
    if (label === 'EMPLOYEE') {
      // 同一账号有分享权，也要让员工在第一步就区分发邀请、先申请和仅看详情。
      for (const [i, label] of [[1, '分享此文件'], [2, '申请分享'], [4, '查看详情']]) {
        const item = files[i]
        const link = page.locator('.file-row').getByRole('link', {name: label + '，' + item.name, exact: true}).first()
        await link.waitFor({timeout: 3000})
        assert.equal(await link.innerText(), label)
        assert.equal((await link.getAttribute('href')).endsWith('#share-create'), label !== '查看详情')
      }
      const ratio = await page.getByLabel('按密级筛选').evaluate(select => {
        const style = getComputedStyle(select)
        const pen = document.createElement('canvas').getContext('2d')
        pen.font = [style.fontWeight,style.fontSize,style.fontFamily].join(' ')
        const available = select.clientWidth - parseFloat(style.paddingLeft) - Math.max(22,parseFloat(style.paddingRight))
        return available - Math.max(...[...select.options].map(x => pen.measureText(x.text).width))
      })
      assert(ratio >= 0, '密级选项遮挡，宽度 ' + width)
      if (width === 1280) {
        const list = page.locator('.file-list li')
        await list.first().waitFor()
        const result = await list.evaluateAll(rows => ({
          first: rows[0].getBoundingClientRect().top,
          count: rows.filter(row => {
            const box = row.getBoundingClientRect()
            return box.top >= 0 && box.height > 0 && box.bottom <= innerHeight
          }).length,
        }))
        assert(result.first <= 457 && result.count >= 4, '笔记本首屏的文件被概览挤出')
      }
    }
    if (width === 390 && label === 'EMPLOYEE') {
      const rows = page.locator('.file-list li')
      await rows.first().waitFor()
      assert(await rows.evaluateAll(all => all.filter(row => {
        const box = row.getBoundingClientRect()
        return box.top >= 0 && box.bottom <= innerHeight && box.height > 0
      }).length >= 3), '首屏至少完整显示三行')
      const toggle = page.locator('button.compact-summary')
      const graph = page.locator('#distribution-chart')
      await toggle.focus()
      assert.equal(await graph.isVisible(), false)
      await page.keyboard.press('Enter')
      await graph.waitFor()
      assert.equal(await toggle.getAttribute('aria-expanded'), 'true')
      await page.keyboard.press('Space')
      await graph.waitFor({state:'hidden'})
      await toggle.blur()
    }
    if (output && [1440,390].includes(width)) {
      await page.screenshot({ path:resolve(output, label + '-' + width + '.png') })
    }
  }
  /** 从当前角色的默认落点检查侧栏高亮、窄屏菜单和岗位特有的快捷操作。 */
  async check() {
    const { role, page, nav } = this
    await page.getByRole('heading', { level: 1, name: role.landing, exact: true }).waitFor()
    await page.getByText(/正在(汇总|读取)/).first().waitFor({state:'hidden'})
    const count = await nav.getByRole('link', {includeHidden:true}).count()
    assert.equal(await nav.locator('[aria-current="page"]').innerText(), role.landing)
    // 包括尚未展开的管理分组。菜单中只允许一个知识库，阅读和管理共用它。
    const knowledge = nav.locator('a[href^="/knowledge/"]')
    assert.equal(await knowledge.count(), role.menus.includes('CAMPUS_KNOWLEDGE') ? 1 : 0)
    if (role.menus.includes('CAMPUS_KNOWLEDGE')) {
      assert.equal(await knowledge.getAttribute('href'), '/knowledge/hutb-public')
      assert.equal((await knowledge.textContent()).trim(), '湖南工商大学知识库')
    }
    for (const width of [1440,1280,1024,768,320,390]) await this.view(role.code, width)
    const toggle = page.getByRole('button', {name:'菜单',exact:true})
    await toggle.click()
    await this.view(role.code + '-menu', 390)
    await page.keyboard.press('Escape')
    await nav.waitFor({ state:'hidden' })
    await page.setViewportSize({width:1440,height:900})
    const go = async name => {
      await nav.getByRole('link', { name, exact:true }).click()
      await nav.locator('[aria-current="page"]').filter({hasText:name}).waitFor()
    }
    if (role.code === 'SUPER_ADMIN') {
      await nav.getByRole('button',{name:/安全审计/}).click()
      await nav.getByRole('link',{name:'拒绝事件'}).waitFor()
      await nav.getByLabel('查找菜单').fill('矩阵')
      assert.equal(await nav.getByRole('link').count(), 1)
      await go('权限矩阵')
      await page.getByRole('table', {name:'各角色业务权限'}).waitFor()
      for (const width of [1440,390]) await this.view('matrix', width)
      await page.getByRole('button', {name:'可见菜单'}).click()
      await page.getByRole('table', {name:'各角色可见菜单'}).waitFor()
    } else if (role.code === 'AUDITOR') {
      assert.equal(count, 6)
      const trend = page.getByRole('region', {name:'每日事件量'})
      // 切换结果时保留日期范围。选中一天后，明细必须同时带上当天和该结果。
      for (const [label, count] of [['成功',147], ['已拒绝',7], ['失败',2]]) {
        await trend.getByRole('button', {name:label,exact:true}).click()
        await trend.getByRole('link', {name:'2026-12-12，' + label + ' ' + count + ' 起',exact:true}).waitFor()
      }
      await trend.getByRole('link', {name:'2026-12-12，失败 2 起'}).click()
      await page.getByText('未找到审计记录。').waitFor()
      assert.equal(this.lastAudit.get('outcome'), 'FAILURE')
      assert.equal(Date.parse(this.lastAudit.get('from')), Date.parse('2026-12-12T00:00:00+08:00'))
      assert.equal(Date.parse(this.lastAudit.get('to')), Date.parse('2026-12-13T00:00:00+08:00'))
      await go('审计概览')
      await go('失败事件')
      await page.getByText('未找到审计记录。').waitFor()
      assert.equal(this.lastAudit.get('outcome'), 'FAILURE')
      await go('权限变更')
      await page.getByText('未找到审计记录。').waitFor()
      assert.equal(this.lastAudit.get('action'), 'ROLE_POLICY_UPDATED')
      await go('文件告警')
      await page.getByRole('button', { name:'查看记录' }).click()
      await page.getByText('请核对存储').waitFor()
      assert.equal(await page.getByRole('button', { name:'保存处置' }).count(),0)
      for (const width of [320,390,1440]) await this.view('alerts',width)
      await page.getByRole('link',{ name:'查看关联审计事件' }).click()
      await page.getByText('未找到审计记录。').waitFor()
      assert.equal(this.lastAudit.get('q'),'a0000001-0000-4000-9000-000000000004')
    } else if (role.code === 'ADMIN') {
      // 只保留一个主菜单也能处理和查询历史，菜单过滤器不会将入口全部藏起。
      await page.getByRole('button',{name:'筛选与排序'}).click()
      for (const width of [1440,1280,1024,768,390,320]) await this.view('filters',width)
      await page.setViewportSize({width:1440,height:900})
      await page.getByRole('button',{name:'收起筛选'}).click()
      await nav.getByLabel('查找菜单').fill('知识库')
      this.menuCodes = ['APPROVALS']
      await page.evaluate(() => window.dispatchEvent(new Event('focus')))
      await nav.getByLabel('查找菜单').waitFor({state:'hidden'})
      assert.equal(await nav.getByRole('link').count(), 7)
      for (const name of ['云端处理审批', '销毁审批']) {
        assert.equal(await nav.getByRole('link', { name, exact: true }).count(), 1)
      }
      assert.equal(await nav.getByRole('link', { name: '分享与密级审批', exact: true }).count(), 1)
      await go('已批准')
      await page.reload()
      await page.getByRole('heading',{name:'已批准',level:1}).waitFor()
      await page.goto(this.origin + '/employee?tab=requests')
      await page.getByRole('heading',{name:'审批工作台',level:1}).waitFor()
    } else {
      // 只保留一个入口后教师、资料员仍能通过原菜单搜索定位知识库。
      assert.equal(count, 12)
      assert.equal(await nav.getByRole('link', { name: '云端处理申请', exact: true }).count(), 1)
      assert.equal(await nav.getByRole('link', { name: '已归档', exact: true }).count(), 1)
      await nav.getByLabel('查找菜单').fill('湖南工商大学')
      assert.equal(await nav.getByRole('link').count(), 1)
      await nav.getByRole('link', { name:'湖南工商大学知识库', exact:true }).waitFor()
    }
    console.log(role.name, role.landing, count + ' 个可见入口，布局和导航通过')
  }
  /** 在未登录预览页依次选择五个岗位，逐组切换样例并确认明细与选中状态同步。 */
  async preview() {
    const nav = this.page.getByRole('navigation', {name:'工作台预览'})
    for (const role of roles) {
      await nav.getByRole('link',{name:role.name}).click()
      await this.page.getByText('合成示例', {exact:false}).waitFor()
      const choices = this.page.getByRole('button').and(this.page.locator('[aria-controls=sample-list]'))
      assert(await choices.count() >= 2)
      for (const button of await choices.all()) {
        await button.click()
        assert.equal(await button.getAttribute('aria-pressed'), 'true')
        assert(await this.page.getByRole('listitem').count() > 0)
      }
      for (const width of [390,1440]) await this.view('preview-' + role.code, width)
    }
    console.log('HTTP 五岗位预览、图表切换和健康检查通过')
  }
}
if (output) await mkdir(output, {recursive:true})
const browser = await firefox.launch()
try {
  for (const role of [...roles, null]) {
    const page = await browser.newPage({locale:'zh-CN', timezoneId:'Asia/Shanghai',viewport:{width:1440,height:900}})
    const scenario = new RolePage(page, role)
    try {
      await scenario.start()
      if (role) await scenario.check()
      else await scenario.preview()
      assert.deepEqual(scenario.errors, [])
    } finally { await page.close() }
  }
} finally { await browser.close() }
