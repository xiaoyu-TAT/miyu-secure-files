/**
 * 真实企业协作。仅由隔离的 WorkspaceBrowserDrill 在空库下运行，持有各岗位的一次性会话。
 * 主要动作通过看得见的控件完成。没有下载按钮的场景另在同一浏览器上下文复核服务端拒绝。
 * 只向父进程写固定结果或步骤和行号，不打印异常正文、会话、预览内容和地址。
 */
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'

const { port, roles } = JSON.parse(readFileSync(0, 'utf8'))
assert(Number.isSafeInteger(port) && port > 1024 && port <= 65535)
const origin = 'https://127.0.0.1:' + port
const base = origin + '/api/v1'
const engines = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const engine = process.env.MIYU_BROWSER_ENGINE
const folder = process.env.MIYU_BROWSER_EVIDENCE_DIRECTORY
const filename = '合成采购对账说明.txt'
const reason = '财务核对合成样例，仅供本次在线预览'
const description = '采购对账会周五举行。参会同事请提前登录公司内网，按指引核对本月订单。'
const v1 = Buffer.from(description)
const v2 = Buffer.from('采购对账会周五举行。参会同事请提前登录公司内网，按指引核对本月订单。合成采购联系人。联系电话 １３８－００００－００００')
let browser
let step = 'launch'
let failures = 0
const button = (target, name) => target.getByRole('button', { name, exact: true })
const title = (page, name) => page.getByRole('heading', { name, exact: true, level: 1 })
const link = (target, name) => target.getByRole('link', { name, exact: true })
const tab = (width, height = 840) => ({ width, height })

async function signIn(key, heading) {
  step = 'login_' + key
  const context = await browser.newContext({
    ignoreHTTPSErrors: true, reducedMotion: 'reduce', locale: 'zh-CN', timezoneId: 'Asia/Shanghai',
    viewport: tab(1280, 800), serviceWorkers: 'block',
  })
  // 只允许访问本轮随机端口。会话经 HttpOnly Cookie 换取当前用户身份，绝不创建测试后门。
  await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
  await context.addCookies([{ name: 'refreshToken', value: roles[key], domain: '127.0.0.1', path: '/api/v1/auth',
    httpOnly: true, secure: true, sameSite: 'Lax' }])
  const page = await context.newPage()
  page.setDefaultTimeout(10000)
  page.on('pageerror', () => { failures++ })
  page.on('response', reply => { if (reply.status() >= 500) failures++ })
  await page.goto(origin + '/')
  await title(page, heading).waitFor()
  return page
}

/** 控制台和报告不持有原始请求。监听先于操作注册，避免本地快速回执先一步完成。 */
async function act(page, method, path, expected, trigger) {
  const [reply] = await Promise.all([
    page.waitForResponse(response => {
      const url = new URL(response.url())
      return url.origin === origin && url.pathname === '/api/v1' + path && response.request().method() === method
    }), trigger(),
  ])
  assert.equal(reply.status(), expected)
  return reply
}

async function reminder(page, label) {
  await button(page, '协作提醒').click()
  const dialog = page.getByRole('dialog', { name: '协作提醒' })
  await dialog.getByRole('button', { name: label }).click()
  await dialog.waitFor({ state: 'hidden' })
}

/** 截图只限不含分享原始链接、令牌、正文和账号菜单的合成业务区块。 */
async function inspect(page, section, name) {
  await section.waitFor()
  await page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done))))
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1))
  assert(await section.evaluate(el => {
    const { left, right } = el.getBoundingClientRect()
    return left >= -1 && right <= innerWidth + 1 && el.scrollWidth <= el.clientWidth + 1
  }))
  if (!folder) return
  assert.equal(await section.locator('input[type=password],input[readonly],img,canvas').count(), 0)
  await section.screenshot({ path: resolve(folder, 'enterprise-' + name + '.png'), animations: 'disabled' })
}

