/** 函数精读入口。内容来自构建期按文件名和源码位置复核的讲解。
 * 读本与专题文章分开计数，沿用原来的文章书签、进度、主题和导入数据。
 * 输入示例与讲解始终作为文本显示。所有推演只改变页面状态，不调用业务接口。
 */
function walkMatches(words){
  const pick=w=>[w.file,w.name,w.topic,w.title,w.business,w.why,w.failure,...w.inputs.flat(),...w.outputs.flat(),...w.steps.flat()].join(' ').toLowerCase()
  const hits=WALKS.filter(w=>{
    const all=pick(w)
    return words.every(word=>all.includes(word))
  })
  const score=w=>words.reduce((s,q)=>s+(w.name.toLowerCase()===q?10:w.name.toLowerCase().includes(q)?5:[...w.inputs,...w.outputs].some(row=>row[0].toLowerCase().includes(q))?3:0),0)
  return hits.sort((a,b)=>score(b)-score(a)).map(w=>{
    const fields=[...w.inputs,...w.outputs]
    const field=fields.find(row=>words.includes(row[0].toLowerCase()))||fields.find(row=>words.some(word=>word&&row[0].toLowerCase().includes(word)))
    return '<a class="result methodHit" href="#'+w.id+'"'+(field?' data-field="'+fields.indexOf(field)+'"':'')+'><strong>'+escapeText(w.title)+'</strong><small>函数精读 · '+escapeText(w.file+' · '+w.name+'()')+'</small>'+(field?'<small>定位字段 · '+escapeText(field[0]+'　'+field[2])+'</small>':'')+'</a>'
  })
}

/** 原始文件仍可逐行滚动。点带讲解的函数体，会将上方入口切换到对应方法。 */
function showWalkInSource(path,num){
  const choices=WALKS.filter(w=>w.path===path).sort((a,b)=>a.start-b.start)
  const bar=$('.sourceBar')
  if(!choices.length){
    bar.insertAdjacentHTML('beforeend','<button class="soft methodSearch">查其他函数讲解</button>')
    bar.querySelector('.methodSearch').onclick=()=>search('walk')
    return
  }
  const box=document.createElement('div')
  box.className='sourceGuide'
  box.innerHTML='<select aria-label="本文件的函数讲解">'+choices.map((w,i)=>'<option value="'+i+'">'+escapeText(w.name+'() · 第 '+w.start+' 行')+'</option>').join('')+'</select><a class="primary"></a>'
  bar.after(box)
  const rows=$$('#pane .line'),select=box.querySelector('select'),link=box.querySelector('a')
  function suggest(i,jump=false){
    select.value=i
    const w=choices[i]
    link.hidden=false
    link.href='#'+w.id
    link.textContent='读懂 '+w.name+'()'
    link.title=w.title
    if(jump){
      $('#pane .selected')?.classList.remove('selected')
      const row=rows[w.start-1]
      row.classList.add('selected')
      const pre=$('#pane pre')
      pre.scrollTop=Math.max(0,row.offsetTop-pre.offsetTop-50)
    }
  }
  const found=choices.findIndex(w=>w.start<=num&&w.end>=num)
  if(found>=0)suggest(found)
  else{
    select.prepend(new Option('此行暂无精读，查看本文件其他函数','',true,true))
    select.options[0].disabled=true
    link.hidden=true
  }
  select.onchange=()=>suggest(Number(select.value),true)
  for(const w of choices){
    const row=rows[w.start-1]
    const badge=document.createElement('a')
    badge.href='#'+w.id
    badge.className='sourceJump'
    badge.title=w.title
    badge.textContent='讲解'
    row.prepend(badge)
    for(let i=w.start-1;i<w.end;i++){
      rows[i].title='查看 '+w.name+'() 的讲解入口'
      rows[i].onclick=()=>suggest(choices.indexOf(w))
    }
  }
}

