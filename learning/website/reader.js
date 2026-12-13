/** 阅读器入口。先装载工具脚本和静态课程，再恢复本机进度，最后根据地址栏定位文章或实验。
 * 所有正文来自构建时转义过的 Markdown。搜索、导入与源码等文本在输出前单独转义。
 */
const $=s=>document.querySelector(s), $$=s=>[...document.querySelectorAll(s)]
const {pages,calendar,groups,tables,terms}=BOOK
const escapeText=x=>String(x).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))
const names={
  moon:'M21 13A9 9 0 0 1 11 3a9 9 0 1 0 10 10Z',
  sun:'M16 12a4 4 0 1 1-8 0 4 4 0 0 1 8 0M12 2v2M12 20v2M2 12h2M20 12h2M5 5l1.5 1.5M17.5 17.5 19 19M19 5l-1.5 1.5M6.5 17.5 5 19',
  search:'M17 10a7 7 0 1 1-14 0 7 7 0 1 1 14 0Zm-2 5 6 6',
  shelf:'M5 4a1 1 0 0 1 1-1h12a1 1 0 0 1 1 1v17l-7-5-7 5Z',
  menu:'M3 5h18M3 12h18M3 19h18',close:'M5 5l14 14M5 19 19 5',next:'M9 5l7 7-7 7',prev:'M15 5l-7 7 7 7',check:'m4 12 5 5L20 6',
  book:'M12 6Q7 3 2 5v15q5-2 10 1 5-3 10-1V5q-5-2-10 1v15',
  code:'M7 7l-5 5 5 5M17 7l5 5-5 5M14 4l-4 16',
  db:'M20 5a8 3 0 1 1-16 0 8 3 0 1 1 16 0M4 5v14a8 3 0 1 0 16 0V5M4 12a8 3 0 1 0 16 0',
  map:'M3 5l6-2 6 2 6-2v16l-6 2-6-2-6 2zM9 3v16M15 5v16',
  file:'M5 3h9l5 5v13H5zM14 3v6h5M9 13h6M9 17h6',
  clock:'M21 12A9 9 0 1 1 3 12a9 9 0 1 1 18 0M12 7v5l3 2',
  copy:'M9 8h11v13H9zM15 5V3H4v13h2'
}
function icon(n,fill=false){return '<svg width="18" height="18" aria-hidden="true" viewBox="0 0 24 24" stroke="currentColor" fill="'+(fill?'currentColor':'none')+'" stroke-linecap="round" stroke-linejoin="round" stroke-width="1.7"><path d="'+names[n]+'"/></svg>'}
let timer
function toast(msg){$('#toast').textContent=msg;clearTimeout(timer);timer=setTimeout(()=>$('#toast').textContent='',3000)}
const key='miyu-learning-v1'
const byId=id=>pages.find(p=>p.id===id)
/** 恢复本地进度或导入备份前先按当前目录检查课程编号，去掉重复项和已经移除的章节。 */
function cleanState(data){
  const list=a=>Array.isArray(a)?[...new Set(a.filter(id=>byId(id)))]:[]
  return {done:list(data?.done),saved:list(data?.saved),last:byId(data?.last)?.id||pages[0].id,light:data?.light===true}
}
let state=cleanState(),current='',activeLab='',writable=true
try{state=cleanState(JSON.parse(localStorage.getItem(key)))}catch{writable=false}
/** 把当前阅读记录写入本机浏览器，存储不可用时保留页面内状态并提示手动导出。 */
function save(){
  try{localStorage.setItem(key,JSON.stringify(state));writable=true}
  catch{writable=false;toast('当前浏览器未允许保存，请在收藏面板导出进度。')}
}
/** 按课程编号切换完成或收藏状态，同时更新持久记录和当前页面的进度提示。 */
function toggle(field,id){
  const a=state[field]
  if(a.includes(id))a.splice(a.indexOf(id),1)
  else a.push(id)
  save();progress()
}
/** 切换阅读主题后同步按钮提示，提示文字描述再次点击会选择的主题。 */
function theme(){
  document.documentElement.classList.toggle('light',state.light)
  $('#theme').innerHTML=icon(state.light?'moon':'sun')
  $('#theme').title=state.light?'使用深色':'使用浅色'
}
/** 同步侧栏、文章按钮和学习计划。函数精读使用独立计数，不增加已完成的课程数。 */
function progress(){
  const count=state.done.length
  $('#track').innerHTML='<div class="spread"><strong>学习进度</strong><span>'+count+' / '+pages.length+' 篇</span></div><div class="meter"><div style="width:'+count*100/pages.length+'%"></div></div>'
  if(current.startsWith('walk-')){
    const i=WALKS.findIndex(w=>w.id===current)
    $('#track').innerHTML='<div class="spread"><strong>函数精读</strong><span>'+(i<0?'共 '+WALKS.length:'第 '+(i+1)+' / '+WALKS.length)+' 个</span></div>'
  }
  $$('.navrow').forEach(a=>a.querySelector('i').innerHTML=state.done.includes(a.dataset.page)?icon('check'):'')
  const saved=state.saved.includes(current)
  if($('#bookmark')){
    $('#bookmark').innerHTML=icon('shelf',saved)
    $('#bookmark').classList.toggle('saved',saved)
    $('#bookmark').title=saved?'取消收藏':'收藏本篇'
    $('#bookmark').setAttribute('aria-label',$('#bookmark').title)
    $('#bookmark').setAttribute('aria-pressed',String(saved))
  }
  if($('#finish'))$('#finish').innerHTML=state.done.includes(current)?icon('check')+'已学完 · 撤销':'标记为已学完'
  $$('[data-tick]').forEach(el=>el.checked=state.done.includes(el.dataset.tick))
}
/** 按专题排列当前版本的课程清单，导航项通过稳定的章节编号与阅读记录对应。 */
function directory(){
  $('#tree').innerHTML=Object.keys(groups).sort().map(g=>'<details data-group="'+g+'"><summary><b>'+g+'</b>'+groups[g]+icon('next')+'</summary>'+pages.filter(p=>p.group===g).map(p=>'<a class="navrow" href="#'+p.id+'" data-page="'+p.id+'"><span>'+escapeText(p.id==='01-01'?'为什么能看却不能下载？':p.title)+'</span><i></i></a>').join('')+'</details>').join('')
}
/** 同步窄屏侧栏的开合状态和辅助阅读属性。 */
function drawer(open){
  document.body.classList.toggle('drawer',open);$('#menu').setAttribute('aria-expanded',open);$('#shade').hidden=!open
}
let selectedField
/** 根据目标课程或函数编号更新阅读位置，字段搜索可继续定位到对应的解释。 */
function moveTo(id,field){
  selectedField=field
  if($('#panel').open)$('#panel').close()
  drawer(false)
  if(location.hash==='#'+id){render();return}
  location.hash=id
}
/** 复用同一弹层展示检索、收藏和源码，宽版用于需要更多横向空间的内容。 */
function openPanel(title,body,wide=false){
  const el=$('#panel')
  $('#dialogTitle').textContent=title;$('#pane').innerHTML=body;$('#pane').scrollTop=0
  el.classList.toggle('wide',wide)
  if(!el.open)el.showModal()
}
/** 离线搜索，每篇截取首个匹配处。只接收纯文本，多个空格分隔的词均需命中。 */
function search(mode='book',query=''){
  const code=mode==='source',dict=mode==='terms'
  const modes=[['book','全书'],['walk','函数'],['source','源码'],['terms','术语']]
  openPanel(code?'源码检索':dict?'术语速查':mode==='walk'?'查函数与字段':'搜索学习手册','<div class="switches searchTabs">'+modes.map(([id,label])=>'<button class="soft" aria-pressed="'+(mode===id)+'" data-search="'+id+'">'+label+'</button>').join('')+'</div><input id="query" autocomplete="off" aria-label="关键词" placeholder="'+(dict?'输入缩写、中文或英文':code?'输入文件名、方法名或代码':'搜索章节、函数、字段或错误码')+'"><div id="results"></div>')
  const input=$('#query'),results=$('#results')
  $$('.searchTabs button').forEach(b=>b.onclick=()=>search(b.dataset.search,input.value))
  function run(){
    const q=input.value.trim().toLowerCase(),words=q.split(/\s+/)
    let hits=[]
    if(mode==='walk'){
      hits=walkMatches(words)
    }else if(dict){
      hits=terms.filter(row=>words.every(w=>row.join(' ').toLowerCase().includes(w))).map(([k,e,c,desc])=>'<div class="result"><strong>'+escapeText(k+' · '+c)+'</strong><small>'+escapeText(e)+'</small>'+escapeText(desc)+'</div>')
    }else if(code){
      for(const [file,raw] of Object.entries(SOURCES)){
        const n=raw.toLowerCase().indexOf(q)
        if(n<0&&!file.toLowerCase().includes(q))continue
        const from=Math.max(0,n),line=raw.slice(0,from).split('\n').length
        hits.push('<button class="result" data-file="'+file+'" data-line="'+line+'">'+file.split('/').pop()+'<small>'+escapeText(q&&n>=0?'第 '+line+' 行 · '+raw.split('\n')[line-1].trim().slice(0,100):file)+'</small></button>')
      }
    }else{
      const sorted=pages.filter(p=>words.every(w=>(p.title+' '+groups[p.group]+' '+p.plain).toLowerCase().includes(w)))
      sorted.sort((a,b)=>Number(b.title.toLowerCase().includes(q))-Number(a.title.toLowerCase().includes(q)))
      const guides=q?walkMatches(words):[]
      hits=[...guides.slice(0,3),...sorted.map(p=>{
        const offset=Math.max(0,p.plain.toLowerCase().indexOf(words[0])-32)
        return '<a href="#'+p.id+'" class="result"><strong>'+p.id+'　'+escapeText(p.title)+'</strong><small>'+(offset?'…':'')+escapeText(p.plain.slice(offset,offset+110))+'…</small></a>'
      }),...guides.slice(3)]
    }
    results.innerHTML='<p class="muted">'+(hits.length?'共 '+hits.length+' 项':'没有找到，试试更短的关键词。')+'</p>'+hits.join('')
    $('#pane').scrollTop=0
  }
  input.value=query;input.oninput=run;run();input.focus()
  input.onkeydown=e=>{if(e.key==='Enter'&&!e.isComposing)results.querySelector('a,button')?.click()}
}
/** 从当前阅读状态生成收藏页，导入进度前先规范化数据以免覆盖有效记录。 */
function shelf(){
  openPanel('收藏与进度','<p>已完成 '+state.done.length+' / '+pages.length+' 篇</p><p class="muted">'+(writable?'进度保存在当前浏览器。移动目录、更换浏览器或清理数据前，请先导出。':'浏览器存储不可用，本次进度请手动导出。')+'</p><div class="switches"><button class="soft" id="export">导出进度</button><button class="soft" id="import">导入进度</button><input hidden type="file" accept=".json" id="transfer"></div><p id="warning" role="status"></p><h3>我的收藏</h3>'+(state.saved.length?state.saved.map(id=>'<a class="result" href="#'+id+'">'+id+'　'+escapeText(byId(id).title)+'</a>').join(''):'<p class="muted">还未收藏。点正文右上角的书签，即可在这里找回文章。</p>')+'<h3>继续阅读</h3><a class="result" href="#'+state.last+'">'+escapeText(byId(state.last).title)+'</a>')
  $('#export').onclick=()=>{
    const a=document.createElement('a');a.href=URL.createObjectURL(new Blob([JSON.stringify(state)],{type:'application/json'}))
    a.download='密屿学习进度.json';a.click();setTimeout(()=>URL.revokeObjectURL(a.href),5000)
  }
  $('#import').onclick=()=>$('#transfer').click()
  $('#transfer').onchange=async e=>{
    const input=e.target.files[0];if(!input)return
    try{
      if(input.size>100000)throw Error()
      const next=JSON.parse(await input.text())
      if(!Array.isArray(next.done)||!Array.isArray(next.saved))throw Error()
      for(const field of ['done','saved'])state[field]=[...new Set([...state[field],...cleanState(next)[field]])]
      save();progress();shelf();$('#warning').textContent='已合并学习进度与收藏。'
    }catch{if($('#warning'))$('#warning').textContent='文件格式不符，请选择本学习站导出的 JSON。'}
  }
}
// 源码视图保留每一行的原始文本。用轻量词法着色，跳转到文章引用的行号。
function color(line){
  const rx=/(\/\/.*|^\s*--.*|^\s*\/?\*.*|"(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'|\b(?:class|function|import|void|public|private|new|from|const|let|var|return|export|await|async|if|else|true|false|null|String|boolean|select|from|where|table|create|alter|as|record|static|final|throw)\b|\b\w+(?=\())/gi
  return line.split(rx).map((s,i)=>i%2?'<span class="'+(/^\s*(?:\/|\*|--)/.test(s)?'comment':/^["']/.test(s)?'str':'keyword')+'">'+escapeText(s)+'</span>':escapeText(s)).join('')
}
/** 按收录路径读取本地源码快照，定位目标行并显示关联的精读入口。 */
function source(path,num=1){
  if(!Object.hasOwn(SOURCES,path))return
  const raw=SOURCES[path],lines=raw.split('\n')
  openPanel(path.split('/').pop(),'<div class="sourceBar"><span class="muted">'+escapeText(path)+'</span><button class="soft" id="again">检索源码</button></div><pre><code>'+lines.map((s,i)=>'<span class="line '+(i+1===+num?'selected':'')+'">'+color(s)+'</span>').join('')+'</code></pre>',true)
  $('#again').onclick=()=>search('source')
  showWalkInSource(path,Number(num))
  const line=$('#pane .selected')
  if(line)$('#pane pre').scrollTop=Math.max(0,line.offsetTop-$('#pane pre').offsetTop-96)
}
/** 根据当前文章标题生成页内目录，使长章节可以按小节定位。 */
function outline(){
  const heads=$$('main h2')
  $('#outline').innerHTML='<strong>本页目录</strong>'+heads.map((h,i)=>'<button data-h="'+i+'">'+escapeText(h.textContent)+'</button>').join('')
  $$('#outline button').forEach((b,i)=>b.onclick=()=>heads[i].scrollIntoView({block:'start'}))
  $('#tools').innerHTML='<strong>随手查</strong>'+[['terms','book','术语解释'],['source','code','源码检索'],['lab-db','db','数据表关系'],['lab-path','map','下载流程模拟'],['15-03','file','接口对应表']].map(([id,ico,name])=>'<button class="tool" data-go="'+id+'">'+icon(ico)+name+'</button>').join('')+'<hr><a class="tool" href="#lab-atlas">'+icon('map')+'离线图册</a>'
  window.onscroll=()=>{
    let i=heads.findLastIndex(h=>h.getBoundingClientRect().top<145)
    $$('#outline button').forEach((b,k)=>b.classList.toggle('on',k===Math.max(0,i)))
  }
  window.onscroll()
}
/** 把课程正文挂入阅读区，再按页面类型绑定自测、进度或精读入口。 */
function lesson(p){
  const idx=pages.indexOf(p)
  const meta=p===BOOK.walkIntro?'第一次读函数　 /　约 5 分钟':idx<0?'学习路线':p.group+'　'+groups[p.group]+'　 /　约 '+Math.max(1,Math.ceil(p.plain.length/340))+' 分钟'
  $('#main').innerHTML='<div class="spread toolsLine"><span>'+meta+'</span>'+(idx>=0?'<button id="bookmark" class="icon"></button>':'')+'</div><h1>'+escapeText(p.title)+'</h1><article>'+p.body+'</article>'+
  (p.q?'<section class="quiz"><h2>读完自测</h2><p>'+p.q+'</p><details><summary>查看答案与解析</summary><div>'+p.a+'</div></details></section>':'')+
  (idx<0?'':'<div class="pager spread">'+(idx?'<a href="#'+pages[idx-1].id+'">'+icon('prev')+'上一篇</a>':'<a href="#plan">查看计划</a>')+'<button id="finish" class="primary"></button>'+(idx+1<pages.length?'<a href="#'+pages[idx+1].id+'">下一篇'+icon('next')+'</a>':'<a href="#lab">去实验室</a>')+'</div>')+
  '<a class="muted" target="_blank" href="../'+p.path+'">打开本篇 Markdown</a>'
  if(idx>=0){
    $('#bookmark').onclick=()=>{toggle('saved',p.id);toast(state.saved.includes(p.id)?'已加入收藏':'已移出收藏')}
    $('#finish').onclick=()=>{toggle('done',p.id);toast(state.done.includes(p.id)?'已记录学习进度':'已撤销完成标记')}
  }else if(p===BOOK.walkIntro){
    walkNavigation(p)
    $('article').classList.add('primer')
    $('.toolsLine').insertAdjacentHTML('beforeend','<a class="soft" href="#walk-01-01">试试逐行讲解'+icon('next')+'</a>')
    $('article').insertAdjacentHTML('afterend','<div class="spread pager"><a href="#01-01">回第一课</a><a href="#walk-01-01">开始逐行读 downloadFile()'+icon('next')+'</a></div>')
  }else{
    $$('article li').forEach(li=>{
      const id=li.querySelector('a')?.hash.slice(1)
      if(!byId(id))return
      li.firstChild.textContent=''
      const box=document.createElement('input')
      box.type='checkbox';box.dataset.tick=id;box.setAttribute('aria-label','学完'+byId(id).title)
      box.onchange=()=>toggle('done',id);li.prepend(box)
    })
  }
  if(p.id==='01-01')intro()
  attachWalks(p)
  $$('.lang').forEach(label=>{
    const b=document.createElement('button')
    b.innerHTML=icon('copy')+'复制';b.onclick=async()=>{
      try{await navigator.clipboard.writeText(label.nextElementSibling.textContent);toast('代码已复制')}
      catch{const range=document.createRange();range.selectNodeContents(label.nextElementSibling);getSelection().removeAllRanges();getSelection().addRange(range);toast('代码已选中，可用系统快捷键复制')}
    };label.append(b)
  })
}
/** 根据地址栏片段选择文章、函数精读或实验，切换后同步导航和阅读位置。 */
function render(){
  const ref=location.hash.slice(1)||state.last
  const isLab=/^lab($|-)/.test(ref)
  const guide=ref===BOOK.walkIntro.id?BOOK.walkIntro:WALKS.find(w=>w.id===ref)
  const p=ref==='plan'?calendar:byId(ref)||byId(state.last)
  if($('#panel').open)$('#panel').close()
  drawer(false);current=guide||isLab?ref:p.id
  if(!guide&&!isLab&&p!==calendar){state.last=p.id;save()}
  $('#resume').href='#'+state.last
  $$('#views a').forEach((a,i)=>a.classList.toggle('active',i===(guide?1:isLab?3:p===calendar?2:0)))
  if(guide===BOOK.walkIntro)lesson(guide)
  else if(guide)walkPage(guide)
  else if(isLab)lab(ref.slice(4)||'arch')
  else lesson(p)
  $('#tree').hidden=!!guide
  if($('#walkTree'))$('#walkTree').hidden=!guide
  document.title=$('main h1').textContent+' · 密屿学习中心'
  $$('.navrow').forEach(a=>{
    const chosen=a.dataset.page===current
    a.classList.toggle('current',chosen)
    if(chosen){
      a.setAttribute('aria-current','page')
      a.closest('details').open=true
      const r=a.getBoundingClientRect(),t=$('#tree').getBoundingClientRect()
      if(r.top<t.top||r.bottom>t.bottom)$('#tree').scrollTop+=r.top-t.top-80
    }else a.removeAttribute('aria-current')
  })
  window.scrollTo(0,0);progress();outline()
  // 搜索精确命中字段时，直接把这项输入或输出放到视野中央。再次打开本课从头读。
  if(guide&&selectedField!==undefined){
    const row=$$('.explainValues>div')[Number(selectedField)]
    row?.classList.add('fieldHit')
    row?.scrollIntoView({block:'center'})
  }
  selectedField=undefined
}
$('#menu').innerHTML=icon('menu');$('#close').innerHTML=icon('close')
$('#shelf').innerHTML=icon('shelf');$('#search').innerHTML=icon('search')+'<span>搜索知识点</span><kbd>⌘ K</kbd>'
$('#search').onclick=()=>search();$('#shelf').onclick=shelf
$('#theme').onclick=()=>{state.light=!state.light;theme();save()}
$('#menu').onclick=()=>drawer(!document.body.classList.contains('drawer'))
$('#shade').onclick=()=>drawer(false)
$('#close').onclick=()=>$('#panel').close()
document.addEventListener('keydown',e=>{
  if((e.metaKey||e.ctrlKey)&&e.key.toLowerCase()==='k'){e.preventDefault();search()}
  if(e.key==='Escape')drawer(false)
})
document.addEventListener('click',e=>{
  const b=e.target.closest('[data-file],[data-go],a[href^="#"]')
  if(!b||e.ctrlKey||e.metaKey)return
  if(b.matches('.skip')){e.preventDefault();$('#main').focus();return}
  e.preventDefault()
  if(b.dataset.file){source(b.dataset.file,b.dataset.line);return}
  const dest=b.dataset.go||b.hash.slice(1)
  if(['source','terms'].includes(dest))search(dest)
  else moveTo(dest,b.dataset.field)
})
window.addEventListener('hashchange',render)
theme();directory();render()
