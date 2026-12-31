/**
 * 由一次性工作台通过标准输入传入随机端口和当前场景使用的合成会话。所有业务操作、
 * 凭据轮换及附件均由真实 HTTPS 服务处理。失败仅返回静态的步骤标识。
 */
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { readFileSync, writeFileSync } from 'node:fs'

const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const { port, roles } = JSON.parse(readFileSync(0, 'utf8'))
assert(Number.isSafeInteger(port) && port > 1024 && port <= 65535)
const origin = 'https://127.0.0.1:' + port
const folder = '@@TARGET@@'
let stage = 'launch'
let browser
const failures = []
const pages = {}
const button = (page, name) => page.getByRole('button', { name, exact: true })
const link = (page, name) => page.getByRole('link', { name, exact: true })
const title = (page, name) => page.getByRole('heading', { name, exact: true, level: 1 })
async function workspace(key, heading) {
  stage = 'open_' + key
  const context = await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1440, height: 960 },
    locale: 'zh-CN', timezoneId: 'Asia/Shanghai', reducedMotion: 'reduce' })
  // 仅信任此临时进程的回环入口。浏览器沙盒不访问真实站点，证书链另由传输专项验证。
  await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
  await context.addCookies([{ name: 'refreshToken', value: roles[key], domain: '127.0.0.1', path: '/api/v1/auth',
    httpOnly: true, secure: true, sameSite: 'Lax' }])
  const page = pages[key] = await context.newPage()
  page.setDefaultTimeout(12000)
  page.on('pageerror', () => failures.push('script'))
  page.on('response', response => { if (response.status() >= 500) failures.push('server') })
  await page.goto(origin + '/')
  await title(page, heading).waitFor()
  return page
}

const proof = { mode: 'AUTOMATED_BROWSER', authentication: 'TEST_FIXTURE_REFRESH', browser: 'firefox',
  certificateCheck: 'SEPARATE_JAVA_TEST', approvals: [], revocations: [], logout: [] }

/** 限定在本实例已知路径，动作与监听同时启动。错误只返回当前步骤和行号。 */
async function act(page, suffix, method, status, control) {
  const [res] = await Promise.all([page.waitForResponse(r => r.request().method() === method &&
    new URL(r.url()).pathname.endsWith(suffix)), control.click()])
  assert.equal(res.status(), status)
  return res
}

/** 只截图合成申请、收件结果及审计摘要。屏蔽登录、链接和交付字段，禁止整页截图。 */
async function capture(node, key) {
  assert.equal(await node.locator('input:visible, textarea:visible, #account-menu').count(), 0)
  assert(!/https?:|验证码|口令|刷新凭据/i.test(await node.innerText()))
  await node.screenshot({ path: resolve(folder, 'flow-' + key + '.png'), animations: 'disabled' })
}