/** 章节中的行号准确命中方法时，就在生成的章节中列出对应讲解。首课用固定的第一例。 */
function attachWalks(p){
  if(p===calendar||p===BOOK.walkIntro)return
  const targets=$$('article [data-file][data-line]').map(a=>a.dataset)
  const list=p.id==='01-01'?[WALKS[0]]:WALKS.filter(w=>targets.some(t=>t.file===w.path&&t.line>=w.start&&t.line<=w.end))
  if(!list.length)return
  const strip=document.createElement('div')
  strip.className='walkStrip'
  const label=w=>w.name+'()'+(list.some(o=>o!==w&&o.name===w.name)?(w.file.endsWith('.java')?' · 后端':' · 前端'):'')
  strip.innerHTML='<span>'+icon('code')+' 函数精读</span>'+list.slice(0,4).map(w=>'<a href="#'+w.id+'" title="'+escapeText(w.title+' · '+w.file)+'">'+escapeText(p.id==='01-01'?'从一行下载代码开始':label(w))+'</a>').join('')+(list.length>4?'<button class="link">查更多</button>':'')
  if(strip.querySelector('button'))strip.querySelector('button').onclick=()=>search('walk')
  $('article p')?.after(strip)
}

/** 按业务分组构造函数目录，展开当前组并将所选条目滚入可见区域。 */
function walkNavigation(w){
  if(!$('#walkTree')){
    const nav=document.createElement('nav')
    nav.id='walkTree'
    nav.setAttribute('aria-label','按业务选择函数')
    const groups=[...new Set(WALKS.map(r=>r.topic))]
    nav.innerHTML='<button class="tool lookup">'+icon('search')+' 查函数或字段</button><a href="#walk-start">第一次读函数</a>'+groups.map(name=>{
      const rows=WALKS.filter(t=>t.topic===name)
      return '<details><summary>'+escapeText(name)+'<small>'+rows.length+'</small>'+icon('next')+'</summary>'+rows.map(t=>'<a href="#'+t.id+'"><span>'+escapeText(t.name)+'()</span><small>'+escapeText(t.file)+'</small></a>').join('')+'</details>'
    }).join('')
    nav.querySelector('.lookup').onclick=()=>search('walk')
    $('#left').append(nav)
  }
  $('#readingCode').href='#'+w.id
  $('#walkTree').hidden=false
  $('#tree').hidden=true
  $$('#walkTree a').forEach(a=>{
    if(a.hash==='#'+w.id){
      a.setAttribute('aria-current','page')
      const section=a.closest('details')
      if(section)section.open=true
      else $('#walkTree').scrollTop=0
      const nav=$('#walkTree')
      const n=nav.getBoundingClientRect(),r=a.getBoundingClientRect()
      if(r.top<n.top||r.bottom>n.bottom)nav.scrollTop+=r.top-n.top-80
    }else a.removeAttribute('aria-current')
  })
}

/** 把字段名、合成示例值和业务解释三列对应起来，用文本转义保留泛型和特殊字符。 */
function explainValues(rows){
  return '<dl class="explainValues">'+rows.map(([k,s,n])=>'<div><dt><code>'+escapeText(k)+'</code><span>示例</span><samp>'+escapeText(s)+'</samp></dt><dd>'+escapeText(n)+'</dd></div>').join('')+'</dl>'
}