async function download(page, label, path) {
  const [received, reply] = await Promise.all([
    page.waitForEvent('download'), act(page, 'GET', path, 200, () => button(page, label).click()),
  ])
  try {
    assert.equal(await received.failure(), null)
    assert.deepEqual(readFileSync(await received.path()), v1)
  } finally { await received.delete() }
  return reply
}

/**
 * 仅重用本人刚才通过正常流程取得的请求头。目标为同一合成文件的已知下载入口，禁止重定向。
 * 浏览器已经点击过的旧入口即使消失也要再检查。断言拒绝码及响应类型，避免只验证按钮。
 */
async function refused(page, previous, path, expected) {
  assert(path.startsWith('/files/') || path.startsWith('/public/shares/inbox.'))
  const headers = await previous.request().allHeaders()
  assert(headers.authorization)
  const identity = { authorization: headers.authorization }
  if (path.startsWith('/public/shares/')) {
    assert(headers['x-share-ticket'])
    identity['x-share-ticket'] = headers['x-share-ticket']
  }
  const reply = await page.request.get(base + path, { headers: identity, maxRedirects: 0 })
  try {
    assert.equal(reply.status(), expected)
    assert(!reply.headers()['content-disposition'])
    assert((await reply.json()).code)
  } finally { await reply.dispose() }
}

/**
 * 同一笔采购交接实测三次搜索。协作成员获批后能按正文找文件，升密后原授权失效，
 * 再用原问题只能看到空范围。所有者从来源页主动换版，不能把自己的新回执误判成他人操作。
 * 查询和摘录仅在内存比对，取证只记录状态。只有索引仍在准备时才重查本地结果。
 */
async function findOrder(page, file, phase) {
  step = 'search_' + phase
  const gone = phase === 'after'
  const question = '本月订单该怎么核对'
  assert(!filename.includes('订单'))
  const previous = page.url()
  if (gone) await link(page, '授权给我的').click()
  await page.getByTestId('enterprise-search-trigger').click()
  const panel = page.getByTestId('enterprise-search-dialog')
  await panel.getByRole('combobox', { name: '搜索范围' }).selectOption('READABLE')
  await panel.getByRole('textbox', { name: '关键词或问题' }).fill(question)
  assert(!(await panel.getByRole('checkbox', { name: '本次使用云端辅助' }).isChecked()))
  const deadline = Date.now() + 18000
  let result
  do {
    const response = await act(page, 'POST', '/enterprise-search/query', 200, () => button(panel, '搜索').click())
    result = await response.json()
    assert.equal(result.attempt, 'NONE')
    assert.equal(result.route, 'LOCAL')
    assert.equal(result.scopeCount, gone ? 0 : 1)
    assert.equal(result.reason, gone ? 'EMPTY_SCOPE' : 'LOCAL_SELECTED')
    if (gone || result.searchableCount === 1) break
    assert.equal(result.searchableCount, 0)
    assert(Date.now() < deadline)
    await new Promise(resolve => setTimeout(resolve, 250))
  } while (true)
  const rows = panel.getByTestId('enterprise-search-source')
  if (gone) {
    assert.equal(result.sources.length, 0)
    assert(!JSON.stringify(result).includes(filename))
    await panel.getByText(/这个范围内没有可读文件/).waitFor()
    assert.equal(await rows.count(), 0)
  } else {
    assert.equal(result.sources.length, 1)
    const source = result.sources[0]
    assert.equal(source.fileId, file.id)
    assert.equal(source.versionId, file.currentVersionId)
    assert.equal(source.versionNumber, 1)
    assert(source.excerpt.includes('本月订单'))
    await rows.getByText(/本月订单/).waitFor()
    if (phase === 'owner') {
      const resolved = await act(page, 'POST', '/enterprise-search/sources/resolve', 200,
        () => button(panel, '查看来源 1').click())
      assert.deepEqual(await resolved.json(), source)
      await page.waitForURL(url => url.searchParams.get('sourceVersion') === file.currentVersionId)
      await title(page, filename).waitFor()
      return
    }
  }
  await button(panel, '关闭搜索').click()
  if (gone) {
    // 检索前停留在邀请页。回到相同入口，下一步才能验证主管批准前确实没有可领取的邀请。
    step = 'search_back_to_invites'
    await page.goBack()
    await page.waitForURL(previous)
    await button(page, '刷新邀请').waitFor()
  }
}