/** 申请资格与文件密级一同提交。页面确认前不得上传，详情必须对应服务端刚生成的文件。 */
async function upload(owner) {
  stage = 'fixture'
  await owner.goto(origin + '/employee?scope=PERSONAL')
  await button(owner, '上传文件').click()
  const panel = owner.getByRole('region', { name: '上传文件', exact: true })
  await panel.getByText(/单个文件上限/).waitFor()
  await panel.getByText('合成样例与分级建议', { exact: true }).click()
  await panel.getByRole('group', { name: '本机模型（仅合成 TXT）' }).waitFor()
  await panel.getByLabel(/^合成 TXT 样例/).selectOption('PUBLIC_NOTICE')
  const sample = await act(owner, '/file-classification-fixtures/PUBLIC_NOTICE', 'GET', 200, button(panel, '载入合成 TXT'))
  const source = Buffer.from((await sample.json()).text, 'utf8')
  const loaded = panel.getByText(/^已载入 .*\.txt$/)
  await loaded.waitFor()
  const name = (await loaded.textContent()).trim().slice('已载入 '.length)
  stage = 'classify'
  const response = await act(owner, '/file-classification-suggestions', 'POST', 200, button(panel, '用本机模型分析'))
  const data = await response.json()
  assert.equal(data.source, 'LOCAL_MODEL')
  assert.deepEqual(response.request().postDataJSON(), { fixtureId: 'PUBLIC_NOTICE' })
  await panel.getByText('建议密级 公开', { exact: true }).waitFor()
  await button(panel, '采用建议').click()
  const level = panel.getByLabel(/^文件密级/)
  assert.equal(await level.inputValue(), 'PUBLIC')
  // 选择比公开建议更严的内部级，以同一份合成文件核对直发与恢复；机密文件另走审批专场。
  await level.selectOption('INTERNAL')
  const submit = button(panel, '上传')
  assert(await submit.isDisabled())
  await panel.getByRole('checkbox', {name:'我已确认最终密级'}).check()
  const candidate = owner.locator('#designated-applicant option').filter({hasText:'商科任课教师'})
  await candidate.waitFor({state:'attached'})
  await owner.locator('#designated-applicant').selectOption(await candidate.getAttribute('value'))
  stage = 'save'
  const receipt = await act(owner, '/api/v1/files', 'POST', 201, submit)
  const file = await receipt.json()
  assert.equal(file.name, name)
  assert.equal(file.securityLevel, 'INTERNAL')
  assert(receipt.request().postDataBuffer().includes(Buffer.from(data.requestId)))
  await title(owner, name).waitFor()
  await owner.locator('.designated').getByText(/^商科任课教师 · M/).waitFor()
  const address = await owner.getByLabel('申请入口链接').inputValue()
  assert(address === owner.url())
  await owner.locator('.protection summary').click()
  const id = await owner.getByLabel('文件编号', {exact:true}).inputValue()
  assert(id && id === file.id && id === new URL(address).pathname.split('/').at(-1))
  await owner.locator('.protection summary').click()
  proof.upload = {fixture:'PUBLIC_NOTICE', adopted:'PUBLIC', confirmed:file.securityLevel, linked:true, status:receipt.status()}
  assert(file.currentVersionId)
  return {id, name, address, source, versionId: file.currentVersionId}
}

/** 两次只申请单个动作。按批准响应确认两份独立授权，撤销时再次核对。 */
async function approve(reader, approver, file, action) {
  stage = 'apply_' + action.toLowerCase()
  if (action === 'VIEW') {
    await reader.goto(file.address)
    await reader.getByLabel('申请权限').selectOption('VIEW')
  } else {
    await reader.getByRole('heading', {name:'申请下载权限'}).waitFor()
  }
  await reader.getByLabel('申请理由').fill(action === 'VIEW' ? '核对合成通知正文' : '归档已复核的合成通知')
  const creation = await act(reader, '/files/' + file.id + '/access-requests', 'POST', 201, button(reader,'提交申请'))
  const request = await creation.json()
  assert.deepEqual(request.permissions, [action])
  assert.deepEqual(request.proposedPermissions, [action])
  assert.deepEqual(request.grantedPermissions, [])
  assert.equal(request.status, 'PENDING')
  assert.equal(request.fileId, file.id)
  await reader.locator('#progress-title').waitFor()
  stage = 'approve_' + action.toLowerCase()
  await approver.goto(origin + '/admin?status=PENDING')
  const queue = approver.getByRole('region', {name:'待处理队列'})
  await queue.getByText(file.name, {exact:true}).waitFor()
  await queue.getByRole('button', {name:/^其他期限，/}).click()
  await queue.locator('#approval-options select').selectOption('3')
  await capture(queue, 'approval-' + action.toLowerCase())
  const decision = await act(approver, '/access-requests/' + request.id + '/decisions', 'POST', 200, button(queue,'确认批准'))
  const grant = await decision.json()
  assert.equal(grant.status, 'APPROVED')
  assert.equal(grant.id, request.id)
  assert(grant.aclId && grant.fileId === file.id)
  assert.deepEqual(grant.permissions, [action])
  assert.deepEqual(decision.request().postDataJSON().expectedGrantPermissions, [action])
  assert.deepEqual(grant.grantedPermissions, [action])
  assert.deepEqual(grant.proposedPermissions, [])
  await approver.locator('.success-notice').waitFor()
  proof.approvals.push({permissions:grant.permissions, requested:creation.status(), approved:decision.status()})
  await reader.reload()
  await title(reader,file.name).waitFor()
  return grant
}

/** 下载只在临时浏览器中读取，比对正文和两次下载后删除。 */
async function download(page, control) {
  const [item] = await Promise.all([page.waitForEvent('download'), control.click()])
  const bytes = readFileSync(await item.path())
  await item.delete()
  assert(bytes.length > 0)
  return bytes
}