/** 看见语法和数据时可分别点开。数据解释限定在当前函数，避免把另一处的 id 当作文件编号。 */
const basics=[
  ['return','把后面的值交给调用者，结束当前这次函数执行。单独写 return 表示直接结束，没有要交出的值。'],
  ['await','先在这里等结果。成功就取出结果往下走，失败就沿错误处理路径走。等待时浏览器还能处理其他事件。'],
  ['async','调用这样的函数会先拿到一个 Promise。函数内部可以用 await 等待下一份数据。'],
  ['function','后面跟着函数名。紧随其后的圆括号里写调用者要传入的参数。'],
  ['export','其他模块可以通过导入使用这项定义。'],
  ['string','文本类型。即使内容看起来像数字，也要按文本来读。'],
  ['const','给这次计算的结果起一个固定的名字。若结果是一个对象，里面的字段仍可能改变。'],
  ['.value','页面里用 ref 保存可变化的状态。读取它的 .value 得到当前值，给 .value 赋值可以更新状态。'],
  ['=>','箭头左边是这段小函数的输入，右边是它被调用时要做的事。'],
  ['?.','先检查左边有没有值。缺失时得到 undefined，跳过这次取属性或调用。'],
  ['??','左边为 null 或 undefined 才改用右边的备用值。'],
  ['if','圆括号里是条件，条件成立才执行紧接着的语句或代码块。'],
  ['&&','读作“并且”。先检查左边，左边已经不满足就跳过右边。'],
  ['||','读作“或者”。左边已满足时跳过右边。'],
  ['null','表示此处没有对象或值。业务上可能是还没发生，也可能是无需记录，要看具体字段。'],
  ['boolean','布尔类型，只有 true（真）和 false（假）。先用一句问话说清它回答的是哪个问题。'],
  ['throw','主动抛出异常。当前路径到此中断，由匹配的异常处理逻辑接手。'],
  ['catch','处理前面 try 块里的异常。注意有没有再次 throw，让外层继续处理。'],
  ['void','调用者没有业务结果可取。函数仍可能修改页面或数据库。Promise<void> 可以等待操作结束。'],
  ['UUID','项目中用来标识某条记录的一种编号类型。F1、U2 等写法仅用于讲解。'],
  ['LocalDateTime','表示日期和时刻，值本身不带时区。比较前要确保双方使用同一套时间约定。'],
  ['Optional','表示里面可能有一个值，也可能为空。例如数据库里不一定能找到授权。'],
  ['private','表示仅限类内部等规定范围访问，与业务里的文件权限无关。'],
  ['@PathVariable','后端从请求地址中提取一段值，交给后面声明的参数。'],
  ['@RequestBody','后端把请求正文按声明的类型读成一个对象。']
]
/** 只从当前代码行匹配语法提示与本函数的字段释义，避免跨函数误解同名编号。 */
function lineHelp(w,line){
  const wrap=$('#lineHelp')
  // 完整标识符匹配，不把 fileId 拆成 id，也不在其他对象的 .id 旁显示局部参数 id。
  function found(key){
    if(!key)return false
    const start=/^[A-Za-z_]/.test(key),end=/\w$/.test(key)
    for(let i=line.indexOf(key);i>=0;i=line.indexOf(key,i+1)){
      if(start&&/[\w.]/.test(line[i-1]||''))continue
      if(end&&/\w/.test(line[i+key.length]||''))continue
      return true
    }
    return false
  }
  const items=new Map()
  for(const [field,value,note] of [...w.inputs,...w.outputs]){
    for(const part of field.split(/ \/ | 与 /)){
      const word=part.split(': ')[0].replace(/^(?:@PathVariable )?(?:String|UUID|HttpServletRequest|boolean|int|long|Call|MultipartFile|ResultSet|byte\[\]) /,'')
      if(found(word)&&!items.has(word))items.set(word,'示例 '+value+'。'+note)
    }
  }
  for(const [key,note] of basics){
    if(key==='.value'&&!w.file.endsWith('.vue'))continue
    if(found(key)&&!items.has(key))items.set(key,note)
  }
  wrap.hidden=!items.size
  wrap.innerHTML='<div><span>点词看解释</span>'+[...items.keys()].map(key=>'<button aria-pressed="false">'+escapeText(key)+'</button>').join('')+'</div><p hidden aria-live="polite"></p>'
  const text=wrap.querySelector('p')
  wrap.querySelectorAll('button').forEach(b=>b.onclick=()=>{
    const toggle=b.getAttribute('aria-pressed')!=='true'
    wrap.querySelectorAll('button').forEach(btn=>btn.setAttribute('aria-pressed',String(toggle&&btn===b)))
    text.hidden=!toggle
    text.textContent=items.get(b.textContent)
  })
}

