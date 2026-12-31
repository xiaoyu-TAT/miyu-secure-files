/**
 * 由一次性工作台通过标准输入传入随机端口和当前场景使用的合成会话。所有业务操作、
 * 凭据轮换及附件均由真实 HTTPS 服务处理。失败仅返回静态的步骤标识。
 */
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { readFileSync } from 'node:fs'
import { baseline, kind, revision, workbook } from './xlsx-fixtures.mjs'

const { firefox, chromium, webkit } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const { port, roles, samples, catalog } = JSON.parse(readFileSync(0, 'utf8'))
assert(Number.isSafeInteger(port) && port > 1024 && port <= 65535)
const origin = 'https://127.0.0.1:' + port
const folder = process.env.MIYU_BROWSER_EVIDENCE_DIRECTORY
let stage = 'launch'
let browser
const failures = []
const pages = {}
const button = (page, name) => page.getByRole('button', { name, exact: true })
const link = (page, name) => page.getByRole('link', { name, exact: true })
const title = (page, name) => page.getByRole('heading', { name, exact: true, level: 1 })

/** 仅在合成内容的普通工作区截屏。原始链接、浏览器地址与身份栏均不入图。 */
async function capture(page, name) {
  if (!folder) return
  assert(['/employee','/admin','/audit/overview','/settings/roles'].includes(new URL(page.url()).pathname))
  const { width, height } = page.viewportSize()
  const account = await page.locator('#account-menu').boundingBox()
  let end = account?.y > 240 ? Math.floor(account.y - 8) : height
  // 介绍页使用完整的业务行。截取到最后一条完全可见的行底，不在文件名中间截断。
  if (name === 'owner-1440') {
    const last = await page.locator('.file-list li').evaluateAll((rows, edge) => Math.max(0,
      ...rows.map(row => row.getBoundingClientRect().bottom).filter(bottom => bottom <= edge)), end)
    if (last > height / 2) end = Math.floor(last)
  }
  await page.screenshot({path: resolve(folder, name + '.png'), animations: 'disabled',
    clip: { x: 0, y: 0, width, height: end }})
}
async function workspace(key, heading) {
  stage = 'open_' + key
  const context = await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1440, height: 960 },
    locale: 'zh-CN', timezoneId: 'Asia/Shanghai', reducedMotion: 'reduce' })
  // 仅信任此临时进程的回环入口。浏览器沙盒不访问真实站点，证书链另由传输专项验证。
  await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
  await context.addCookies([{ name: 'refreshToken', value: roles[key], domain: '127.0.0.1', path: '/api/v1/auth',
    httpOnly: true, secure: true, sameSite: 'Lax' }])
  const page = pages[key] = await context.newPage()
  page.setDefaultTimeout(7500)
  page.on('pageerror', () => failures.push('script'))
  page.on('response', response => { if (response.status() >= 500) failures.push('server') })
  await page.goto(origin + '/')
  await title(page, heading).waitFor()
  // 折叠分组内的链接也计入检查，管理员与成员均只能看到一个知识库入口。
  const knowledge = page.locator('#workspace-menu a[href^="/knowledge/"]')
  assert.equal(await knowledge.count(), key === 'auditor' ? 0 : 1)
  if (key !== 'auditor') {
    assert.equal(await knowledge.getAttribute('href'), '/knowledge/hutb-public')
    assert.equal((await knowledge.textContent()).trim(), '湖南工商大学知识库')
  }
  if (catalog) return page
  await page.waitForLoadState('networkidle')
  for (const width of [1440,390,320]) {
    stage = key + '_width_' + width
    await page.setViewportSize({ width, height: width > 800 ? 960 : 844 })
    await page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done))))
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1))
    if (width === 390 && key === 'owner') {
      const filters = await page.locator('.files-tools select').evaluateAll(fields => fields.map(el => el.getBoundingClientRect().height))
      assert.equal(filters.length, 2)
      assert(filters.every(height => height >= 44))
      assert(await page.locator('.file-list li').evaluateAll(rows => rows.filter(row => {
        const rect = row.getBoundingClientRect()
        return rect.top >= 0 && rect.bottom <= innerHeight && rect.height > 0
      }).length >= 3))
    }
    if (width !== 320) await capture(page, key + '-' + width)
  }
  await page.setViewportSize({ width: 1440, height: 960 })
  return page
}


