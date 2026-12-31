/**
 * 仅加载本地构建产物和合成响应，Firefox 运行在非上海时区，验证输入与显示不随设备时区移动。
 * 逐次控制冲突、回执丢失与会话到期，不执行真实归档，不承担服务端权限或事务验证。
 */
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const origin = 'https://file-lifecycle.test'
const id = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0')
const createdAt = '2026-10-01T00:00:00Z'
const owner = { id: id(1), name: '合成文件所有者' }
const file = { id:id(3), kind:'FILE', name:'模拟业务汇总.txt', currentVersionId:id(4), versionNumber:2, owner,
  securityLevel:'CONFIDENTIAL', permissions:['VIEW','DOWNLOAD'], previewAvailable:true,
  encrypted:true, integrityStatus:'VERIFIED', sizeBytes:80, sha256:'1'.repeat(64), createdAt }
const url = '/files/' + file.id
const archivePath = '/employee?tab=archive'
const proposal = '已移除合同金额，仅保留部门汇总'
const target = '2093-03-08T09:05:00.000Z'
const hidden = '不应展示的异常响应'
const archives = Array.from({length:6}, (_, i) => ({ fileId:id(i+80),versionId:id(i+100),versionCount:3,totalBytes:240,destructionStatus:null,
  name:i === 0 ? '模拟' + 'A'.repeat(130) + '.txt' : '合成归档记录' + i + '.txt',
  securityLevel:'INTERNAL', versionNumber:3, retentionUntil:createdAt, archivedAt:'2026-10-01T00:00:09Z' }))
const errors = [], requests = [], writes = [], lookups = []
let role = owner, shares = false, expired = false, putMode = '', postMode = '', readMode = '', lookup = ''
let plan = { fileId:file.id, versionId:file.currentVersionId, revision:0, retentionUntil:null }
let pageData = archives, postRow