async function firstVersion(owner, reader, manager) {
  step = 'upload'
  await button(owner, '上传文件').click()
  const panel = owner.locator('#upload-panel')
  await panel.locator('input[type=file]').setInputFiles({ name: filename, mimeType: 'text/plain', buffer: v1 })
  const advice = await act(owner, 'POST', '/file-level-advice', 200, () => button(panel, '检查并建议密级').click())
  assert.equal((await advice.json()).suggestedSecurityLevel, 'INTERNAL')
  await button(panel, '选用内部').click()
  await panel.getByLabel('我已确认最终密级').check()
  const candidate = owner.locator('#designated-applicant option').filter({ hasText: '协作成员' })
  await candidate.waitFor({ state: 'attached' })
  await owner.locator('#designated-applicant').selectOption(await candidate.getAttribute('value'))
  const result = await act(owner, 'POST', '/files', 201, () => button(owner, '上传').click())
  const file = await result.json()
  assert(file.currentVersionId && file.securityLevel === 'INTERNAL')
  await title(owner, filename).waitFor()

  step = 'request'
  await reminder(reader, /可申请的文件.*1 份/)
  const queue = reader.getByRole('region', { name: '可申请的文件' })
  await queue.getByRole('button', { name: /交接号 [\da-f]{8}$/i }).click()
  assert(!(await queue.innerText()).includes(filename))
  const form = queue.getByRole('form', { name: '提交交接申请' })
  await form.getByLabel('申请权限').selectOption({ label: '查看及下载' })
  await form.getByLabel('申请理由').fill('核对本期合成采购记录')
  await button(form, '提交申请').click()
  await reader.getByRole('region', { name: '申请进度' }).getByText('待审批', { exact: true }).waitFor()

  step = 'grant'
  await reminder(manager, /待我审批.*1 份/)
  await manager.getByRole('heading', { name: '待处理队列', exact: true }).waitFor()
  await manager.getByRole('button', { name: /^其他期限，合成采购对账说明\.txt，协作成员/ }).click()
  await manager.locator('#approval-options select').selectOption('3')
  await button(manager, '确认批准').click()
  await manager.locator('.success-notice').waitFor()
  await reminder(reader, /合成采购对账说明.*申请已批准/)
  const direct = await download(reader, '下载文件', '/files/' + file.id + '/download')
  return { file, direct }
}

async function chooseRecipient(owner, sensitive) {
  const form = owner.locator('#share-create')
  await button(form, sensitive ? '填写分享申请' : '设置限时邀请').click()
  await form.getByRole('checkbox', { name: /^协作成员 · M/ }).check()
  await form.getByLabel('分享权限').selectOption(sensitive ? 'PREVIEW' : 'DOWNLOAD')
  await form.getByLabel('最多领取次数').fill('2')
  if (sensitive) await form.getByLabel('分享用途（必填）').fill(reason)
  return form
}

/** 用户须先在站内查看，再明确领取。新邀请尚未领取时不应显示原文件名。 */
async function pickUp(reader, id, mode) {
  await reminder(reader, /收到的邀请.*1 份/)
  const cards = reader.getByRole('button', { name: /^查看邀请，/ })
  await cards.waitFor()
  assert.equal(await cards.count(), 1)
  assert((await cards.getAttribute('aria-label')).endsWith(id.slice(-8)))
  assert(!(await reader.locator('main').innerText()).includes(filename))
  await cards.click()
  const path = '/public/shares/inbox.' + id
  const claim = await act(reader, 'POST', path + '/sessions', 201, () => button(reader, '领取访问权限').click())
  const granted = await claim.json()
  assert(granted.fileName === filename && granted.permission === mode && granted.remainingClaims === 1)
  return path
}