/** 以协作双方核对文件名、实际正文及撤权后入口。只对临时生成的 TXT 进行读写。 */
async function exerciseFile(owner, reader, approver) {
  const filename = '采购报价复核.txt'
  const directory = '项目交付'
  const fixture = number => ({ name: filename, mimeType: 'text/plain', buffer: Buffer.from('合成报价 第' + number + '版') })
  stage = 'create_folder'
  await link(owner,'我的空间').click()
  await title(owner,'我的空间').waitFor()
  stage = 'folder_open'
  await button(owner,'新建文件夹').click()
  stage = 'folder_name'
  await owner.getByLabel('文件夹名称').fill(directory)
  stage = 'folder_submit'
  await button(owner,'创建文件夹').click()
  stage = 'folder_result'
  await link(owner,'打开文件夹').click()
  stage = 'folder_path'
  await owner.locator('.folder-path').getByText(directory).waitFor()
  stage = 'upload_file'
  await button(owner,'上传文件').click()
  await owner.locator('#upload-panel input[type=file]').setInputFiles(fixture(1))
  await owner.getByLabel('文件密级',{exact:false}).first().selectOption('INTERNAL')
  await owner.getByRole('checkbox', { name:'我已确认最终密级' }).check()
  const candidate = owner.locator('#designated-applicant option').filter({hasText:'商科任课教师'})
  await candidate.waitFor({state:'attached'})
  await owner.locator('#designated-applicant').selectOption(await candidate.getAttribute('value'))
  await button(owner,'上传').click()
  await title(owner, filename).waitFor()
  stage = 'confirm_applicant'
  await owner.locator('.designated').getByText(/^商科任课教师 · M/).waitFor()
  const address = await owner.getByLabel('申请入口链接').inputValue()
  assert(address === owner.url())
  assert.equal(await button(owner,'创建分享').count(),0)
  // 模拟未允许读取系统剪贴板的环境，只核对本页选区，绝不写入真实剪贴板。
  await owner.evaluate(() => Object.defineProperty(navigator,'clipboard',{
    configurable:true, value:{writeText:async () => { throw new Error('合成复制限制') }}
  }))
  await button(owner,'复制申请入口').click()
  await owner.getByText('请手动复制已选中的内容。').waitFor()
  for (const width of [320,390,1440]) {
    await owner.setViewportSize({width,height:width===1440?960:844})
    assert(await owner.evaluate(() => document.documentElement.scrollWidth <= innerWidth+1))
  }
  stage = 'verify_check'
  // 从用户可见的编号字段获取审计检索值，也验证展开后超长编号在窄屏中不会撑开页面。
  await owner.locator('.protection summary').click()
  const fileId = await owner.getByLabel('文件编号', {exact:true}).inputValue()
  assert(fileId && fileId === new URL(address).pathname.split('/').at(-1))
  await button(owner,'复制文件编号').click()
  const selected = await owner.getByLabel('文件编号', {exact:true}).evaluate(field =>
    field.selectionStart === 0 && field.selectionEnd === field.value.length && field === document.activeElement)
  assert(selected)
  await owner.setViewportSize({width:320,height:640})
  assert(await owner.evaluate(() => document.documentElement.scrollWidth <= innerWidth+1))
  await owner.setViewportSize({width:1440,height:960})
  await owner.locator('.protection summary').click()
  await button(owner,'复查当前版本').click()
  await owner.locator('.protection .check-state time').waitFor()
  await owner.locator('.protection').getByText(/上次复查时，文件与保存时一致/).waitFor()
  stage = 'submit_request'
  await reader.goto(address)
  await reader.getByLabel('申请权限').selectOption('VIEW,DOWNLOAD')
  await reader.getByLabel('申请理由').fill('比对本期采购报价')
  await button(reader,'提交申请').click()
  await reader.locator('#progress-title').waitFor()
  stage = 'direct_view'
  await button(owner,'新增限时授权').click()
  await owner.getByRole('button',{ name:/^商科任课教师 · M/ }).click()
  await button(owner,'确认授权').click()
  await owner.getByText(/已授予 商科任课教师/).waitFor()
  stage = 'manual_reminder'
  await button(reader, '协作提醒').click()
  const panel = reader.getByRole('dialog', {name: '协作提醒'})
  await panel.getByRole('button', {name: /采购报价复核.*已获限时授权/}).click()
  await reader.locator('.access-window').getByText(/^查看至 /).waitFor()
  await button(reader,'查看正文').click()
  await reader.getByText('合成报价 第1版').waitFor()
  assert.equal(await button(reader,'下载文件').count(),0)
  stage = 'reader_text'
  const textBox = reader.getByRole('region', {name:'文件预览内容', exact:true})
  assert(await textBox.evaluate(el => document.activeElement === el))
  await textBox.press('Escape')
  assert.equal(await textBox.count(), 0)
  assert(await button(reader,'查看正文').evaluate(el => document.activeElement === el))
  stage = 'pending_reminder'
  await button(approver,'协作提醒').click()
  await approver.getByRole('button', {name: /待我审批.*1 份/}).click()
  // 确认提醒确实打开待处理队列，不能误点仍在切换中的旧概览。
  await approver.getByRole('heading', { name: '待处理队列', exact:true }).waitFor()
  await approver.getByText(filename, {exact:true}).waitFor()
  stage = 'approve_remainder'
  await button(approver,'筛选与排序').click()
  await approver.getByLabel('查找申请').fill('采购报价')
  await approver.getByLabel('申请权限').selectOption('VIEW_DOWNLOAD')
  await approver.getByLabel('等待时间').selectOption('24')
  await button(approver,'应用筛选').click()
  await approver.getByText('没有符合条件的申请。').waitFor()
  await button(approver,'筛选与排序').click()
  await approver.getByLabel('等待时间').selectOption('')
  await approver.getByLabel('提交顺序').selectOption('OLDEST')
  await button(approver,'应用筛选').click()
  await approver.getByText('匹配 1 份').waitFor()
  await approver.getByText('已有查看',{exact:true}).waitFor()
  await approver.getByText('本次将开通下载',{exact:true}).waitFor()
  await approver.getByText(/查看期限不变/).waitFor()
  await approver.getByRole('button', {name:/^其他期限，采购报价复核\.txt，商科任课教师/}).click()
  await approver.locator('#approval-options select').selectOption('3')
  // 只保留本轮合成申请和期限选择，排除浏览器地址、账号栏和登录凭据。
  if (folder) await approver.getByRole('region', { name: '待处理队列' }).screenshot({
    path: resolve(folder, 'approval-decision.png'), animations: 'disabled',
  })
  await button(approver,'确认批准').click()
  await approver.locator('.success-notice').waitFor()
  await approver.getByRole('status').filter({ hasText: '实际新增下载' }).waitFor()
  await link(approver,'已批准').click()
  await title(approver,'已批准').waitFor()
  await button(approver,'筛选与排序').click()
  await approver.getByLabel('本笔授权到期').selectOption('3')
  await button(approver,'应用筛选').click()
  await approver.getByText('匹配 1 份').waitFor()
  await approver.getByText(filename,{exact:true}).waitFor()
  stage = 'result_reminder'
  // 不刷新页面。在详情原地重开，验证 3 天下载和更长的查看权按真实截止显示。
  await reader.setViewportSize({ width: 320, height: 640 })
  const bell = button(reader, '协作提醒')
  await bell.focus()
  await reader.keyboard.press('Enter')
  await panel.getByRole('button',{name:/采购报价复核.*下载权限到期/}).waitFor()
  await panel.getByRole('button',{name:/采购报价复核.*申请已批准/}).waitFor()
  assert(await panel.evaluate(el => el.scrollWidth <= el.clientWidth + 1 && el.getBoundingClientRect().right <= innerWidth))
  if (folder) await panel.screenshot({ path: resolve(folder,'reminder-320.png'), animations:'disabled' })
  await reader.keyboard.press('Escape')
  await panel.waitFor({state:'hidden'})
  assert(await bell.evaluate(el => document.activeElement === el))
  await panel.locator('.notice-link').first().waitFor({state:'detached'})
  await reader.setViewportSize({ width: 1440, height: 960 })
  await bell.click()
  await button(panel,'刷新提醒').click()
  await panel.getByRole('button',{name:/采购报价复核.*申请已批准/}).click()
  await button(reader,'下载文件').waitFor()
  assert.equal(await reader.locator('.preview-text').count(),0)
  stage = 'deadlines'
  // 手工查看 7 天、主管补下载 3 天。列表和详情应给出相同的两项有效截止。
  const access = reader.locator('.access-window')
  const viewEnd = await access.getByText(/^查看至 /).innerText()
  const downloadEnd = await access.getByText(/^下载至 /).innerText()
  assert(viewEnd.slice(3) !== downloadEnd.slice(3))
  const [current] = await Promise.all([reader.waitForEvent('download'), button(reader,'下载文件').click()])
  assert.equal(readFileSync(await current.path(), 'utf8'), '合成报价 第1版')
  await current.delete()
  await link(reader,'授权给我的').click()
  const sharedRow = reader.getByRole('listitem').filter({hasText:filename})
  await sharedRow.getByText(viewEnd, {exact:true}).waitFor()
  await sharedRow.getByText(downloadEnd, {exact:true}).waitFor()
  await reader.setViewportSize({width:320,height:640})
  assert(await reader.evaluate(() => document.documentElement.scrollWidth <= innerWidth+1))
  await reader.setViewportSize({width:1440,height:960})
  stage = 'revoke_view_only'
  await link(reader,filename).click()
  await button(reader,'查看正文').click()
  await reader.getByText('合成报价 第1版').waitFor()
  await button(owner,'刷新权限').click()
  await owner.getByText('下载 · 有效',{exact:true}).waitFor()
  const viewRow = owner.getByRole('listitem').filter({has:owner.getByText('查看 · 有效',{exact:true})})
  await button(viewRow,'撤销授权').click()
  await button(viewRow,'确认撤销授权').click()
  await owner.getByText(/的这项授权。其他授权/).waitFor()
  await owner.getByRole('region',{name:'成员访问详情'}).getByText(/仅余下载授权，缺少查看权/).waitFor()
  // 下载授权仍在，但查看已撤销。必须拿旧页真正请求一次，不能只检查隐藏的按钮。
  const rejected = reader.waitForResponse(response => new URL(response.url()).pathname.endsWith('/download'))
  await button(reader,'下载文件').click()
  assert.equal((await rejected).status(),403)
  await reader.getByText(/原下载授权至/).waitFor()
  assert.equal(await reader.locator('.preview-text').count(),0)
  assert.equal(await button(reader,'下载文件').count(),0)
  const choices = reader.getByRole('combobox',{ name:'申请权限' })
  await choices.waitFor()
  const currentOptions = await choices.evaluate(el => Array.from(el.options, option => [option.value,option.text]))
  stage = 'only_view_option'
  assert.deepEqual(currentOptions, [['VIEW','仅查看']])
  stage = 'restore_view_safely'
  await reader.getByLabel('申请理由').fill('复核原报价，下载用于归档')
  await button(reader,'提交申请').click()
  await reader.locator('#progress-title').waitFor()
  await approver.goto(origin + '/admin')
  await approver.getByText(/批准后可恢复下载/).waitFor()
  const decision = approver.getByRole('listitem').filter({hasText:filename})
  assert.equal(await decision.getByRole('button',{name:/^批准 /}).count(),0)
  await decision.getByRole('button',{name:/^核对批准影响/}).click()
  await decision.locator('#approval-options select').selectOption('1')
  await button(decision,'确认批准并恢复下载').click()
  await approver.locator('.success-notice').waitFor()
  await reader.reload()
  // 这次补批 1 天，已有下载期限较长，两项的实际截止现在必须合并为较早的时刻。
  await access.getByText(/^查看及下载至 /).waitFor()
  const [again] = await Promise.all([reader.waitForEvent('download'), button(reader,'下载文件').click()])
  assert.equal(readFileSync(await again.path(), 'utf8'),'合成报价 第1版')
  await again.delete()
  stage = 'favorite'
  await link(reader,'最近使用').click()
  await title(reader,'最近使用').waitFor()
  await button(reader,'收藏 ' + filename).click()
  await reader.getByText('已添加到我的收藏。').waitFor()
  await link(reader,'我的收藏').click()
  await title(reader,'我的收藏').waitFor()
  await link(reader,filename).click()
  await title(reader,filename).waitFor()
  stage = 'version_upload'
  await button(owner,'上传新版本').click()
  await owner.locator('.version-form input[type=file]').setInputFiles(fixture(2))
  await owner.getByLabel('版本说明（可选）').fill('已复核本月交付数量')
  await owner.getByLabel('已核对权限和分享影响').check()
  await button(owner,'确认上传新版本').click()
  await owner.getByText(/已生成版本 2/).waitFor()
  await reader.reload()
  await button(reader,'查看正文').click()
  await reader.getByText('合成报价 第2版').waitFor()
  stage = 'history_download'
  await button(reader,'查看版本').click()
  const [download] = await Promise.all([reader.waitForEvent('download'), button(reader,'下载版本 1').click()])
  assert.equal(readFileSync(await download.path(), 'utf8'), '合成报价 第1版')
  await download.delete()
  stage = 'history_restore'
  await button(owner,'查看版本').click()
  await button(owner,'用版本 1 创建新版').click()
  await owner.getByLabel('已核对权限和分享影响').check()
  await button(owner,'确认恢复为新版本').click()
  await owner.getByText(/已生成版本 3/).waitFor()
  await button(owner,'查看正文').click()
  await owner.getByText('合成报价 第1版').waitFor()
  stage = 'trash'
  await button(owner,'管理文件').click()
  await button(owner,'移入回收站').click()
  await button(owner,'确认移入回收站').click()
  await title(owner,'回收站').waitFor()
  await button(owner,'恢复 ' + filename).waitFor()
  await reader.reload()
  await reader.locator('main [role=alert]').first().waitFor()
  assert.equal(await reader.locator('.preview-text').count(),0)
  stage = 'restore_trash'
  await button(owner,'恢复 ' + filename).click()
  await button(owner,'确认恢复').click()
  await link(owner,'打开文件').click()
  await title(owner,filename).waitFor()
  await button(owner,'查看版本').click()
  await owner.getByText('版本 3 · 当前').waitFor()
  await reader.reload()
  await reader.locator('main [role=alert]').first().waitFor()
  assert.equal(await button(reader,'下载文件').count(),0)
  assert.equal(await button(reader,'查看正文').count(),0)
  await link(reader,'我的收藏').click()
  await title(reader,'我的收藏').waitFor()
  await reader.waitForLoadState('networkidle')
  assert.equal(await link(reader, filename).count(),0)
  return fileId
}