const browser = await firefox.launch()
try {
  const page = await browser.newPage({ viewport:{width:320,height:800}, locale:'zh-CN',
    timezoneId:'America/New_York', reducedMotion:'reduce' })
  page.setDefaultTimeout(6500)
  page.on('pageerror', () => errors.push('script'))
  page.on('download', () => errors.push('download'))
  await page.route('**/*', async route => {
    const request = route.request()
    const {origin:host, pathname, searchParams:query} = new URL(request.url())
    const reject = () => { errors.push(pathname); return route.abort() }
    if (host !== origin) return reject()
    if (request.isNavigationRequest() && [url, '/employee'].includes(pathname)) {
      return route.fulfill({path:resolve(dist,'index.html')})
    }
    if (/^\/assets\/[\w.-]+$/.test(pathname)) return route.fulfill({path:resolve(dist,'.'+pathname)})
    if (!pathname.startsWith('/api/v1/')) return reject()
    const path = pathname.slice('/api/v1'.length)
    const send = (json, status=200) => route.fulfill({json,status})
    const fail = (code, status) => send({message:hidden,code},status)
    if (path === '/auth/captcha') return send({challengeId:id(30),expiresIn:45,image:''})
    if (expired) return fail('UNAUTHENTICATED',401)
    if (path === '/auth/refresh') return send({accessToken:'fixture',mustChangePassword:false})
    if (path === '/me') return send({...role,roleCodes:['EMPLOYEE'],roleNames:['企业员工'],menus:shares?['FILES','SHARES']:['FILES'],
      permissions:['MANAGE_FILES']})
    if (path === '/file-capabilities') return send({approvalDefaultDays:7})
    if (path === '/dashboard') return send({asOf:createdAt,availableRequests:0,pendingReviews:0,pendingFileReviews:0,
      reviewUpdates:0,receivedShares:0,expiringFiles:0,recentUpdates:0,expiring:[],updates:[]})
    if (request.method() === 'PUT' && path === url+'/retention') {
      const body = request.postDataJSON()
      writes.push(body)
      if (putMode === 'changed') return fail('RETENTION_CHANGED',409)
      if (putMode === 'archived') return fail('FILE_ARCHIVED',409)
      if (putMode === 'invalid') return fail('INVALID_INPUT',422)
      plan = {...plan,revision:plan.revision+1,retentionUntil:body.retentionUntil}
      if (putMode === 'lost') return route.abort()
      if (putMode === 'other') return send({...plan, fileId:id(100)})
      return send(plan)
    }
    if (request.method() === 'POST' && path === url+'/classification-reviews') {
      const body = request.postDataJSON()
      requests.push(body)
      if (postMode === 'conflict') return fail('VERSION_CHANGED',409)
      if (postMode === 'existing') return fail('FILE_REVIEW_EXISTS',409)
      if (postMode === 'denied') return fail('FORBIDDEN',403)
      postRow = {id:id(10),kind:'DOWNGRADE',status:'PENDING',fileId:file.id,fileName:file.name,
        versionId:file.currentVersionId,versionNumber:file.versionNumber,applicant:owner,reason:body.reason,
        securityLevel:file.securityLevel,targetLevel:body.targetLevel,permission:null,invitees:[],expiresAt:null,
        maxAccessCount:null,watermark:false,passwordRequired:false,createdAt,decidedAt:null,comment:null,shareId:null}
      if (postMode === 'lost') return route.abort()
      if (postMode === 'other') return send({...postRow, applicant:{id:id(33),name:hidden}},201)
      return send(postRow,201)
    }
    if (request.method() !== 'GET') return reject()
    if (path === url) return send(file)
    if (path === url+'/retention') {
      lookups.push('plan')
      if (readMode === 'wrong') return send({...plan,versionId:id(99)})
      if (readMode === 'denied') return fail('FORBIDDEN',403)
      if (readMode === 'incomplete') return send({...plan,retentionUntil:undefined})
      return send(plan)
    }
    if (path === '/file-reviews' && query.get('scope') === 'MINE') {
      lookups.push(query.get('operationId'))
      const items = lookup === 'missing' ? [] : [lookup === 'wrong' ? {...postRow, fileId:id(66)} : postRow]
      return send({items,page:1,size:5,total:items.length})
    }
    if (path === '/workspace/archives') {
      const pageNumber = Number(query.get('page'))
      if (query.get('size') !== '5' || ![1,2].includes(pageNumber)) return reject()
      if (readMode === 'denied') return fail('FORBIDDEN',403)
      if (readMode === 'incomplete') return send({items:[{...archives[0],name:hidden}],total:9,page:1,size:5})
      return send({page:pageNumber,size:5,total:pageData.length,items:pageData.slice((pageNumber-1)*5,pageNumber*5)})
    }
    return reject()
  })

  const button = (area,name) => area.getByRole('button',{name,exact:true})
  const retention = page.locator('details.retention')
  const review = page.locator('details.level-review')
  const archive = page.locator('section.archives')
  const dialog = page.getByRole('dialog')
  const openFile = async () => {
    await page.goto(origin+url)
    await page.getByRole('heading',{name:file.name,exact:true}).waitFor()
  }
  const checkLayout = async area => {
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1))
    assert.deepEqual(await area.evaluate(node => [...node.querySelectorAll('input,select,textarea,button,summary')]
      .filter(item => item.offsetWidth && (item.getBoundingClientRect().right > innerWidth+1
        || item.getBoundingClientRect().left < -1 || item.scrollWidth > item.clientWidth+1))
      .map(item=>item.tagName)),[])
  }
  const dateFields = async () => {
    await retention.getByLabel('截止日期').fill('2093-03-08')
    await retention.getByLabel('截止时间').fill('17:05')
  }
  const submitPlan = async () => {
    await dateFields()
    await button(retention,'设置保留期').click()
    await dialog.getByText(/17:05/).waitFor()
    await dialog.getByText(/保存后会立即结束该申请或许可/).waitFor()
    await button(dialog,'确认保留期').click()
  }
  const openReview = async () => {
    await openFile()
    await review.locator('summary').click()
    await review.getByRole('combobox').selectOption('INTERNAL')
    await review.getByRole('textbox').fill('  '+proposal+'  ')
    await button(review,'核对降级申请').click()
    await dialog.getByText('申请从“机密”降为“内部”。').waitFor()
  }
  const sendReview = async () => {
    await openReview()
    await button(dialog,'提交降级申请').click()
  }

  // 详情默认不查归档时间。日期和时刻拆开输入，确认前不写入；取消计划必须显式提交 null。
  await openFile()
  await retention.locator('summary').waitFor()
  assert.equal(lookups.length,0)
  await retention.locator('summary').click()
  await dateFields()
  await checkLayout(retention)
  await button(retention,'设置保留期').click()
  await checkLayout(dialog)
  await button(dialog,'返回').click()
  assert.equal(writes.length,0)
  putMode = 'invalid'
  await submitPlan()
  await retention.getByText(/当前时间之后/).waitFor()
  putMode = 'changed'
  await submitPlan()
  await retention.getByText(/保留期已被修改/).waitFor()
  plan.revision++
  await button(retention,'重新读取保留期').click()
  putMode = ''
  await submitPlan()
  await retention.getByText('保留期已更新。').waitFor()
  assert.deepEqual(writes,[0,0,1].map(revision=>({revision,expectedCurrentVersionId:file.currentVersionId,retentionUntil:target})))
  await button(retention,'取消到期归档').click()
  await button(dialog,'确认取消归档').click()
  await retention.getByText('已取消到期归档。').waitFor()
  assert.deepEqual(writes.at(-1),{revision:2,expectedCurrentVersionId:file.currentVersionId,retentionUntil:null})

  // 回执丢失或错配时只重新读取，不自动写第二次。版本变化和服务器拒绝均不能继续保存。
  for (putMode of ['lost','other']) {
    await submitPlan()
    await retention.getByText(/无法确认设置结果/).waitFor()
    const sent = writes.length
    await button(retention,'重新读取保留期').click()
    await retention.locator('summary').getByText(/17:05/).waitFor()
    assert.equal(writes.length,sent)
    putMode = ''
    await button(retention,'取消到期归档').click()
    await button(dialog,'确认取消归档').click()
    await retention.getByText('已取消到期归档。').waitFor()
  }
  putMode = 'archived'
  await submitPlan()
  await retention.getByText(/保留期已到/).waitFor()
  assert.equal(await retention.locator('form').count(),0)
  for (readMode of ['denied','wrong','incomplete']) {
    await openFile()
    await retention.locator('summary').click()
    await retention.getByRole('alert').waitFor()
    assert.equal(await retention.getByText(hidden).count(),0)
    assert.equal(await retention.locator('form').count(),0)
  }
  readMode = ''
  await openReview()
  await checkLayout(dialog)
  await button(dialog,'返回修改').click()
  await checkLayout(review)
  assert.deepEqual(await review.locator('option').allTextContents(),['选择密级','内部','公开'])
  assert.equal(requests.length,0)
  assert.equal(await review.getByRole('link').getAttribute('href'),'/employee?tab=reviews')
  await button(review,'核对降级申请').click()
  await button(dialog,'提交降级申请').click()
  await review.getByText(/批准前仍按“机密”管理/).waitFor()
  assert.equal(requests.length,1)
  assert.match(requests[0].operationId,/^[a-f0-9-]{36}$/i)
  assert.deepEqual(requests[0],{operationId:requests[0].operationId,expectedCurrentVersionId:file.currentVersionId,
    expectedSecurityLevel:'CONFIDENTIAL',targetLevel:'INTERNAL',reason:proposal})
  await page.setViewportSize({width:1280,height:720})
  shares = true
  for (postMode of ['existing','denied','conflict']) {
    await sendReview()
    await review.getByRole('alert').waitFor()
    assert.equal(await review.getByText(hidden).count(),0)
    assert.equal(await review.locator('form').count(),0)
    assert.equal(await review.getByRole('link').getAttribute('href'),'/shares?tab=reviews')
    if (postMode !== 'existing') await button(review,'刷新文件').waitFor()
  }

  // 提交回执属于其他账号或匹配到其他文件时均不能标记成功；按操作号找回原申请，不读取他人的记录。
  postMode = 'other'
  await sendReview()
  lookup = 'wrong'
  await button(review,'核对申请').click()
  await review.getByText(/暂时无法核对/).waitFor()
  assert.equal(await review.getByText(hidden).count(),0)
  lookup = ''
  const previous = requests.length
  await button(review,'核对申请').click()
  await review.getByText(/批准前仍按“机密”管理/).waitFor()
  assert.equal(requests.length,previous)
  assert.equal(lookups.at(-1),requests.at(-1).operationId)
  postMode = 'lost'
  await sendReview()
  lookup = 'missing'
  await button(review,'核对申请').click()
  await review.getByText(/暂未查到这次申请/).waitFor()
  assert.equal(lookups.at(-1),requests.at(-1).operationId)
  postMode = ''
  await button(review,'重试原申请').click()
  await review.getByText(/批准前仍按“机密”管理/).waitFor()
  assert.deepEqual(requests.at(-1),requests.at(-2))
  file.securityLevel = 'PUBLIC'
  await openFile()
  assert.equal(await review.count(),0)
  file.securityLevel = 'RESTRICTED'
  role = {id:id(50),name:'合成协作人'}
  await openFile()
  assert.equal(await review.count(),0)
  assert.equal(await retention.count(),0)
  role = owner
  shares = false

  // 归档目录只展示当前人的只读记录。长文件名、末页、空页、错误与会话切换均不保留上次记录。
  await page.goto(origin+archivePath)
  await archive.getByText(archives[0].name).waitFor()
  assert.equal(await archive.locator('a').count(),0)
  assert.equal(await archive.locator('li').count(),5)
  await page.setViewportSize({width:320,height:800})
  await checkLayout(archive)
  await button(archive,'下一页').click()
  await archive.getByText(archives[5].name).waitFor()
  assert.equal(await archive.locator('li').count(),1)
  pageData = archives.slice(0,2)
  await button(archive,'刷新归档记录').click()
  await archive.getByText(archives[0].name).waitFor()
  for (readMode of ['denied','incomplete']) {
    await button(archive,'刷新归档记录').click()
    await archive.getByRole('alert').waitFor()
    assert.equal(await archive.getByText(hidden).count(),0)
    assert.equal(await archive.locator('li').count(),0)
  }
  readMode = ''
  pageData = []
  await button(archive,'刷新归档记录').click()
  await archive.getByText(/还没有到期归档的文件/).waitFor()
  pageData = archives
  await button(archive,'刷新归档记录').click()
  await archive.getByText(archives[0].name).waitFor()
  expired = true
  await button(archive,'刷新归档记录').click()
  await page.getByRole('heading',{name:'登录工作台'}).waitFor()
  assert.equal(await page.getByText(archives[0].name).count(),0)
  assert.deepEqual(errors,[])
  console.log('保留期与降低密级申请通过')
} finally {
  await browser.close()
}