async function revoke(owner, grant, label) {
  stage = 'revoke_' + grant.permissions[0].toLowerCase()
  const row = owner.getByRole('listitem').filter({has:owner.getByText(label + ' · 有效', {exact:true})})
  await button(row,'撤销授权').click()
  const removed = await act(owner, '/files/' + grant.fileId + '/acl/' + grant.aclId, 'DELETE', 204, button(row,'确认撤销授权'))
  await row.waitFor({state:'hidden'})
  await owner.getByText(/的这项授权。其他授权/).waitFor()
  proof.revocations.push({permissions:grant.permissions, matchedApproval:true, status:removed.status()})
}

/** 保留原教师页面，先撤掉全部直接授权，再分别测试旧按钮、刷新、独立邀请及已领取入口。 */
async function sharing(owner, reader, file, view, downloadGrant, bytes) {
  stage = 'invite'
  await button(owner,'刷新权限').click()
  await owner.getByText('下载 · 有效',{exact:true}).waitFor()
  const form = owner.getByRole('region',{name:'创建指定收件人分享'})
  await button(form,'设置限时邀请').click()
  await form.getByRole('checkbox',{name:/^商科任课教师 · M/}).check()
  await form.getByLabel('分享权限').selectOption('DOWNLOAD')
  await form.getByLabel('最多领取次数').fill('1')
  // 只在内存核对请求中的版本和操作编号，不把一次性链接或请求体带入验收记录。
  const issued = await act(owner, '/api/v1/shares', 'POST', 201, button(form,'创建分享'))
  const submitted = issued.request().postDataJSON()
  assert(submitted.expectedCurrentVersionId === file.versionId && submitted.fileId === file.id)
  assert(/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(submitted.operationId))
  const field = form.getByLabel('一次性显示的分享链接')
  await field.waitFor()
  const invite = new URL(await field.inputValue())
  assert(invite.origin === origin && invite.pathname === '/s' && invite.hash.length > 1)
  await revoke(owner, downloadGrant, '下载')
  await revoke(owner, view, '查看')
  stage = 'old_page'
  const denied = await act(reader, '/files/' + file.id + '/download', 'GET', 403, button(reader,'下载文件'))
  await reader.getByLabel('申请权限').waitFor()
  await reader.reload()
  await reader.getByLabel('申请权限').waitFor()
  assert.equal(await button(reader,'下载文件').count(),0)
  assert.equal(await button(reader,'查看正文').count(),0)
  assert.equal(await reader.locator('.preview-text').count(),0)
  stage = 'claim'
  await reader.goto(invite.href)
  await button(reader,'领取访问权限').click()
  await title(reader,file.name).waitFor()
  const inbox = reader.getByRole('region', {name:'受邀分享'})
  const shared = await download(reader, button(inbox,'下载分享文件'))
  assert(shared.equals(bytes))
  await inbox.getByText('附件下载已开始。').waitFor()
  await capture(inbox, 'invite-allowed')
  stage = 'retire'
  await link(owner,'我的分享').click()
  const record = owner.getByRole('listitem').filter({hasText:file.name}).filter({hasText:'允许下载'})
  await record.getByRole('button',{name:/^管理分享/}).click()
  await button(owner,'撤销整条分享').click()
  await button(owner,'确认撤销整条分享').click()
  await owner.getByText('整条分享已撤销。').waitFor()
  const retired = await act(reader, '/download', 'GET', 410, button(inbox,'下载分享文件'))
  await inbox.getByRole('alert').waitFor()
  assert.equal(await button(inbox,'下载分享文件').count(),0)
  await capture(inbox, 'invite-revoked')
  proof.sharing = {oldDownload:denied.status(), freshViewAndDownloadAbsent:true, maxClaims:1,
    independentDownloadBytesMatch:true, claimedDownloadAfterRevocation:retired.status(), downloadRemoved:true}
}