/** 在真实业务轨迹上核对列表、导出的附件和导出本身的事件。仅在内存核对合成数据。 */
async function exerciseAudit(auditor, manager, fileId) {
  stage = 'audit_search'
  await link(auditor,'事件检索').click()
  await title(auditor,'事件检索').waitFor()
  const query = auditor.getByLabel('检索审计记录')
  const csv = button(auditor,'导出 CSV')
  await csv.waitFor()
  await query.fill(fileId)
  await auditor.getByText('筛选条件有修改，请先检索。').waitFor()
  assert(await csv.isDisabled())
  await button(auditor,'检索').click()
  const rows = auditor.locator('.audit-table tbody tr')
  await rows.filter({hasText:'下载指定版本'}).waitFor()
  await rows.filter({hasText:'下载文件'}).filter({hasText:'授权已撤销'}).waitFor()
  assert.equal(await rows.filter({hasText:'批准权限申请'}).count(),2)
  await rows.filter({hasText:'移入回收站'}).waitFor()
  const expected = await rows.count()
  assert(expected > 5 && expected < 50)
  if (folder) {
    // 将受检拒绝行单独留证。追踪详情保持关闭，避免无关编号进入演示材料。
    const denied = rows.filter({ hasText: '下载文件' }).filter({ hasText: '授权已撤销' })
    const [sample] = await denied.all()
    await sample.screenshot({ path: resolve(folder, 'audit-denial.png'), animations: 'disabled' })
  }
  stage = 'audit_preview'
  await csv.click()
  await auditor.getByRole('region',{name:'核对导出范围'}).waitFor()
  for (const width of [320,390,1440]) {
    await auditor.setViewportSize({width,height:844})
    assert(await auditor.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1))
  }
  await button(auditor,'取消').click()
  await csv.click()
  stage = 'audit_download'
  const [result] = await Promise.all([auditor.waitForEvent('download'),button(auditor,'确认导出').click()])
  assert.equal(result.suggestedFilename(),'miyu-audit.csv')
  const content = readFileSync(await result.path(), 'utf8')
  await result.delete()
  const records = content.trimEnd().split('\r\n').slice(1).map(line => line.split(','))
  assert.equal(records.length, expected)
  assert(records.every(fields => fields.length === 27 && fields[9] === fileId))
  for (const code of ['ACCESS_REQUEST_APPROVED','FILE_DOWNLOAD','FILE_VERSION_DOWNLOAD','FILE_TRASHED','FILE_RESTORED']) {
    assert(records.some(fields => fields[3] === code))
  }
  // 成功下载沿用原下载授权，查看依据已经换成另一笔。中间的拒绝同样保留，均指向同一版。
  const delivery = records.filter(fields => fields[3] === 'FILE_DOWNLOAD')
  assert.equal(delivery.length,3)
  const permitted = delivery.filter(fields => fields[4] === 'SUCCESS')
  assert.equal(permitted.length,2)
  assert.equal(delivery.filter(fields => fields[4] === 'DENIED').length,1)
  assert(permitted.every(fields => fields[12] && fields[14] && fields[15]))
  assert.equal(permitted[0][12], permitted[1][12])
  assert.notEqual(permitted[0][14], permitted[1][14])
  assert.equal(new Set(delivery.map(fields => fields[15])).size,1)
  assert(!/采购报价|学院审批员|商科任课教师|127\.0\.0\.1/.test(content))
  await auditor.getByText(/已生成 .* 条审计记录/).waitFor()
  stage = 'audit_receipt'
  await query.fill('')
  await auditor.getByLabel('操作类型').selectOption('AUDIT_EXPORT')
  await button(auditor,'检索').click()
  await rows.filter({hasText:'导出审计记录'}).first().waitFor()
  await rows.first().locator('summary').click()
  await rows.first().getByText('关键词',{exact:true}).waitFor()
  await rows.first().getByText(String(expected),{exact:true}).waitFor()
  stage = 'audit_read_only'
  await manager.goto(origin + '/auditor')
  await manager.locator('.audit-table tbody tr').first().waitFor()
  assert.equal(await button(manager,'导出 CSV').count(),0)
}