/** 一步只保留一个讲解重点。支持从某行看中文，也能按执行顺序前进，保留同一行上的多次计算。 */
function stepper(w,lines){
  const area=$('#traceRows')
  let pos=0
  function step(k){
    pos=k
    const [ln,note]=w.steps[pos]
    const row=area.querySelector('[data-ln="'+ln+'"]')
    area.querySelector('.focusLine')?.classList.remove('focusLine')
    row.classList.add('focusLine')
    const rect=row.getBoundingClientRect(),view=area.getBoundingClientRect()
    if(rect.top<view.top||rect.bottom>view.bottom)area.scrollTop+=rect.top-view.top-32
    $('#stepCount').textContent='第 '+(k+1)+' / '+w.steps.length+' 步'
    $('#stepLine').textContent='第 '+ln+' 行'
    $('.traceBar [data-file]').dataset.line=ln
    $('#walkNote').textContent=note
    lineHelp(w,lines[ln-1])
    $('#stepBack').disabled=k===0
    $('#stepNext').textContent=k===w.steps.length-1?'再读一遍':'下一步'
  }
  const first=lines.slice(w.start-1,w.end)
  const trim=Math.min(...first.filter(s=>s.trim()).map(s=>s.match(/^\s*/)[0].length))
  area.innerHTML=first.map((s,i)=>{
    const line=w.start+i
    const has=w.steps.some(([n])=>n===line)
    const tag=has?'button':'div'
    return '<'+tag+' data-ln="'+line+'" '+(has?'title="查看第 '+line+' 行的讲解"':'')+'><span>'+line+'</span><code>'+color(s.slice(trim))+'</code></'+tag+'>'
  }).join('')
  area.querySelectorAll('button').forEach(el=>{
    el.onclick=()=>{
      const ln=Number(el.dataset.ln)
      const next=w.steps.findIndex(([n],i)=>n===ln&&i>pos)
      step(next>=0?next:w.steps.findIndex(([n])=>n===ln))
    }
  })
  $('#stepBack').onclick=()=>step(Math.max(0,pos-1))
  $('#stepNext').onclick=()=>step((pos+1)%w.steps.length)
  step(0)
}

/** 用已限定的合成数据做算例。输入不会拼进网络请求，也不会产生真实申请或授权。 */
function experimentFor(w){
  const demo=$('#walkDemo')
  const paint=(title,controls)=>{
    demo.innerHTML='<h2>'+title+'</h2><div class="calc">'+controls+'<div id="walkAnswer" aria-live="polite"></div></div>'
    return $('#walkAnswer')
  }
  if(w.name==='downloadFile'||w.name==='checkRead'||(w.name==='download'&&w.file==='FileController.java')){
    const dest=paint('把编号和权限代进去','<label>文件编号<select id="exampleFile"><option>F1</option><option>F2</option></select></label><label>访问条件<select id="exampleGrant"><option>乙有查看和下载权</option><option>乙只有查看权，从未获批下载</option><option>乙有查看权，下载权已撤销</option><option>甲是文件所有者</option></select></label>')
    function calc(){
      const file=$('#exampleFile').value,i=$('#exampleGrant').selectedIndex
      const ok=i===0||i===3
      const body=file==='F1'?'季度核对表.pdf，12000 字节':'交接说明.txt，80 字节'
      const why=['checkRead 找到有效的下载授权，向后端调用者交回授权记录。','checkRead 抛出异常，服务器返回 403 DOWNLOAD_NOT_GRANTED。乙可以申请下载。','checkRead 抛出异常，服务器返回 403 ACL_REVOKED。上一次下载授权已撤销。','checkRead 确认甲是所有者，交回 null 表示不需要额外授权记录。后端继续读取原件。'][i]
      dest.innerHTML='<p>假设文件可正常读取，双方账号与文件功能有效，乙可以发起申请。F1 和 F2 是教学用的简写。</p><code>downloadFile("'+file+'")</code><code>GET /api/v1/files/'+file+'/download</code><p>'+why+'</p><strong class="'+(ok?'allow':'pending')+'">'+(ok?'200 · 前端得到 Blob，内容来自'+body:'没有 Blob · 页面收到错误并重读详情')+'</strong>'
    }
    $('#exampleFile').onchange=calc;$('#exampleGrant').onchange=calc;calc()
  }else if(w.name==='activeAt'){
    const dest=paint('截止时间固定为 10:00','<label>判断时刻<select id="observed"><option>09:59</option><option>10:00</option><option>10:01</option></select></label><label><input id="revoked" type="checkbox">09:58 已经撤销</label>')
    function calc(){
      const a=!$('#revoked').checked,b=$('#observed').selectedIndex===0
      dest.innerHTML='<code>revokedAt == null → '+a+'</code><code>10:00 晚于 '+$('#observed').value+' → '+b+'</code><strong>'+a+' && '+b+' → '+(a&&b)+' · 本条授权'+(a&&b?'有效':'无效')+'</strong><p>'+(!a?'第一项已为假。这里列出第二项是为了对照，Java 实际会跳过它。':b?'两项都成立，接下来还要看授予的动作。':'截止时间必须严格晚于判断时刻。')+'</p>'
    }
    $('#observed').onchange=calc;$('#revoked').onchange=calc;calc()
  }else if(w.name==='apply'||(w.name==='submit'&&w.file==='AccessRequestController.java')){
    const dest=paint('三个选择，哪两个字段进入请求体？','<label>已有权限和本次目标<select id="want"><option>尚无权限，想查看</option><option>尚无权限，想查看和下载</option><option>已有查看权，追加下载</option></select></label><label>理由<select id="use"><option>季度复核</option><option>核对合成台账</option></select></label>')
    function calc(){
      const perms=[['VIEW'],['VIEW','DOWNLOAD'],['DOWNLOAD']][$('#want').selectedIndex]
      dest.innerHTML='<p>假设乙是 F1 的指定申请人，有申请功能且无重复待审记录。</p><code>POST /api/v1/files/F1/access-requests</code><code>'+escapeText(JSON.stringify({permissions:perms,reason:$('#use').value},null,2))+'</code><p>文件编号在地址里，申请人来自会话。提交通过后返回 201，申请 R1 处于 PENDING（待审），此时尚未增加权限。</p>'
    }
    $('#want').onchange=calc;$('#use').onchange=calc;calc()
  }
}