async function changeVersion(owner, reader, file, direct) {
  step = 'direct_invite'
  const form = await chooseRecipient(owner, false)
  const result = await act(owner, 'POST', '/shares', 201, () => button(form, '创建分享').click())
  const invite = await result.json()
  assert.equal(invite.permission, 'DOWNLOAD')
  await form.getByText('指定收件人分享已创建。', { exact: true }).waitFor()
  // 只按站内邀请编号办理。旧链接从不复制、不进入历史，也不出现在截图里。
  step = 'initial_claim'
  const path = await pickUp(reader, invite.id, 'DOWNLOAD')
  const shared = await download(reader, '下载分享文件', path + '/download')

  step = 'new_version'
  await button(owner, '上传新版本').click()
  const change = owner.locator('.version-form')
  await change.locator('input[type=file]').setInputFiles({ name: filename, mimeType: 'text/plain', buffer: v2 })
  const advice = await act(owner, 'POST', '/file-level-advice', 200, () => button(change, '检查并建议密级').click())
  assert.equal((await advice.json()).suggestedSecurityLevel, 'CONFIDENTIAL')
  await button(change, '选用机密').click()
  await change.getByText(/原有文件授权将撤销/).waitFor()
  await change.getByLabel('已核对权限和分享影响').check()
  const response = await act(owner, 'POST', '/files/' + file.id + '/versions', 201,
    () => button(change, '确认上传新版本').click())
  const created = await response.json()
  assert.equal(created.number, 2)
  await owner.getByText(/已生成版本 2/).waitFor()
  assert.equal(new URL(owner.url()).searchParams.get('sourceVersion'), created.id)

  step = 'old_access_ended'
  await act(reader, 'GET', path + '/download', 410, () => button(reader, '下载分享文件').click())
  await button(reader, '下载分享文件').waitFor({ state: 'hidden' })
  await refused(reader, direct, '/files/' + file.id + '/download', 403)
  await refused(reader, direct, '/files/' + file.id + '/versions/' + file.currentVersionId + '/download', 403)
  await button(reader, '返回收到的邀请').click()
  await reader.getByText(/目前没有可领取的邀请/).waitFor()
  return { path, shared }
}

/**
 * V1 设定未来保留期，V2 读回同一个计划，再明确取消。读回时同时核对原截止与新版本，
 * 防止把换版误当成新的保留周期。此处不推进业务时钟，到点归档另由受控时钟专项验证。
 */
async function retentionPlan(owner, file, existing = null) {
  step = existing ? 'cancel_retention' : 'set_retention'
  const path = '/files/' + file.id + '/retention'
  const details = owner.locator('details.retention')
  const response = await act(owner, 'GET', path, 200, () => details.locator('summary').click())
  const plan = await response.json()
  assert.equal(plan.fileId, file.id)
  if (existing) {
    assert.notEqual(plan.versionId, file.currentVersionId)
    assert.equal(plan.revision, existing.revision)
    assert.equal(plan.retentionUntil, existing.retentionUntil)
    await button(details, '取消到期归档').click()
    const cancellation = await act(owner, 'PUT', path, 200, () => button(owner, '确认取消归档').click())
    const cancelled = await cancellation.json()
    assert(cancelled.revision === 2 && cancelled.versionId === plan.versionId && cancelled.retentionUntil === null)
    await details.getByText('已取消到期归档。').waitFor()
    return
  }
  assert(plan.revision === 0 && plan.retentionUntil === null && plan.versionId === file.currentVersionId)
  const day = new Date(Date.now() + 30 * 86400000).toISOString().slice(0, 10)
  await details.getByLabel('截止日期').fill(day)
  await details.getByLabel('截止时间').fill('17:05')
  await button(details, '设置保留期').click()
  await owner.getByRole('dialog', { name: '按这个时间归档？' }).getByText(/17:05/).waitFor()
  const result = await act(owner, 'PUT', path, 200, () => button(owner, '确认保留期').click())
  const saved = await result.json()
  assert(saved.revision === 1 && saved.versionId === plan.versionId)
  assert.equal(Date.parse(saved.retentionUntil), Date.parse(day + 'T17:05:00+08:00'))
  await details.getByText('保留期已更新。').waitFor()
  await details.locator('summary').click()
  return saved
}