/**
 * 两人分享额度用尽后，分别核对仍持有的预览凭证、直接授权和个人邀请。
 * 真实邀请只经浏览器内存传递，不调用剪贴板、不拍摄接收页，脚本失败也不输出原始地址。
 */
async function exerciseSharing(owner, member, colleague, visitor) {
  const direct = owner.url()
  const name = '采购报价复核.txt'
  async function grantView(includeDownload = false) {
    await button(owner,'新增限时授权').click()
    await owner.getByRole('button',{name:/^商科任课教师 · M/}).click()
    if (includeDownload) await owner.getByLabel('权限范围').selectOption({label:'查看和下载'})
    await button(owner,'确认授权').click()
    await owner.getByText(/已授予 商科任课教师/).waitFor()
  }
  stage = 'share_grant'
  await grantView()
  stage = 'share_create'
  const form = owner.getByRole('region',{name:'创建指定收件人分享'})
  await button(form,'设置限时邀请').click()
  for (const who of ['商科任课教师','学院审批员']) {
    await form.getByRole('checkbox',{name:new RegExp('^' + who + ' · M')}).check()
  }
  await form.getByLabel('最多领取次数').fill('2')
  await button(form,'创建分享').click()
  await form.getByText('指定收件人分享已创建。',{exact:true}).waitFor()
  const invite = new URL(await form.getByLabel('一次性显示的分享链接').inputValue())
  assert(invite.origin === origin && invite.pathname === '/s' && invite.hash.length > 1)
  async function visit(page) {
    // 与用户打开完整邀请一致，片段不会进入导航请求。不能先打开空页面再改片段并立即刷新，
    // 部分浏览器在路由初始化期间会用空入口覆盖尚未完成的片段导航。
    await page.goto(invite.href)
    assert.equal(new URL(page.url()).hash.length,invite.hash.length)
  }
  async function preview(page) {
    const done = page.waitForResponse(response => new URL(response.url()).pathname.endsWith('/preview'))
    const [response] = await Promise.all([done, button(page,'预览分享文件').click()])
    assert.equal(response.status(),200)
    const image = page.getByRole('img',{name:'分享文件预览'})
    await image.waitFor()
    await image.evaluate(el => el.decode())
    assert.equal(await button(page,'下载分享文件').count(),0)
  }
  stage = 'share_outsider'
  await visit(visitor)
  await visitor.getByRole('alert').filter({hasText:'当前账号未受邀'}).waitFor()
  for (const [index, page] of [member, colleague].entries()) {
    stage = 'share_redeem_' + index
    await visit(page)
    await page.getByText('上次核对时剩余 ' + (2 - index) + ' 次领取机会，所有收件人共用。').waitFor()
    await button(page, '领取访问权限').click()
    await title(page,name).waitFor()
    await page.getByText('上次核对时剩余 ' + (1 - index) + ' 次领取机会，所有收件人共用。').waitFor()
    await preview(page)
    if (index === 0) {
      stage = 'reader_invitation'
      // 仅检查缩放时的业务读请求，避免后台提醒轮询干扰计数。领取次数已用尽后仍可用原凭证。
      const reads = []
      const track = request => {
        if (new URL(request.url()).pathname.startsWith('/api/v1/public/shares/')) reads.push(request.method())
      }
      page.on('request',track)
      await page.setViewportSize({width:320,height:844})
      const region = page.getByRole('region',{name:'分享文件预览内容'})
      const zoom = page.getByLabel('预览缩放')
      await zoom.selectOption('200')
      assert(await region.evaluate(el => el.scrollWidth >= 1.95 * el.clientWidth))
      assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth+1))
      await zoom.selectOption('page')
      assert(await region.evaluate(el => el.scrollWidth <= el.clientWidth+1 && el.scrollHeight <= el.clientHeight+1))
      await button(page,'关闭预览').click()
      assert.equal(await region.count(),0)
      assert(await button(page,'预览分享文件').evaluate(el => document.activeElement === el))
      assert.deepEqual(reads,[])
      page.off('request',track)
      await page.setViewportSize({width:1440,height:960})
    }
  }
  stage = 'share_acl_revoked'
  await button(owner,'撤销授权').click()
  await button(owner,'确认撤销授权').click()
  await owner.getByText(/的这项授权。其他授权/).waitFor()
  // 删除直接授权后立即回读。两份邀请共享同一额度，只有当前核对对象的已领期限可见。
  stage = 'member_access_exhausted'
  const summary = owner.getByRole('region',{name:'成员访问详情'})
  await summary.getByText(/其他人发出的邀请不在查阅范围内/).waitFor()
  await summary.getByText('预览邀请 · 不能再领取').waitFor()
  await summary.getByText(/已领取，最晚可用至/).waitFor()
  assert.equal(await summary.getByText(/学院审批员/).count(),0)
  await preview(member)
  await preview(colleague)
  if (folder) await member.getByRole('region',{name:'受邀分享'}).screenshot({
    path: resolve(folder,'invitation-preview.png'), animations:'disabled',
  })
  stage = 'share_acl_restored'
  await grantView(true)
  await link(owner,'我的分享').click()
  const row = owner.getByRole('listitem').filter({hasText:name})
  await row.getByText('已领取 2 / 2').waitFor()
  await row.getByRole('button',{name:/^管理分享/}).click()
  const party = owner.getByRole('list',{name:'受邀收件人'}).getByRole('listitem').filter({hasText:'商科任课教师'})
  await party.getByRole('button',{name:/^撤销此人邀请/}).click()
  await button(party,'确认撤销邀请').click()
  await owner.getByText(/已撤销.*的邀请/).waitFor()
  stage = 'share_invite_revoked'
  await button(member,'预览分享文件').click()
  await member.getByRole('alert').filter({hasText:'此账号的分享邀请已撤销'}).waitFor()
  assert.equal(await member.locator('.preview-image').count(),0)
  await member.reload()
  await member.getByRole('alert').filter({hasText:'此账号的分享邀请已撤销'}).waitFor()
  await preview(colleague)
  stage = 'share_direct_view'
  await member.goto(direct)
  await button(member,'查看正文').click()
  await member.getByText('合成报价 第1版').waitFor()
  await colleague.reload()
  await colleague.getByRole('alert').filter({hasText:'分享领取次数已用尽'}).waitFor()
  stage = 'share_return'
  await owner.goto(direct)
  await title(owner,name).waitFor()
  // 在同一文件上对照独立路径。先确认此成员通过直接授权确实可以下载，
  // 再撤销唯一的直接授权。旧页和随后领取的下载邀请都必须由服务端重新判断。
  stage = 'download_grant'
  const [initial] = await Promise.all([member.waitForEvent('download'), button(member, '下载文件').click()])
  assert.equal(readFileSync(await initial.path(), 'utf8'), '合成报价 第1版')
  await initial.delete()
  stage = 'download_invite'
  await button(form, '设置限时邀请').click()
  await form.getByRole('checkbox', {name:/^商科任课教师 · M/}).check()
  await form.getByLabel('分享权限').selectOption('DOWNLOAD')
  await form.getByLabel('最多领取次数').fill('1')
  await button(form, '创建分享').click()
  const inviteField = form.getByLabel('一次性显示的分享链接')
  await inviteField.waitFor()
  const other = new URL(await inviteField.inputValue())
  assert(other.origin === origin && other.pathname === '/s' && other.hash.length > 1)
  stage = 'download_revoke_direct'
  await button(owner,'撤销授权').click()
  await button(owner,'确认撤销授权').click()
  await owner.getByText(/的这项授权。其他授权/).waitFor()
  await summary.getByText('下载邀请 · 可领取').waitFor()
  const attempt = member.waitForResponse(r => new URL(r.url()).pathname.endsWith('/download'))
  await button(member,'下载文件').click()
  // 回收再恢复已清除指定申请资格。此时与前面仍具备申请资格的 403 不同，
  // 不可见的文件须统一返回 404，拒绝原因只在内部留痕，不能展示文件信息。
  const refusal = await attempt
  assert.equal(refusal.status(),404)
  const error = await refusal.json()
  assert.equal(error.code, 'NOT_FOUND')
  assert.deepEqual(error.details, {})
  assert(!JSON.stringify(error).includes(name))
  const denied = member.getByRole('alert').filter({ hasText:'这个文件入口不可用' })
  await denied.waitFor()
  assert.equal(await button(member, '下载文件').count(),0)
  if (folder) await denied.screenshot({path:resolve(folder,'direct-revoked.png'), animations:'disabled'})

  // 只为合成收件人打开内存中的邀请。截图限制在领取面板，不保留地址、原始链接或凭据。
  stage = 'download_independent'
  await member.goto(other.href)
  await button(member,'领取访问权限').click()
  await title(member,name).waitFor()
  const inbox = member.getByRole('region', {name:'受邀分享'})
  const [received] = await Promise.all([member.waitForEvent('download'),button(inbox,'下载分享文件').click()])
  assert.equal(readFileSync(await received.path(), 'utf8'), '合成报价 第1版')
  await received.delete()
  await inbox.getByText('附件下载已开始。').waitFor()
  if (folder) await inbox.screenshot({path:resolve(folder,'invitation-download.png'), animations:'disabled'})

  // 通过人员目录重新查询，即便成员没有有效的直接授权，仍能撤销当前个人邀请。
  stage = 'member_access_revoke'
  await button(owner,'按成员核对').click()
  await owner.getByRole('button',{name:/^商科任课教师 · M/}).click()
  await summary.getByText('下载邀请 · 不能再领取').waitFor()
  await button(summary,'撤销这份邀请').click()
  await button(summary,'确认撤销这份邀请').click()
  await summary.getByText('暂无你可撤销的有效邀请。').waitFor()
  assert.equal(await button(summary,'撤销这份邀请').count(),0)
  stage = 'download_revoke_invitation'
  await link(owner,'我的分享').click()
  const downloadRow = owner.getByRole('listitem').filter({hasText:name}).filter({hasText:'允许下载'})
  await downloadRow.getByRole('button',{name:/^管理分享/}).click()
  await button(owner,'撤销整条分享').click()
  await button(owner,'确认撤销整条分享').click()
  await owner.getByText('整条分享已撤销。').waitFor()
  const retired = member.waitForResponse(r => new URL(r.url()).pathname.endsWith('/download'))
  await button(inbox,'下载分享文件').click()
  assert.equal((await retired).status(),410)
  await inbox.getByRole('alert').waitFor()
  assert.equal(await button(inbox,'下载分享文件').count(),0)
  await owner.goto(direct)
  await title(owner,name).waitFor()
}

