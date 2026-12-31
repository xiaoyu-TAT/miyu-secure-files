/**
 * 仅由本地构建产物与进程内合成响应组成。交接发生在文件授权之前，不允许预读取文件详情。
 * 此处控制分页、旧版、重复提交和断线的响应顺序，真实身份、事务及重启另由工作台和数据库测试验证。
 */
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { workspaceTotals } from './workspace-fixtures.mjs'

const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const dist = process.env.MIYU_FRONTEND_DIST ?? fileURLToPath(new URL('../dist', import.meta.url))
const origin = 'https://handover.test'
const id = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0')
const member = { id:id(90), name:'合成协作成员' }
const stamp = '2026-12-25T08:00:00Z'
const rows = Array.from({length:6}, (_,i) => ({
  fileId:id(i+1), versionId:id(i+31), ownerName:'合成资料专员', ownerCode:'M000001', createdAt:stamp,
  previewAvailable:i!==5,
}))
const reason = '核对本次采购数量'
const record = { id:id(77), fileId:rows[5].fileId, fileName:'合成清单.xlsx', applicant:member,
  permissions:['VIEW','DOWNLOAD'], reason, createdAt:stamp, status:'PENDING' }
const posts = [], issues = [], lookups = [], opened = []
let mode = 'missing', recovery = 'wrong', authorized = true, detail = false, received = 0
let visible = rows
let deliver
// 使用明确的路由同步点，让一次旧列表落在新计数之后返回，不靠固定等待判断结果。
const release = new Promise(resolve => { deliver=resolve })
const older = {...record,id:id(76),status:'WITHDRAWN',reason:'另一笔已撤销申请'}
const exactReads=[]
const browser = await firefox.launch()
try {
  const page = await browser.newPage({viewport:{width:320,height:844},locale:'zh-CN',reducedMotion:'reduce'})
  page.setDefaultTimeout(6000)
  page.on('pageerror', () => issues.push('script'))
  await page.route('**/*', async route => {
    const request = route.request()
    const {origin:host, pathname, searchParams:q} = new URL(request.url())
    const reject = () => { issues.push(pathname); return route.abort() }
    if (host !== origin) return reject()
    if (request.isNavigationRequest() && pathname === '/employee') return route.fulfill({path:resolve(dist,'index.html')})
    if (/^\/assets\/[\w.-]+$/.test(pathname)) return route.fulfill({path:resolve(dist,'.'+pathname)})
    if (!pathname.startsWith('/api/v1/')) return reject()
    const path = pathname.slice('/api/v1'.length)
    const send = (json, status=200) => route.fulfill({json,status})
    if (path === '/auth/refresh') return send({accessToken:'fixture',mustChangePassword:false})
    if (request.method()==='POST' && path==='/files/'+rows[5].fileId+'/access-requests') {
      posts.push(request.postDataJSON())
      if (mode === 'stale') {
        visible = rows.slice(0,5)
        return send({code:'VERSION_CHANGED',message:'请核对新版。'},409)
      }
      if (mode === 'pending') return send({code:'REQUEST_PENDING',message:'此申请正在审批。',
        details:{accessRequestId:older.id}},409)
      if (mode === 'partial') {
        visible = rows.slice(0,5)
        return send({code:'ALREADY_AUTHORIZED',message:'已有所申请的部分权限。'},409)
      }
      if (mode === 'lost') return route.abort()
      if (mode === 'unexpected') return send({...record,applicant:{...member,id:id(91)}},201)
      return reject()
    }
    if (request.method()!=='GET') return reject()
    if (path === '/me') return send({...member, email:'fixture@example.test', roleCodes:['COLLABORATOR'],
      roleNames:['协作成员'], menus:['FILES'], permissions:authorized?['MANAGE_FILES','REQUEST_ACCESS']:['MANAGE_FILES']})
    if (path === '/dashboard') return send({asOf:stamp,availableRequests:visible.length,pendingReviews:0,
      expiringFiles:0,recentUpdates:0,expiring:[],updates:[]})
    if (path === '/file-capabilities') return send({approvalDefaultDays:7,allowedExtensions:['txt']})
    if (path === '/workspace/summary') return send(workspaceTotals(q.get('scope'),detail?[record]:[]))
    if (path === '/workspace/request-notices') {
      received++
      const page = Number(q.get('page')), size = Number(q.get('size'))
      if (!authorized || size!==5 || ![1,2].includes(page) || [...q].length!==2) return reject()
      const total=visible.length
      const items = visible.slice((page-1)*size,page*size)
      if (mode === 'late') {
        mode = 'settled'
        await release
      }
      if (mode === 'missing') items[0]={...rows[0],versionId:undefined}
      if (mode === 'duplicate') items[1]=items[0]
      return send({items,page,size,total})
    }
    if (path === '/access-requests' && q.get('scope')==='MINE') {
      if (q.has('fileId')) {
        lookups.push(q.get('fileId'))
        const found = recovery==='wrong' ? {...record,applicant:{...member,id:id(91)}}
          : recovery==='other' ? {...record,fileId:rows[0].fileId} : record
        detail = recovery === 'ok'
        return send({items:[found],size:1,page:1,total:1})
      }
      return send({items:detail?[record]:[],size:20,page:1,total:detail?1:0})
    }
    if (path === '/access-requests/'+older.id && mode==='pending') {
      exactReads.push(older.id)
      if (recovery==='other') return send(record)
      detail=true
      return send(older)
    }
    if (path === '/access-requests/'+record.id && detail) { opened.push(record.id); return send(record) }
    return reject()
  })

  const inbox = page.getByRole('region',{name:'可申请的文件'})
  const form = inbox.getByRole('form',{name:'提交交接申请'})
  const action = (parent,name) => parent.getByRole('button',{name,exact:true})
  const next = action(inbox,'下一页')
  const target = inbox.getByRole('button',{name:/交接号 00000006$/})
  const start = async () => {
    await next.click()
    await target.focus()
    await page.keyboard.press('Enter')
    await page.waitForFunction(() => document.activeElement?.id==='notice-permissions')
    await form.getByText(/此格式不能在线预览/).waitFor()
    assert(await action(form,'提交申请').isDisabled())
    await form.getByLabel('申请理由').fill('   ')
    assert(await action(form,'提交申请').isDisabled())
    await form.getByLabel('申请权限').selectOption({label:'查看及下载'})
    await form.getByLabel('申请理由').fill('  '+reason+' ')
    assert(await inbox.evaluate(el => el.scrollWidth <= el.clientWidth+1 && el.getBoundingClientRect().right <= innerWidth))
  }

  // 不带版本或重复文件的列表不能发起申请。已提交的记录区仍应可见，独立重试不能重发写操作。
  await page.goto(origin+'/employee?tab=requests')
  await inbox.getByRole('alert').waitFor()
  await page.getByRole('heading',{name:'申请记录',exact:true}).waitFor()
  assert.equal(await inbox.locator('li').count(),0)
  mode = 'duplicate'
  const invalid = page.waitForResponse(r=>new URL(r.url()).pathname==='/api/v1/workspace/request-notices')
  await action(inbox,'重试').click()
  await invalid
  await inbox.getByRole('alert').waitFor()
  assert.equal(await inbox.locator('li').count(),0)
  mode = 'stale'
  await action(inbox,'重试').click()
  await start()
  await action(form,'取消').click()
  assert(await target.evaluate(el=>el===document.activeElement))
  await target.click()
  assert.equal(await form.getByLabel('申请理由').inputValue(),'')
  assert.equal(await form.getByLabel('申请权限').inputValue(),'false')
  await form.getByLabel('申请权限').selectOption({label:'查看及下载'})
  await form.getByLabel('申请理由').fill(reason)
  await action(form,'提交申请').click()
  await inbox.getByText(/文件已换版/).waitFor()
  await inbox.getByText('5 份',{exact:true}).waitFor()
  assert.equal(await inbox.locator('li').count(),5)
  assert.equal(await form.count(),0)
  assert.equal(await target.count(),0)
  assert.equal(posts.length,1)
  assert.deepEqual(issues,[])
  console.log('站内交接分页与输入核对通过。缺版本、重复行、取消、键盘操作、不可预览提示、旧版本和末页回退已核对。')

  // 交接回执对应另一个人、响应丢失或对端已有待审申请时，不自动再提交，不接受错人或错文件的进度。
  visible=rows
  for (const branch of ['unexpected','lost']) {
    mode = branch
    recovery = 'wrong'
    detail = false
    const before = posts.length
    await page.goto(origin+'/employee?tab=requests')
    await start()
    await action(form,'提交申请').click()
    const check = action(form,'核对申请结果')
    await check.waitFor()
    assert(await form.getByLabel('申请理由').isDisabled())
    assert.equal(posts.length,before+1)
    for (const failed of ['wrong','other']) {
      recovery = failed
      const read = page.waitForResponse(r=>new URL(r.url()).searchParams.has('fileId'))
      await check.click()
      await read
      await form.getByText(/还没查到这份申请/).waitFor()
      assert(!new URL(page.url()).searchParams.has('request'))
    }
    recovery = 'ok'
    await check.click()
    await page.getByRole('region',{name:'申请进度'}).getByText('待审批',{exact:true}).waitFor()
    assert.equal(new URL(page.url()).searchParams.get('request'),record.id)
    assert.equal(posts.length,before+1)
  }
  // 原申请 A 已撤回，B 是同一文件较新的待审单。请求冲突的原始编号必须优先于“最新一笔”。
  mode='pending'
  detail=false
  recovery='other'
  await page.goto(origin+'/employee?tab=requests')
  await start()
  await action(form,'提交申请').click()
  const exact=action(form,'核对申请结果')
  await exact.click()
  await form.getByText(/还没查到这份申请/).waitFor()
  assert(!new URL(page.url()).searchParams.has('request'))
  recovery='ok'
  await exact.click()
  await page.getByRole('region',{name:'申请进度'}).getByText('已撤回',{exact:true}).waitFor()
  assert.equal(new URL(page.url()).searchParams.get('request'),older.id)
  assert(exactReads.length>=3 && exactReads.every(x=>x===older.id))

  // 后到的旧表不能吞掉期间收到的数量变化。明确检查旧读取和补读各只有一次。
  mode='ready'
  visible=rows
  await page.goto(origin+'/employee?tab=requests')
  await inbox.getByText('6 份',{exact:true}).waitFor()
  await action(page,'协作提醒').click()
  const bell=page.getByRole('dialog',{name:'协作提醒'})
  await bell.getByRole('button',{name:/可申请的文件.*6 份/}).waitFor()
  await action(bell,'关闭提醒').click()
  const initial=received
  mode='late'
  const requestSeen = page.waitForRequest(r=>new URL(r.url()).pathname==='/api/v1/workspace/request-notices')
  await action(inbox,'刷新交接').click()
  await requestSeen
  visible=rows.slice(0,4)
  await action(page,'协作提醒').click()
  await bell.getByRole('button',{name:/可申请的文件.*4 份/}).waitFor()
  await action(bell,'关闭提醒').click()
  deliver()
  await inbox.getByText('4 份',{exact:true}).waitFor()
  assert.equal(received,initial+2)
  assert.equal(await inbox.locator('li').count(),4)

  // 只有查看已被另授时，不能把仍缺少的下载也误报为已开通。
  mode='partial'
  visible=rows
  await page.goto(origin+'/employee?tab=requests')
  await start()
  await action(form,'提交申请').click()
  await inbox.getByText(/部分或全部权限.*仍需下载时再申请/).waitFor()
  await inbox.getByText('5 份',{exact:true}).waitFor()
  const previouslyRead = received
  authorized = false
  detail = false
  await page.goto(origin+'/employee?tab=requests')
  await page.getByRole('heading',{name:'申请记录',exact:true}).waitFor()
  assert.equal(await inbox.count(),0)
  assert.equal(received,previouslyRead)
  assert.equal(posts.length,5)
  for (const post of posts) assert.deepEqual(post,{permissions:['VIEW','DOWNLOAD'],reason,noticeVersionId:rows[5].versionId})
  assert.equal(lookups.length,6)
  assert(lookups.every(fileId=>fileId===record.fileId))
  assert.deepEqual(new Set(opened),new Set([record.id]))
  assert.deepEqual(issues,[])
  console.log('站内交接冲突与结果核对通过。待审、失联、回执错人、核对错文件、撤销申请功能和单次提交均已验证。')
} finally {
  await browser.close()
}