/** 手机审批页先核对同一文件与用途，再看到真正的批复选项。确认前和确认后分别取证。 */
async function approve(manager, item) {
  const sharing = item.kind === 'SHARE'
  step = sharing ? 'approve_sensitive' : 'approve_level'
  await manager.setViewportSize(tab(320))
  await reminder(manager, /分享与密级待审.*1 份/)
  const region = manager.getByRole('region', { name: '待我处理的文件审批' })
  const row = region.getByRole('article')
  await row.getByText(item.reason, { exact: true }).waitFor()
  assert.equal(await row.count(), 1)
  assert((await row.innerText()).includes(filename))
  if (sharing) {
    await row.getByText('仅限预览', { exact: true }).waitFor()
    await row.getByText(/^协作成员 · M/).waitFor()
  } else {
    await row.getByText('机密 → 内部', { exact: true }).waitFor()
  }
  await button(row, sharing ? '批准分享' : '批准降密').click()
  await row.getByLabel('审批意见（选填）').fill('已核对演示用途及范围')
  await inspect(manager, row, sharing ? 'share-decision-320' : 'level-decision-320')
  const response = await act(manager, 'POST', '/file-reviews/' + item.id + '/decisions', 200,
    () => button(row, '确认批准').click())
  const approved = await response.json()
  assert(approved.id === item.id && approved.status === 'APPROVED' && approved.versionId === item.versionId)
  await region.getByRole('status').filter({ hasText: sharing ? /已批准分享.*仅限预览/ : /密级已调整为“内部”/ }).waitFor()
  await manager.setViewportSize(tab(1280, 800))
  return approved
}

async function audit(observer, item, approved) {
  step = 'audit_approval'
  await link(observer, '事件检索').click()
  const filter = observer.getByLabel('检索审计记录')
  await filter.fill(item.id)
  const [response] = await Promise.all([
    observer.waitForResponse(reply => {
      const address = new URL(reply.url())
      return address.pathname === '/api/v1/audit-events' && address.searchParams.get('q') === item.id
    }),
    button(observer, '检索').click(),
  ])
  assert.equal(response.status(), 200)
  const result = await response.json()
  assert.equal(result.total, 2)
  assert(result.items.every(event => event.fileReviewId === item.id && event.versionId === item.versionId))
  assert(result.items.some(event => event.action === 'SHARE_REVIEW_APPROVED' && event.shareId === approved.shareId))
  assert(result.items.some(event => event.action === 'SHARE_REVIEW_SUBMITTED' && !event.shareId))
  const table = observer.locator('table')
  await table.getByText('批准分享机密文件', { exact: true }).waitFor()
  await table.getByText('申请分享机密文件', { exact: true }).waitFor()
  assert(!(await table.innerText()).includes(reason))
}