/** 多文件选择共用同一个子目录。同名拒绝后只重试改名项，另外两份文件保留各自的密级与内容。 */
async function exerciseUploadQueue(owner, reader) {
  stage = 'queue_setup'
  await link(owner,'我的空间').click()
  await link(owner,'项目交付').click()
  await owner.locator('.folder-path').getByText('项目交付').waitFor()
  await button(owner,'上传文件').click()
  const names = ['采购附件清单.txt','采购报价复核.txt','供应商合同附件.txt']
  const renamed = '采购报价补充说明.txt'
  const replies = []
  const track = response => {
    if (response.request().method() === 'POST' && new URL(response.url()).pathname === '/api/v1/files') replies.push(response.status())
  }
  owner.on('response',track)
  await owner.locator('#upload-panel input[type=file]').setInputFiles(names.map((name,index) => ({
    name, mimeType:'text/plain', buffer:Buffer.from('合成批量资料 ' + index),
  })))
  const queue = owner.getByRole('region',{name:'上传清单'})
  const confirm = queue.getByRole('checkbox',{name:/我已核对待上传文件/})
  await queue.getByLabel('统一填入密级').selectOption('INTERNAL')
  await confirm.check()
  // 草稿不会随个人目录切换而改变落点。离开后撤去确认，回到原目录可继续，无需重新选文件。
  stage = 'queue_folder'
  await button(owner,'关闭上传').click()
  await owner.locator('.folder-path').getByRole('link',{name:'我的空间'}).click()
  await link(owner,'项目交付').waitFor()
  await button(owner,'上传文件').click()
  await queue.getByText(/已切换目录/).waitFor()
  assert(await confirm.isDisabled())
  assert(!(await confirm.isChecked()))
  await button(owner,'关闭上传').click()
  await link(owner,'项目交付').click()
  await owner.locator('.folder-path').getByText('项目交付').waitFor()
  await button(owner,'上传文件').click()
  assert.equal(await queue.getByLabel('密级，' + names[0]).inputValue(),'INTERNAL')
  await confirm.check()
  await queue.getByLabel('密级，' + names[2]).selectOption('CONFIDENTIAL')
  assert(!(await confirm.isChecked()))
  await owner.getByRole('checkbox',{name:/为本次待上传文件指定/}).check()
  assert(await confirm.isDisabled())
  const candidate = owner.locator('#designated-applicant option').filter({hasText:'商科任课教师'})
  await candidate.waitFor({state:'attached'})
  await owner.locator('#designated-applicant').selectOption(await candidate.getAttribute('value'))
  await confirm.check()
  stage = 'queue_send'
  await button(queue,'上传 3 份文件').click()
  await queue.getByText(/已上传 2 份.*失败 1 份/).waitFor()
  assert.deepEqual(replies,[201,409,201])
  await queue.getByText('目录中已有同名文件').waitFor()
  await confirm.check()
  assert(await button(queue,'重试，' + names[1]).isDisabled())
  await queue.getByLabel('更改文件名').fill('报价.pdf')
  await queue.getByText('请保留原文件扩展名。').waitFor()
  await queue.getByLabel('更改文件名').fill(renamed)
  assert(!(await confirm.isChecked()))
  await queue.getByText(/原名称.*已被占用/).waitFor()
  await confirm.check()
  for (const width of [320,390,1440]) {
    await owner.setViewportSize({width,height:width===1440?960:844})
    assert(await owner.evaluate(() => document.documentElement.scrollWidth <= innerWidth+1))
    if (folder && width!==320) {
      await queue.screenshot({ path:resolve(folder,'upload-queue-' + width + '.png'), animations:'disabled' })
    }
  }
  stage = 'queue_retry'
  await button(queue,'重试，' + renamed).click()
  await queue.getByText(/已上传 3 份/).waitFor()
  assert.deepEqual(replies,[201,409,201,201])
  owner.off('response',track)
  const result = link(queue,'新窗口核对，' + renamed)
  const entry = new URL(await result.getAttribute('href'), origin)
  assert(entry.origin === origin && entry.pathname.startsWith('/files/'))
  await button(queue,'继续选择文件').click()
  await button(owner,'关闭上传').click()
  stage = 'queue_verify'
  const list = owner.locator('.file-list')
  await list.getByText(names[0],{exact:true}).waitFor()
  await list.getByText(names[1],{exact:true}).waitFor()
  await list.locator('li').filter({hasText:names[2]}).getByText('机密',{exact:true}).waitFor()
  await link(list,renamed).click()
  await button(owner,'查看正文').click()
  await owner.getByText('合成批量资料 1').waitFor()
  await owner.locator('.designated').getByText(/^商科任课教师 · M/).waitFor()
  await reader.goto(entry.href)
  await reader.getByRole('heading',{name:'申请文件权限'}).waitFor()
  assert.equal(await button(reader,'查看正文').count(),0)
  assert.equal(await button(reader,'下载文件').count(),0)
  // 手动交付路径仍受保护。此后收件人从工作台重新进入，申请过程不再使用发件人提供的链接。
  await exerciseNotices(reader, pages.admin, entry.pathname.slice(-8), renamed)
}