/** 只使用详情页显示的业务编号检索。联合核对响应数据、屏幕行和导出范围，取消后无导出请求。 */
async function audit(auditor, file, grants) {
  stage = 'audit'
  let exports = 0
  auditor.on('request', r => { if (new URL(r.url()).pathname.endsWith('/audit-events/export')) exports++ })
  await link(auditor,'事件检索').click()
  await title(auditor,'事件检索').waitFor()
  const csv = button(auditor,'导出 CSV')
  await csv.waitFor()
  await auditor.getByLabel('检索审计记录').fill(file.id)
  await auditor.getByText('筛选条件有修改，请先检索。').waitFor()
  assert(await csv.isDisabled())
  const [response] = await Promise.all([auditor.waitForResponse(r =>
    new URL(r.url()).pathname.endsWith('/audit-events') && new URL(r.url()).searchParams.get('q') === file.id),
    button(auditor,'检索').click()])
  const {items, total} = await response.json()
  assert.equal(total, items.length)
  assert(items.every(item => item.targetId === file.id))
  const rows = auditor.locator('.audit-table tbody tr')
  const denied = rows.filter({hasText:'下载文件'}).filter({hasText:'授权已撤销'})
  await denied.waitFor()
  assert.equal(await rows.filter({hasText:'批准权限申请'}).count(),2)
  assert.equal(await rows.filter({hasText:'撤销文件授权'}).count(),2)
  const matches = (action, outcome) => items.filter(i => i.action === action && i.outcome === outcome)
  const approved = matches('ACCESS_REQUEST_APPROVED','SUCCESS')
  const revoked = matches('ACL_REVOKED','SUCCESS')
  assert(grants.every(g => approved.some(a => a.accessRequestId === g.id && a.aclId === g.aclId)))
  assert(grants.every(g => revoked.some(a => a.aclId === g.aclId)))
  assert(matches('FILE_DOWNLOAD','DENIED').some(i => i.reasonCode === 'ACL_REVOKED'))
  // 页面与接口按同一序号配对。逐行比对时间、角色和处理结果，再用时间正序核对关键业务动作。
  const visible = await rows.evaluateAll(entries => entries.map(row => ({
    time:row.querySelector('time')?.dateTime,
    actor:row.querySelector('.actor')?.innerText,
    result:row.querySelector('.outcome')?.dataset.value
  })))
  assert.equal(visible.length,total)
  for (const [n, item] of items.entries()) {
    // 文件可异步建立正文索引，不能要求系统任务展示员工姓名。其余动作仍须与操作者逐笔相符。
    const actor = item.action === 'FILE_INDEX_LOCAL' ? '系统自动处理' : item.actorName
    if (item.action === 'FILE_INDEX_LOCAL') assert(!item.actorName && !item.actorId)
    assert(actor && visible[n].actor.includes(actor))
    assert.equal(visible[n].time, item.occurredAt)
    assert.equal(visible[n].result, item.outcome)
    if (n > 0) assert(Date.parse(item.occurredAt) <= Date.parse(items[n-1].occurredAt))
  }
  stage = 'audit_order'
  const sequence = [
    ['FILE_UPLOAD','教务资料员'], ['ACCESS_REQUEST_SUBMITTED','商科任课教师'],
    ['ACCESS_REQUEST_APPROVED','学院审批员'], ['FILE_PREVIEW','商科任课教师'],
    ['ACCESS_REQUEST_SUBMITTED','商科任课教师'], ['ACCESS_REQUEST_APPROVED','学院审批员'],
    ['FILE_DOWNLOAD','商科任课教师'], ['SHARE_CREATED','教务资料员'],
    ['ACL_REVOKED','教务资料员'], ['ACL_REVOKED','教务资料员'],
    ['FILE_DOWNLOAD','商科任课教师','DENIED'], ['SHARE_REDEEM','商科任课教师'],
    ['SHARE_DOWNLOAD','商科任课教师'], ['SHARE_REVOKED','教务资料员'],
    ['SHARE_DOWNLOAD','商科任课教师','DENIED']
  ]
  const checked = [...items].reverse().filter(i => sequence.some(([action]) => action === i.action))
  assert.equal(checked.length,sequence.length)
  for (const [n, [action, actor, result = 'SUCCESS']] of sequence.entries()) {
    stage = 'event_' + n
    assert.deepEqual([checked[n].action,checked[n].actorName,checked[n].outcome],[action,actor,result])
  }
  assert(checked.filter(i => i.action.startsWith('SHARE_')).every(i => i.shareId && i.shareId === checked[7].shareId))
  await capture(rows.filter({hasText:'下载分享文件'}).filter({hasText:'已拒绝'}), 'audit-share-denied')
  await capture(denied, 'audit-denied')
  stage = 'range'
  await csv.click()
  const range = auditor.getByRole('region',{name:'核对导出范围'})
  await range.getByText('已按关键词筛选 · 当前 ' + total + ' 条').waitFor()
  await capture(range, 'export-range')
  await button(range,'取消').click()
  await range.waitFor({state:'hidden'})
  await auditor.waitForLoadState('networkidle')
  assert.equal(exports,0)
  proof.audit = {total, sameFile:true, approved:approved.length, revoked:revoked.length,
    matchedRows:visible.length, sameInvitation:true, sequence:checked.map(i => ({
      action:i.action, outcome:i.outcome, role:i.actorName, occurredAt:i.occurredAt
    })),
    grantsMatched:true, directDenials:matches('FILE_DOWNLOAD','DENIED').length,
    shareDenials:matches('SHARE_DOWNLOAD','DENIED').length, exportScopeMatched:true,
    exportCancelled:true, exportRequests:exports}
}

