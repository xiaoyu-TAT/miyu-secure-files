/** 本地浏览器回归。使用项目 README 的 Playwright 临时依赖路径和独立的无网络浏览器上下文。
 * 按顺序核对阅读进度、源码检索、函数精读、实验状态、图册和全书布局。结束时释放匿名上下文和临时下载。
 */
const {createRequire}=require('node:module')
const {resolve}=require('node:path')
const {chromium}=createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR||process.cwd(),'package.json'))('playwright')
const assert=require('node:assert/strict')
const url=require('node:url').pathToFileURL(resolve(__dirname,'../website/index.html')).href
;(async()=>{
const b=await chromium.launch({channel:'chrome',headless:true})
try {
 const page=await b.newPage({viewport:{width:1366,height:960},offline:true})
 const errors=[]
 page.setDefaultTimeout(4300)
 page.on('pageerror',e=>errors.push(String(e)))
 page.on('console',m=>{if(m.type()==='error')errors.push(m.text().slice(0,160))})
 const click=s=>page.locator(s).first().click(), read=s=>page.locator(s).first().innerText()
 const go=async hash=>{await page.goto(url+'#'+hash);await page.waitForFunction(id=>typeof current!=='undefined'&&current===id,hash)}
 await page.goto(url)
 console.log('opened',await page.title(),errors)
 await click('#try');assert.match(await read('#cap'),/允许/)
 await click('#bookmark');await click('#finish');await click('#theme');await page.reload()
 assert.equal(await page.locator('#bookmark').getAttribute('aria-pressed'),'true')
 assert.match(await read('#track'),/1 \/ 108/)
 assert.equal(await page.locator('html').getAttribute('class'),'light')
 await click('#shelf');const d=page.waitForEvent('download');await click('#export');const downloaded=await d
 await click('#close');await click('#bookmark');await click('#finish');await click('#shelf')
 await page.locator('#transfer').setInputFiles(await downloaded.path());await page.getByText('已合并学习进度与收藏。').waitFor();await click('#close')
 await go('plan')
 assert.equal(await page.locator('[data-tick]').count(),108)
 assert.equal(await page.locator('[data-tick]:checked').count(),1)
 await click('[data-tick="02-01"]');assert.match(await read('#track'),/2 \/ 108/)
 await click('#search');await page.fill('#query','ACL_REVOKED');assert.match(await read('#results'),/ACL_REVOKED/)
 await click('[data-search="terms"]');await page.fill('#query','ACL');assert.match(await read('#results'),/访问控制列表/)
 await click('[data-search="source"]');await page.fill('#query','public Grant checkRead')
 await click('#results button');assert.match(await read('#pane .selected'),/checkRead/)
 assert.ok((await page.locator('#pane .selected').boundingBox()).y<960)
 await click('#close');await go('08-08')
 await click('article [data-file][data-line]');assert.ok(await page.locator('#pane .selected').count());await click('#close')
 await click('.quiz summary');assert.ok(await page.locator('.quiz details div').isVisible())
 // 从正文到函数，再从当前步骤切回整份源码。第 394 行拆成两个求值步骤。
 await click('.walkStrip [href="#walk-01-01"]')
 await page.waitForSelector('#walkNote')
 assert.match(await read('#walkNote'),/export/)
 await click('#lineHelp button');assert.match(await read('#lineHelp p'),/F1/)
 await click('#stepNext');assert.match(await read('#walkNote'),/request/)
 await click('#stepNext');assert.match(await read('#walkNote'),/Blob/)
 await click('#stepBack');assert.equal(await read('#stepLine'),'第 394 行')
 await page.selectOption('#exampleGrant',{index:2});assert.match(await read('#walkAnswer'),/ACL_REVOKED/)
 await page.selectOption('#exampleFile','F2');assert.match(await read('#walkAnswer'),/files\/F2\/download/)
 await page.selectOption('#exampleGrant',{index:3});assert.match(await read('#walkAnswer'),/null[\s\S]*200/)
 await click('.traceBar [data-file]')
 assert.match(await read('#pane .selected'),/await request/)
 assert.equal(await page.locator('.sourceGuide a').getAttribute('href'),'#walk-01-01')
 await page.selectOption('.sourceGuide select',{label:'request() · 第 259 行'})
 assert.match(await read('#pane .selected'),/async function request/)
 await click('.sourceGuide a');await page.waitForSelector('[aria-current][href="#walk-01-04"]')
 assert.equal(await page.locator('#panel').isVisible(),false)
 await click('#walkLookup');await page.fill('#query','grantStatus');await click('#results .methodHit')
 assert.match(await read('.fieldHit'),/grantStatus[\s\S]*REVOKED/)
 assert.equal(await page.locator('.explainValues').last().locator('dd').count(),14)
 assert.ok((await page.locator('.fieldHit').boundingBox()).y<960)
 // 核对分包后的控制器讲解依旧带有相应交互入口，实验室的源码跳转仍对准当前函数。
 await go('walk-01-05');await page.waitForSelector('#exampleGrant')
 await go('walk-02-03');await page.waitForSelector('#want')
 await go('walk-01-10')
 assert.match(await read('#walkAnswer'),/true && true → true/)
 await page.selectOption('#observed','10:00');assert.match(await read('#walkAnswer'),/true && false → false/)
 await page.selectOption('#observed','09:59');await click('#revoked');assert.match(await read('#walkAnswer'),/false && true → false/)
 await go('walk-02-01');await page.selectOption('#want',{index:2})
 assert.deepEqual(JSON.parse(await page.locator('#walkAnswer code').last().innerText()),{permissions:['DOWNLOAD'],reason:'季度复核'})
 assert.match(await read('#walkAnswer'),/201[\s\S]*PENDING/)
 await click('#resume');await page.waitForSelector('#bookmark');assert.match(await read('#track'),/2 \/ 108/)
 await go('14-02');assert.equal(await page.locator('details.exam').count(),20);await click('details.exam summary')
 assert.ok(await page.locator('.exam[open] p').isVisible());await go('lab-arch');await click('[data-layer="5"]')
 assert.match(await read('#info'),/PrivateFileStorage/)
 for(const [index,method] of [[2,'download'],[3,'readContent'],[4,'file'],[5,'read']]){
   await click('[data-layer="'+index+'"]')
   const jump=page.locator('#info [data-file]')
   const file=await jump.getAttribute('data-file'), line=Number(await jump.getAttribute('data-line'))
   assert.ok(await page.evaluate(([p,n,m])=>WALKS.some(w=>w.path===p&&w.start===n&&w.name===m),[file,line,method]))
 }
 await go('lab-path');await click('#forward');await click('#back')
 await click('[data-step="6"]');assert.match(await read('#step'),/临时地址/);await page.selectOption('#scenario',{index:1})
 assert.equal(await page.locator('[data-step]').count(),6);await click('[data-step="4"]');assert.match(await read('#step'),/403/)
 await go('lab-acl');await click('#c1');assert.match(await read('#decision'),/条件均满足/)
 await click('#c2');assert.match(await read('#decision'),/单人邀请已撤销/)
 await page.selectOption('#role',{index:3});assert.match(await read('#decision'),/缺少文件功能/)
 // 授权与审批状态必须独立变化，时间轴推进到撤权之后再断言。
 await go('lab-data');await click('[data-time="5"]');assert.match(await read('#snapshot'),/已撤销/)
 await go('lab-db')
 assert.equal(await page.locator('#table option').count(),22);await click('[data-table="access_requests"]')
 assert.match(await read('#relation'),/applicant_id/)

 await go('lab-atlas')
 for(let i=0;i<10;i++){
   await page.selectOption('#plate',{index:i});await page.waitForFunction(()=>document.querySelector('#drawing img').naturalWidth>0)
 }
 console.log('all interactive checks passed')
 await page.setViewportSize({width:375,height:820})
 await click('#menu');await click('[data-page="01-02"]');await page.waitForSelector('#bookmark')
 await click('#readingCode');await page.waitForSelector('#walkNote')
 await click('#menu');await click('#walkTree a[href="#walk-01-01"]')
 await page.waitForSelector('#exampleGrant')
 assert.equal(await page.locator('#left').isVisible(),false)
 await page.goto(require('node:url').pathToFileURL(resolve(__dirname,'../从这里读函数.html')).href)
 await page.waitForSelector('article.primer')
 assert.match(await read('article.primer'),/F1[\s\S]*R1/)
 await click('article.primer [href="#walk-02-01"]')
 await page.waitForSelector('#want')
 await page.setViewportSize({width:820,height:740})
 assert.ok(await page.evaluate(()=>[...document.querySelector('#search').children].every(el=>el.clientHeight<32)))
 await go('04-01')

 let overflow=[]
 // 除了抽样验收每项交互，也遍历所有视图检查标题与水平方向的溢出。
 for(const width of [375,1280]){
   await page.setViewportSize({width,height:850})
   const res=await page.evaluate(()=>{
     const bad=[]
     const views=[...BOOK.pages.map(p=>p.id),'walk-start',...WALKS.map(w=>w.id),'plan','lab-arch','lab-db','lab-path','lab-acl','lab-data','lab-atlas']
     for(const id of views){
       history.replaceState({},'', '#'+id);render()
       const lesson=WALKS.find(w=>w.id===id)
       if(lesson){
         for(const [line,text] of lesson.steps){
           if(+document.querySelector('.focusLine').dataset.ln!==line||document.querySelector('#walkNote').textContent!==text)bad.push([id,line])
           if(document.documentElement.scrollWidth>innerWidth+2)bad.push([id,line,'step overflow'])
           document.querySelector('#stepNext').click()
         }
       }
       if(document.documentElement.scrollWidth>innerWidth+2||!document.querySelector('main h1')||document.querySelector('main').innerText.length<50)bad.push([id,document.documentElement.scrollWidth])
     }
     return [views.length,bad]
   })
   console.log(width,res)
   overflow=overflow.concat(res[1])
 }
 console.log('errors',errors)
 assert.deepEqual(overflow,[]);assert.deepEqual(errors,[])
}finally{await b.close()}
})().catch(e=>{console.error(e);process.exitCode=1})