/** 三份有效交接对应三个入口，同名被拒的那次不多出提醒。由两人在实际服务中提交、批准与取件。 */
async function exerciseNotices(reader, approver, suffix, filename) {
  stage = 'notices_bell'
  await reader.goto(origin + '/employee')
  await button(reader, '协作提醒').click()
  const panel = reader.getByRole('dialog', { name:'协作提醒' })
  await panel.getByRole('button', {name:/可申请的文件.*3 份/}).click()
  const inbox = reader.getByRole('region', { name:'可申请的文件' })
  const trigger = inbox.getByRole('button', {name: new RegExp('申请访问，.*交接号 ' + suffix + '$')})
  await trigger.waitFor()
  assert.equal(await inbox.locator('li').count(), 3)
  assert(!(await inbox.innerText()).includes(filename))
  assert.equal(await inbox.getByRole('link').count(), 0)
  stage = 'notices_form'
  await trigger.focus()
  await reader.keyboard.press('Enter')
  const form = inbox.getByRole('form', { name:'提交交接申请' })
  await reader.waitForFunction(() => document.activeElement?.id === 'notice-permissions')
  assert.equal(await form.getByLabel('申请权限').inputValue(),'false')
  assert(await button(form,'提交申请').isDisabled())
  await form.getByLabel('申请理由').fill('核对补充报价，仅查看本次采购明细')
  for (const width of [320,390,1280]) {
    await reader.setViewportSize({width, height:width===1280?720:844})
    assert(await inbox.evaluate(el => el.scrollWidth <= el.clientWidth + 1 && el.getBoundingClientRect().right <= innerWidth))
    if (folder && width !== 320) await inbox.screenshot({
      path: resolve(folder, 'request-notices-' + width + '.png'), animations: 'disabled',
    })
  }
  stage = 'notices_submit'
  await button(form,'提交申请').click()
  const progress = reader.getByRole('region', {name:'申请进度'})
  await progress.getByText('待审批',{exact:true}).waitFor()
  await progress.getByText(filename,{exact:true}).waitFor()
  await progress.getByText('查看',{exact:true}).waitFor()
  assert.equal(await button(reader,'查看正文').count(),0)
  await button(reader, '协作提醒').click()
  await panel.getByRole('button', {name:/可申请的文件.*2 份/}).waitFor()
  await reader.keyboard.press('Escape')
  stage = 'notices_approval'
  await button(approver,'协作提醒').click()
  await approver.getByRole('button', {name:/待我审批.*1 份/}).click()
  const queue = approver.getByRole('region', {name:'待处理队列'})
  await queue.getByText('本次将开通查看',{exact:true}).waitFor()
  await queue.getByRole('button', {name:/^批准 7 天，采购报价补充说明/}).click()
  await queue.getByRole('status').filter({hasText:'实际新增查看'}).waitFor()
  stage = 'notices_open'
  await button(reader, '协作提醒').click()
  await panel.getByRole('button', {name:/采购报价补充说明.*申请已批准/}).click()
  await title(reader,filename).waitFor()
  await button(reader,'查看正文').click()
  await reader.getByText('合成批量资料 1').waitFor()
  assert.equal(await button(reader,'下载文件').count(),0)
}