/** 注销后在同一浏览器执行一次历史回退，再刷新，确认原有工作区未重新挂载。 */
async function logout(key, page) {
  stage = 'logout_' + key
  const res = await act(page, '/auth/logout', 'POST', 204, button(page,'退出登录'))
  const login = page.locator('.sign-in-action')
  await login.waitFor()
  assert.equal((await page.context().cookies()).filter(c => c.name === 'refreshToken').length,0)
  await page.goBack()
  await page.waitForLoadState('networkidle')
  await login.waitFor()
  assert.equal(await page.locator('#account-menu').count(),0)
  await page.reload()
  await login.waitFor()
  assert.equal(await page.locator('#account-menu').count(),0)
  proof.logout.push({role:key, status:res.status(), cookieRemoved:true, backShowsLogin:true, reloadShowsLogin:true})
}

try {
  browser = await firefox.launch()
  proof.version = browser.version()
  const owner = await workspace('owner','文件工作台')
  const reader = await workspace('applicant','我的申请')
  const approver = await workspace('admin','审批工作台')
  const auditor = await workspace('auditor','审计概览')
  const manager = await workspace('superadmin','角色与权限')
  await manager.goto(origin + '/auditor')
  await manager.locator('.audit-table tbody tr').first().waitFor()
  // 校园平台管理员保留导出，学院审批员可检索但不可导出。两者均不实际提交。
  await button(manager,'导出 CSV').waitFor()
  await approver.goto(origin + '/auditor')
  await approver.locator('.audit-table tbody tr').first().waitFor()
  assert.equal(await button(approver,'导出 CSV').count(),0)
  proof.exportVisibility = {superadmin:true, admin:false}
  const file = await upload(owner)
  const view = await approve(reader, approver, file, 'VIEW')
  stage = 'preview'
  const preview = await act(reader, '/files/' + file.id + '/preview', 'GET', 200, button(reader,'查看正文'))
  const pane = reader.getByRole('region',{name:'文件预览内容',exact:true})
  await pane.waitFor()
  const text = await pane.locator('.preview-text').textContent()
  assert(text.trim().length > 0)
  assert.equal(await button(reader,'下载文件').count(),0)
  assert(await pane.evaluate(el => document.activeElement === el))
  await pane.press('Escape')
  assert(await button(reader,'查看正文').evaluate(el => document.activeElement === el))
  const info = reader.getByRole('region',{name:'文件信息',exact:true})
  await info.getByText(/ · 内部 · /).waitFor()
  await capture(info, 'view-only')
  const downloadGrant = await approve(reader, approver, file, 'DOWNLOAD')
  assert(view.aclId !== downloadGrant.aclId && view.id !== downloadGrant.id)
  stage = 'download'
  const bytes = await download(reader,button(reader,'下载文件'))
  assert.equal(bytes.toString('utf8').trim(),text.trim())
  assert(bytes.equals(file.source))
  proof.access = {preview:preview.status(), onlyViewDownloadButtonAbsent:true,
    separateGrants:true, previewMatchesDownload:true, originalBytesMatched:true, previewFocusReturned:true}
  await sharing(owner, reader, file, view, downloadGrant, bytes)
  await audit(auditor, file, [view,downloadGrant])
  for (const [key, page] of Object.entries(pages)) await logout(key,page)
  assert.deepEqual(failures,[])
  proof.pageErrorsAndServerErrors = failures.length
  writeFileSync(resolve(folder,'results.json'), JSON.stringify(proof), {mode:0o600})
  process.stdout.write('passed')
} catch (err) {
  const line = err.stack?.match(/verify-live-classification\.mjs:(\d+):/)?.[1] ?? '0'
  process.stdout.write(stage + '_' + line)
  process.exitCode = 1
} finally {
  await browser?.close()
}