/** 取出当前函数的源码片段，联动输入输出说明、分步高亮与可选的交互示例。 */
function walkPage(w){
  walkNavigation(w)
  const idx=WALKS.indexOf(w),before=WALKS[idx-1],after=WALKS[idx+1]
  const path=escapeText(w.path),fn=escapeText(w.name)
  const prefix='<div class="spread toolsLine"><span>'+escapeText(w.topic)+'　/　'+w.id.slice(-2)+'</span><button class="soft" id="walkLookup">'+icon('search')+' 查函数</button></div>'
  $('#main').innerHTML=prefix+'<h1>'+escapeText(w.title)+'</h1><article class="walkBody"><p>'+escapeText(w.business)+'</p>'+
    '<section class="walker"><div class="spread traceBar"><span>'+escapeText(w.file)+' · '+fn+'()</span><button data-file="'+path+'" data-line="'+w.start+'">完整源码</button></div>'+
    '<div id="traceRows" tabindex="0" aria-label="实际源码，点击带颜色的行号查看讲解"></div>'+
    '<div class="noteHead spread"><span id="stepLine"></span><span id="stepCount"></span></div><p id="walkNote" aria-live="polite"></p>'+
    '<div id="lineHelp"></div><div class="spread moveStep"><button class="soft" id="stepBack">上一步</button><button class="primary" id="stepNext">下一步</button></div></section>'+
    '<h2>输入从哪里来？</h2>'+explainValues(w.inputs)+
    '<h2>返回了什么，谁会用？</h2>'+explainValues(w.outputs)+
    '<div id="walkDemo"></div><h2>换个条件会怎样？</h2><p>'+escapeText(w.failure)+'</p>'+
    '<h2>为什么这样写？</h2><p>'+escapeText(w.why)+'</p>'+
    '<details class="exam"><summary>把这段函数讲给别人听</summary><p>先不看上文，用一句话填空。“谁把什么交给了 '+fn+'？它先判断什么，成功时谁接住结果，失败时又停在哪一步？”</p><p>'+escapeText(w.business)+' '+escapeText(w.outputs[0][2])+'</p></details></article>'+
    '<div class="spread pager">'+(before?'<a href="#'+before.id+'">'+icon('prev')+escapeText(before.name)+'()</a>':'<a href="#01-01">回第一课</a>')+(after?'<a href="#'+after.id+'">接着读 '+escapeText(after.name)+'()'+icon('next')+'</a>':'<a href="#plan">回到学习计划</a>')+'</div>'+
    '<a href="../walkthroughs/'+w.doc+'" target="_blank" class="muted">打开本组 Markdown 讲义</a>'
  $('#walkLookup').onclick=()=>search('walk')
  stepper(w,SOURCES[w.path].split('\n'))
  experimentFor(w)
}