/**
 * 浏览器实际翻页，核对仅预览的访问边界。两份合成图表来自本次测试的 JVM。
 * 刻意保持收件人的旧页面打开到换版后，确认下一次翻页会被拒绝且不遗留前一页。
 */
async function exercisePdf(owner, reader) {
  const previous = owner.url()
  const fileName = '季度明细校样.pdf'
  const fixtures = samples.map(value => ({ name:fileName, mimeType:'application/pdf', buffer:Buffer.from(value, 'base64') }))
  assert.equal(fixtures.length, 2)
  stage = 'pdf_upload'
  await link(owner,'文件工作台').click()
  await button(owner,'上传文件').click()
  await owner.locator('#upload-panel input[type=file]').setInputFiles(fixtures[0])
  await owner.getByLabel('文件密级',{exact:false}).first().selectOption('INTERNAL')
  await owner.getByRole('checkbox',{name:'我已确认最终密级'}).check()
  await button(owner,'上传').click()
  await title(owner,fileName).waitFor()

  // 监听一次明确触发的翻页或预览。核对可解码的图片及服务返回，不记录原始链接。
  async function preview(page, action, number) {
    const wait = page.waitForResponse(reply => new URL(reply.url()).pathname.endsWith('/preview'))
    await button(page,action).click()
    const reply = await wait
    assert.equal(reply.status(),200)
    await page.getByText('第 ' + number + ' / 2 页',{exact:true}).waitFor()
    const image = page.locator('.preview-image')
    await image.evaluate(el => el.decode())
    assert(await image.evaluate(el => el.naturalHeight > el.naturalWidth && el.naturalWidth > 500))
    assert.equal(reply.headers()['x-preview-page'], String(number))
    if (action === '预览分享文件') return // 分享图片允许叠加水印，不按原图柱宽核对。
    // 以 1 像素对应 1 个 PDF 点读取首根柱的中线。只返回黑色像素数，避免把预览图写出浏览器。
    // 这也能识别仅页码变化而图片未替换的情况，不依赖引擎能否回读禁用缓存的响应体。
    return image.evaluate(el => {
      const canvas = document.createElement('canvas')
      canvas.width = 595
      canvas.height = 842
      const pen = canvas.getContext('2d')
      pen.drawImage(el, 0, 0, canvas.width, canvas.height)
      const line = pen.getImageData(0, 144, canvas.width, 1).data
      let length = 0
      for (let i = 0; i < line.length; i += 4) if (line[i] < 128 && line[i+3] > 128) length++
      return length
    })
  }
  stage = 'pdf_first'
  const first = await preview(owner,'查看正文',1)
  const zoom = owner.getByLabel('预览缩放')
  await owner.setViewportSize({width:320,height:844})
  await zoom.selectOption('200')
  const viewport = owner.getByRole('region',{name:'文件预览内容',exact:true})
  assert(await viewport.evaluate(el => el.scrollWidth >= el.clientWidth * 1.95))
  assert(await owner.evaluate(() => document.documentElement.scrollWidth <= innerWidth+1))
  stage = 'pdf_next'
  const second = await preview(owner,'下一页',2)
  assert(Math.abs(first - 150) <= 1)
  assert(Math.abs(second - 225) <= 1)
  assert.equal(await zoom.inputValue(),'200')
  assert(await viewport.evaluate(el => el.scrollLeft === 0 && el.scrollTop === 0))
  assert.equal(await preview(owner,'上一页',1),first)
  await viewport.press('Escape')
  assert.equal(await owner.locator('.preview-image').count(),0)
  assert(await button(owner,'查看正文').evaluate(el => document.activeElement === el))
  await owner.setViewportSize({width:1440,height:960})

  stage = 'pdf_share'
  const form = owner.locator('#share-create')
  await button(form,'设置限时邀请').click()
  await form.getByRole('checkbox',{name:/^商科任课教师 · M/}).check()
  await button(form,'创建分享').click()
  const invite = new URL(await form.getByLabel('一次性显示的分享链接').inputValue())
  assert(invite.origin === origin && invite.pathname === '/s')
  await reader.goto(invite.href)
  await button(reader,'领取访问权限').click()
  await preview(reader,'预览分享文件',1)
  assert.equal(await button(reader,'下载分享文件').count(),0)
  stage = 'pdf_revision'
  await button(owner,'上传新版本').click()
  await owner.locator('.version-form input[type=file]').setInputFiles(fixtures[1])
  await owner.getByLabel('已核对权限和分享影响').check()
  await button(owner,'确认上传新版本').click()
  await owner.getByText(/已生成版本 2/).waitFor()
  const revised = await preview(owner,'查看正文',1)
  assert(Math.abs(revised - 175) <= 1)
  assert.equal(await zoom.inputValue(),'width')
  stage = 'pdf_old_page'
  const wait = reader.waitForResponse(reply => new URL(reply.url()).pathname.endsWith('/preview'))
  await button(reader,'下一页').click()
  const denial = await wait
  assert.equal(denial.status(),410)
  assert.equal((await denial.json()).code,'SHARE_UNAVAILABLE')
  assert(!denial.headers()['content-type']?.startsWith('image/'))
  await reader.locator('main [role=alert]').first().waitFor()
  assert.equal(await reader.locator('.preview-image').count(),0)
  assert.equal(await button(reader,'下一页').count(),0)
  await owner.goto(previous)
  await title(owner,'采购报价复核.txt').waitFor()
}

/**
 * 同时核对目录接口和成员页面。用通用教师服务作为对照，避免粗略拦截标题中的“教师”二字。
 * 仅抓取合成目录本身，不截图会话、外部页面、浏览器地址，也不实际提交问题。
 */