/** 机密分享只有审批后可领取。实际渲染预览后，用同份短期资格核对下载拒绝。 */
async function sensitiveProcess(owner, reader, manager, observer, file) {
  step = 'propose_sensitive'
  const form = await chooseRecipient(owner, true)
  assert.equal(await button(form, '创建分享').count(), 0)
  const proposal = await act(owner, 'POST', '/share-reviews', 201, () => button(form, '提交分享申请').click())
  const review = await proposal.json()
  assert(review.fileId === file.id && review.versionId !== file.currentVersionId && review.versionNumber === 2)
  assert(review.reason === reason && review.kind === 'SHARE' && review.status === 'PENDING')
  assert(review.permission === 'PREVIEW' && review.invitees.length === 1 && review.shareId === null && !review.url)
  await form.getByText(/其他负责人批准后.*无需转发链接/).waitFor()
  assert.equal(await form.getByLabel('一次性显示的分享链接').count(), 0)
  step = 'invite_before_approval'
  const pending = await act(reader, 'GET', '/workspace/invitations', 200, () => button(reader, '刷新邀请').click())
  assert.equal((await pending.json()).total, 0)

  const approved = await approve(manager, review)
  assert(approved.shareId && approved.permission === review.permission && approved.expiresAt === review.expiresAt)
  assert.equal(approved.invitees[0].id, review.invitees[0].id)
  step = 'sensitive_claim'
  // 同一页的提醒入口也必须读取刚签发的邀请，不能要求用户重新登录。
  await reader.setViewportSize(tab(390))
  const path = await pickUp(reader, approved.shareId, 'PREVIEW')
  const preview = await act(reader, 'GET', path + '/preview', 200, () => button(reader, '预览分享文件').click())
  assert.equal(preview.headers()['content-type'], 'image/png')
  const image = reader.getByRole('img', { name: '分享文件预览' })
  await image.waitFor()
  await image.evaluate(item => item.decode())
  assert(await image.evaluate(item => item.naturalWidth > 0 && item.naturalHeight > 0))
  assert.equal(await button(reader, '下载分享文件').count(), 0)
  await refused(reader, preview, path + '/download', 403)
  await audit(observer, review, approved)

  step = 'lower_level'
  // 仅演示人工复核测试夹具中的模拟号码。受控回落不得复活第一次的授权或分享。
  const editor = owner.locator('.level-review')
  await editor.locator('summary').click()
  await editor.getByLabel('申请密级').selectOption('INTERNAL')
  await editor.getByLabel('申请理由').fill('已复核联系字段为合成样例，申请恢复内部演练范围')
  await button(editor, '核对降级申请').click()
  const lower = await act(owner, 'POST', '/files/' + file.id + '/classification-reviews', 201,
    () => button(owner, '提交降级申请').click())
  const level = await lower.json()
  assert(level.versionId === review.versionId && level.status === 'PENDING' && level.kind === 'DOWNGRADE')
  assert(level.securityLevel === 'CONFIDENTIAL' && level.targetLevel === 'INTERNAL')
  await editor.getByText(/批准前仍按“机密”管理/).waitFor()
  const outcome = await approve(manager, level)
  assert.equal(outcome.shareId, null)
}

try {
  assert(['firefox', 'chromium', 'webkit'].includes(engine))
  browser = await engines[engine].launch({ headless: true })
  const owner = await signIn('owner', '文件工作台')
  const reader = await signIn('applicant', '我的申请')
  const manager = await signIn('admin', '审批工作台')
  const observer = await signIn('auditor', '审计概览')
  const { file, direct } = await firstVersion(owner, reader, manager)
  await findOrder(reader, file, 'before')
  const plan = await retentionPlan(owner, file)
  await findOrder(owner, file, 'owner')
  const { path, shared } = await changeVersion(owner, reader, file, direct)
  await findOrder(reader, file, 'after')
  await retentionPlan(owner, file, plan)
  await sensitiveProcess(owner, reader, manager, observer, file)
  step = 'old_authority_after_downgrade'
  await refused(reader, direct, '/files/' + file.id + '/download', 403)
  await refused(reader, shared, path + '/download', 410)
  assert.equal(failures, 0)
  process.stdout.write('enterprise_passed')
} catch (error) {
  const line = error.stack?.match(/verify-enterprise\.mjs:(\d+):/)?.[1] ?? '0'
  process.stdout.write(step + '_' + line)
  process.exitCode = 1
} finally { await browser?.close() }