async function exerciseCampusCatalog() {
  const page = await workspace('applicant','我的申请')
  stage = 'catalog_response'
  const result = page.waitForResponse('**/knowledge-bases/hutb-public/topics')
  await link(page,'湖南工商大学知识库').click()
  const response = await result
  assert.equal(response.status(),200)
  const items = await response.json()
  assert.equal(items.length,14)
  assert.equal(new Set(items.map(x => x.topic)).size,7)
  assert(!/示例甲|示例乙|公开师资/.test(JSON.stringify(items)))
  stage = 'catalog_page'
  const list = page.getByRole('region',{name:'可查资料'})
  await list.getByText('14 份资料 · 7 个主题',{exact:true}).waitFor()
  assert.equal(await list.locator('select option').count(),8)
  if (folder) await list.screenshot({path:resolve(folder,'member-catalog.png'),animations:'disabled'})
  const visible = []
  for (const expected of [5,5,4]) {
    assert.equal(await list.getByRole('button',{name:/^填入示例问题/}).count(),expected)
    visible.push(...await list.getByRole('link').allTextContents())
    assert(!/示例甲|示例乙|公开师资/.test(await list.innerText()))
    if (expected === 5) await button(list,'下一页').click()
  }
  assert.deepEqual(visible,items.map(x => x.title))
  stage = 'catalog_search'
  const search = list.getByLabel('查找资料')
  await search.fill('公开师资')
  await list.getByText('没有符合条件的资料。').waitFor()
  await search.fill('教师')
  await list.getByText('找到 1 份资料').waitFor()
  await link(list,'教师校园网服务').waitFor()
  await list.getByRole('button',{name:/^填入示例问题/}).click()
  assert.equal(await page.getByLabel('问题',{exact:true}).inputValue(),'教师如何连接校园网？')
  assert.deepEqual(failures,[])
}

/** 在同一文件中上传两版合成对账单，核对页面差异，再由审计员逐条匹配请求号和版本号。 */
async function exerciseXlsx(owner, auditor) {
  stage = 'xlsx_upload'
  const name = '合成收货对账单.xlsx'
  const fixture = buffer => ({ name, mimeType: kind + '.sheet', buffer })
  await link(owner, '文件工作台').click()
  await button(owner, '上传文件').click()
  await owner.locator('#upload-panel input[type=file]').setInputFiles(fixture(await workbook(baseline)))
  await owner.getByLabel('文件密级', { exact: false }).first().selectOption('INTERNAL')
  await owner.getByRole('checkbox', { name: '我已确认最终密级' }).check()
  await button(owner, '上传').click()
  await title(owner, name).waitFor()
  const fileId = new URL(owner.url()).pathname.split('/').at(-1)
  stage = 'xlsx_append'
  await button(owner, '上传新版本').click()
  await owner.locator('.version-form input[type=file]').setInputFiles(fixture(await workbook(revision, true)))
  await owner.getByLabel('已核对权限和分享影响').check()
  await button(owner, '确认上传新版本').click()
  await owner.getByText(/已生成版本 2/).waitFor()
  stage = 'xlsx_compare'
  await button(owner, '查看版本').click()
  const versions = [await owner.getByLabel('基准版本').inputValue(), await owner.getByLabel('对照版本').inputValue()]
  assert.notEqual(versions[0], versions[1])
  const deliveries = versions.map(id => owner.waitForResponse('**/files/' + fileId + '/versions/' + id + '/download'))
  await button(owner, '开始核对').click()
  await owner.getByText('新增 1 · 删除 1 · 改动 1 · 未变 1').waitFor()
  const responses = await Promise.all(deliveries)
  assert(responses.every(response => response.status() === 200))
  const requests = responses.map(response => response.headers()['x-request-id'])
  assert(requests.every(Boolean) && requests[0] !== requests[1])
  stage = 'xlsx_audit'
  await link(auditor, '事件检索').click()
  await title(auditor, '事件检索').waitFor()
  await auditor.getByLabel('检索审计记录').fill(fileId)
  const records = auditor.waitForResponse(reply => {
    const url = new URL(reply.url())
    return url.pathname.endsWith('/audit-events') && url.searchParams.get('q') === fileId
  })
  await button(auditor, '检索').click()
  const { items } = await (await records).json()
  const entries = items.filter(event => event.action === 'FILE_VERSION_DOWNLOAD' && event.targetId === fileId)
  assert.equal(entries.length, 2)
  versions.forEach((id, i) => assert(entries.some(event => event.outcome === 'SUCCESS'
    && event.versionId === id && event.requestId === requests[i])))
}

async function run() {
  if (catalog) return exerciseCampusCatalog()
  const owner = await workspace('owner','文件工作台')
  stage = 'seed'
  assert.equal(await owner.locator('.file-list .file-name').count(), 8)
  await workspace('applicant','我的申请')
  await workspace('admin','审批工作台')
  await workspace('auditor','审计概览')
  await workspace('superadmin','角色与权限')
  const fileId = await exerciseFile(owner, pages.applicant, pages.admin)
  await exerciseAudit(pages.auditor, pages.admin, fileId)
  await exerciseSharing(owner, pages.applicant, pages.admin, pages.auditor)
  await exercisePdf(owner, pages.applicant)
  // 角色调整只在本轮临时数据库中执行。隐藏分享菜单不应导致文件授权消失。
  const manager = pages.superadmin
  stage = 'policy_preview'
  await manager.getByRole('button', { name: /^教务资料员/ }).click()
  const shares = manager.getByRole('checkbox', { name: '我的分享', exact: true })
  await shares.uncheck()
  await button(manager,'预览影响').click()
  await manager.getByText('成员的实际业务权限不变。').waitFor()
  await manager.getByText('没有已发出的分享会被终止。').waitFor()
  await manager.getByText('没有待审批的分享申请会被关闭。').waitFor()
  stage = 'policy_save'
  await button(manager,'确认保存').click()
  await manager.getByText('教务资料员的配置已保存。').waitFor()
  await owner.reload()
  await title(owner,'采购报价复核.txt').waitFor()
  assert.equal(await link(owner,'我的分享').count(),0)
  await button(owner,'查看正文').click()
  await owner.getByText('合成报价 第1版').waitFor()
  await exerciseUploadQueue(owner, pages.applicant)
  await exerciseXlsx(owner, pages.auditor)
  stage = 'uncaught'
  assert.deepEqual(failures, [])
}
try {
  const engine = process.env.MIYU_BROWSER_ENGINE ?? 'firefox'
  assert(['firefox', 'chromium', 'webkit'].includes(engine))
  browser = await ({firefox, chromium, webkit})[engine].launch()
  await run()
  process.stdout.write('passed')
} catch (error) {
  if (stage.startsWith('folder_') && folder) await capture(pages.owner,'folder-error').catch(() => {})
  // 失败时只写测试脚本行号和步骤。不能序列化异常、浏览器状态或地址。
  const line = error.stack?.match(/verify-workspace\.mjs:(\d+):/)?.[1] ?? '0'
  process.stdout.write(stage + '_' + line)
  process.exitCode = 1
} finally { await browser?.close() }
