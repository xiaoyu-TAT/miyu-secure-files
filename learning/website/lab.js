/** 五个独立的教学模型和静态图册。所有状态只活在当前页面，切换实验时重新构建。
 * 对照 FileAccessPolicy.checkRead、ShareServiceImpl.content、迁移外键与阅读路径讲解。无网络调用。
 */
function intro(){
  const figure=document.createElement('figure')
  figure.className='sample'
  figure.innerHTML='<div class="filePic"><svg viewBox="0 0 120 104" width="120" height="104" aria-hidden="true"><g stroke-linejoin="round" stroke-width="1.6" fill="var(--layer)"><path d="M20 18L76 8l14 80-56 10Z" stroke="var(--muted)"/><path d="M31 12l57-4 6 82-57 4Z" stroke="var(--body)"/><path d="M43 8h43l16 16v65H43Z" stroke="var(--accent)" fill="var(--tint)"/><path d="M86 8v16h16M55 38h34M55 46h20M55 77h34M55 61v16m11-12v12m10-20v20M87 54v23" fill="none" stroke="var(--accent)"/></g></svg><strong>季度核对表.pdf</strong></div><div class="paths"><div><span>逐页预览</span><b>'+icon('check')+'允许</b></div><div><span>保存原件</span><b id="cap"></b></div><button id="try" class="soft">模拟批准下载</button></div>'
  $('article p').after(figure)
  let granted=false
  function update(){
    $('#cap').innerHTML=granted?icon('check')+'允许':'待授权'
    $('#cap').className=granted?'':'pending'
    $('#try').textContent=granted?'模拟撤销下载':'模拟批准下载'
  }
  $('#try').onclick=()=>{granted=!granted;update()}
  update()
}
const labs={arch:'系统架构',path:'请求追踪',acl:'权限判断',data:'记录变化',db:'表间关系',atlas:'离线图册'}
/** 按实验编号重建交互区域，切换实验时重新初始化本页的合成数据。 */
function lab(name){
  activeLab=Object.hasOwn(labs,name)?name:'arch'
  $('#main').innerHTML='<div class="lab"><h1>交互实验室</h1><p class="muted">使用合成数据推演关键分支。切换实验会重置模拟，不会访问业务系统。</p><nav class="switches">'+Object.entries(labs).map(([id,s])=>'<button class="soft" data-go="lab-'+id+'" aria-pressed="'+(activeLab===id)+'">'+s+'</button>').join('')+'</nav><div id="experiment"></div></div>'
  ;({arch:architecture,path:trace,acl:permissions,data:lifecycle,db:relations,atlas:gallery})[activeLab]()
}
/** 图册文件来自 diagrams 目录。小屏允许在单独的浏览器标签放大并横向查看。 */
function gallery(){
  $('#experiment').innerHTML='<h2>业务与数据图册</h2><label>选择一张图<select id="plate" class="field">'+BOOK.atlas.map((file,i)=>'<option value="'+i+'">'+escapeText(file.slice(0,-4))+'</option>').join('')+'</select></label><div id="drawing"></div>'
  function show(){
    const file=BOOK.atlas[$('#plate').selectedIndex]
    const path='../diagrams/'+encodeURIComponent(file)
    $('#drawing').innerHTML='<a href="'+path+'" target="_blank" rel="noopener"><img alt="'+escapeText(file.slice(3,-4))+'" src="'+path+'">单独打开大图</a>'
  }
  $('#plate').onchange=show
  show()
}
/** 从收录的源码路径中定位文件和起始行，找不到文件时不生成跳转按钮。 */
function codeJump(file,line=1){
  const path=Object.keys(SOURCES).find(s=>s.endsWith('/'+file))
  return path?'<button class="link" data-file="'+path+'" data-line="'+line+'">'+file+(line>1?' · '+line+' 行':'')+'</button>':''
}
/** 复用精读已校验的源文件和函数位置，避免分包后在实验室单独保留一份旧行号。 */
function lessonLine(file,method){
  return WALKS.find(w=>w.file===file&&w.name===method).start
}
/** 按下载请求的调用顺序关联页面、接口、服务、仓库和私有存储，供读者逐层对照源码。 */
function architecture(){
  const nodes=[
    ['浏览器','FileDetails.vue','根据详情里的权限显示按钮，下载时进入 run，旧信息不能保证下次请求获准。','04-10',245],
    ['请求封装','workflow.ts','合并路径和身份信息，按状态读取错误。成功后用 Blob 保存原件。','04-05',393],
    ['控制器','FileController.java','GET 映射从路径取文件编号，从已核对的会话得到操作者。','05-03',lessonLine('FileController.java','download')],
    ['文件服务','FileServiceImpl.java','控制器通过 FileService 接口进入这里。服务调用 FileAccessPolicy 判断权限，通过文件仓库读取版本，交付前记录审计。','08-08',lessonLine('FileServiceImpl.java','readContent')],
    ['数据访问','FileRepository.java','由仓库执行 SQL。文件表保存当前版本指针，授权按账号和有效期分别筛选，原件单独存放。','05-05',lessonLine('FileRepository.java','file')],
    ['私有文件目录','PrivateFileStorage.java','通过存储键定位加密正文，核对完整性。元数据可见时，原件仍有可能读取失败。','09-05',lessonLine('PrivateFileStorage.java','read')]
  ]
  $('#experiment').innerHTML='<h2>下载请求经过哪些层？</h2><div class="arch">'+nodes.map(([n,f],i)=>'<button data-layer="'+i+'"><strong>'+n+'</strong><small>'+f+'</small></button>').join('')+'</div><div id="info" aria-live="polite"></div>'
  function show(i){
    const [n,f,body,id,line]=nodes[i]
    $$('[data-layer]').forEach((b,k)=>b.setAttribute('aria-pressed',i===k))
    $('#info').innerHTML='<h3>'+n+'</h3><p>'+body+'</p><div class="spread">'+codeJump(f,line)+'<a href="#'+id+'">读这一课</a></div>'
  }
  $$('[data-layer]').forEach((b,i)=>b.onclick=()=>show(i))
  show(0)
}
/** 跟着同一请求逐步前进。授权拒绝不会进入原件读回路径，避免模拟图误导。 */
function trace(){
  const common=[
    ['点击下载','FileDetails.vue','旧页面保存着上一次的 permissions。点击进入 download()。',245],
    ['发送请求','workflow.ts','GET /api/v1/files/{fileId}/download。客户端在同源请求里携带登录身份。',393],
    ['进入控制器','FileController.java','download() 调用 files.readContent(LocalWebConfiguration.call(request), fileId, true)，末尾的 true 表示原件。',lessonLine('FileController.java','download')],
    ['检查文件与授权','FileAccessPolicy.java','checkRead 查询当前文件和有效授权。假设乙拥有查看权，下载授权另有一行。',lessonLine('FileAccessPolicy.java','checkRead')]]
  const success=[['读取加密原件','PrivateFileStorage.java','按版本的元数据读回并解密校验，成功才能继续。',lessonLine('PrivateFileStorage.java','read')],['写入成功审计','FileAccessPolicy.java','记录 FILE_DOWNLOAD 和 SUCCESS，控制器交付附件。',lessonLine('FileAccessPolicy.java','auditRead')],['浏览器开始下载','FileDetails.vue','将 Blob 转换成临时地址并触发保存。服务端无法证明用户最终保存到哪里。',245]]
  const denied=[['拒绝并记录','FileAccessPolicy.java','下载授权已撤销且没有其他下载来源。记录 DENIED，返回 403 ACL_REVOKED，不再读取正文。',lessonLine('FileAccessPolicy.java','checkRead')],['刷新当前详情','FileDetails.vue','run 捕获 403，清除旧内容并按新详情重建可用操作。',192]]
  $('#experiment').innerHTML='<h2>追踪一次下载</h2><label>请求发出前的状态<select id="scenario" class="field"><option>查看和下载均有效</option><option>保留查看，撤销下载</option></select></label><div id="journey"></div><div id="step" aria-live="polite"></div><div class="spread"><button id="back" class="soft">上一步</button><span class="muted" id="where"></span><button id="forward" class="primary">下一步</button></div>'
  let i=0,steps=[]
  function show(){
    steps=common.concat($('#scenario').selectedIndex?denied:success)
    $('#journey').innerHTML=steps.map(([t],n)=>'<button data-step="'+n+'" aria-pressed="'+(n===i)+'">'+(n+1)+'　'+t+'</button>').join('')
    $$('[data-step]').forEach((b,n)=>b.onclick=()=>{i=n;show()})
    const [n,f,text,l]=steps[i]
    $('#step').innerHTML='<h3>'+n+'</h3><p>'+text+'</p>'+codeJump(f,l)
    $('#back').disabled=i===0;$('#forward').textContent=i===steps.length-1?'重新开始':'下一步'
    $('#where').textContent=(i+1)+' / '+steps.length
  }
  $('#scenario').onchange=()=>{i=0;show()}
  $('#back').onclick=()=>{i--;show()};$('#forward').onclick=()=>{i=(i+1)%steps.length;show()};show()
}
/** 在同一个合成场景里分别判断直接访问和受邀分享，切换条件不会改变真实授权。 */
function permissions(){
  $('#experiment').innerHTML='<h2>分别判断两个入口</h2><p>假设账号已登录，PDF 原件正常。分享由另一名始终有权的创建人发出，受邀者已领取，票据和分享期限内有效。这里只切换列出的条件。</p><label>当前身份<select class="field" id="role"><option>协作成员 · 有文件功能</option><option>文件所有者 · 有文件功能</option><option>审批员 · 有文件功能</option><option>审计员 · 无文件功能</option></select></label><div class="checks">'+['直接查看有效','直接下载有效','分享邀请有效','分享允许下载'].map((s,i)=>'<label><input type="checkbox" id="c'+i+'" '+(i===0||i===2?'checked':'')+'>'+s+'</label>').join('')+'</div><div id="decision" aria-live="polite"></div><p class="muted">只推演 PDF 读取。账号切换为示例身份，未模拟所有策略与收件人校验。直接授权按每项动作的所有来源合并。</p><div class="spread">'+codeJump('FileAccessPolicy.java',lessonLine('FileAccessPolicy.java','checkRead'))+codeJump('ShareServiceImpl.java',lessonLine('ShareServiceImpl.java','content'))+'</div>'
  function show(){
    const r=$('#role').selectedIndex,owner=r===1,files=r!==3
    const [view,down,invite,share]=$$('.checks input').map(c=>c.checked)
    const can=files&&(owner||view)
    const direct=can&&(owner||down)
    const incoming=files&&invite&&!owner
    const badge=ok=>'<td class="'+(ok?'allow':'pending')+'">'+(ok?'允许':'不可用')+'</td>'
    $('#decision').innerHTML='<div class="scroll"><table><thead><tr><th>入口</th><th>预览</th><th>下载</th></tr></thead><tbody><tr><td>文件详情</td>'+badge(can)+badge(direct)+'</tr><tr><td>指定分享</td>'+badge(incoming)+badge(incoming&&share)+'</tr></tbody></table></div><p>'+(!files?'当前身份缺少文件功能，不能仅凭审计能力取得正文。':owner?'当前是所有者，按所有者规则读取。示例邀请只发给协作成员或审批员，未发给所有者。':!view?'缺少有效查看权。即使直接下载仍有效，文件详情也不能交付原件。':!down?'有查看权，文件详情下载还需要有效下载权。':'直接查看和下载条件均满足。')+'</p>'+(files&&!owner?'<p>'+(invite?(share?'邀请独立允许预览和下载。':'邀请仅允许预览。'):'单人邀请已撤销，不改变直接授权。')+'</p>':'')
  }
  $$('#experiment input,#experiment select').forEach(e=>e.onchange=show);show()
}
/** 让同一份文件依次经历申请、审批等阶段，分开观察申请状态与授权是否仍然生效。 */
function lifecycle(){
  const rows=[
    ['上传','09:00','—','—','登记 F1 并指向版本 V1。指定乙为申请人。'],
    ['申请','09:05','PENDING','—','新增 R1，请求 VIEW 和 DOWNLOAD。待审不产生读取权。'],
    ['批准','09:10','APPROVED','G1 · 生效','审批记录决定，同一事务产生有期限的联合授权 G1。'],
    ['下载','09:11','APPROVED','G1 · 生效','通过访问检查，审计追加一次 FILE_DOWNLOAD / SUCCESS。'],
    ['撤权','09:20','APPROVED','G1 · 已撤销','写 revoked_at，保留历史申请状态，其他授权须另算。'],
    ['再尝试','09:21','APPROVED','G1 · 已撤销','乙保留申请资格但无其他授权。此次拒绝，关联原授权并记录 DENIED。']]
  $('#experiment').innerHTML='<h2>一份文件的六个时刻</h2><p>拖动时间轴，观察同一份申请和对应授权。此例没有其他独立授权或邀请。</p><input type="range" min="0" max="5" value="2" id="time" aria-label="时间轴"><div class="switches" id="timeline">'+rows.map(([n],i)=>'<button data-time="'+i+'" class="soft">'+n+'</button>').join('')+'</div><div id="snapshot" aria-live="polite"></div><a href="#06-05">对照审计查询</a>'
  function show(i){
    const [n,t,status,grant,why]=rows[i]
    $('#time').value=i
    $$('[data-time]').forEach((b,j)=>b.setAttribute('aria-pressed',i===j))
    $('#snapshot').innerHTML='<h3>'+t+'　'+n+'</h3><p>'+why+'</p><div class="scroll"><table><tbody>'+[['file_entries','F1 · ACTIVE'],['file_versions','V1'],['access_requests',status],['file_acl',grant],['audit_events','本次演示至此包含 '+(i+1)+' 个关键动作']].map(([k,v])=>'<tr><td><code>'+k+'</code></td><td>'+v+'</td></tr>').join('')+'</tbody></table></div>'
  }
  $('#time').oninput=e=>show(Number(e.target.value));$$('[data-time]').forEach((b,i)=>b.onclick=()=>show(i));show(2)
}
/** 同时追踪外键的去向和反向引用。审计编号等逻辑关系不应被误画成强制外键。 */
function relations(){
  $('#experiment').innerHTML='<h2>浏览全部业务表</h2><label>选择中心表<select id="table" class="field">'+tables.map(t=>'<option value="'+t.name+'">'+t.name+' · '+t.title+'</option>').join('')+'</select></label><div id="relation"></div>'
  function show(name){
    $('#table').value=name
    const t=tables.find(x=>x.name===name)
    const from=tables.flatMap(x=>x.refs.filter(r=>r[1]===name).map(([a,,b])=>[b,x.name,a]))
    function joins(list,dir){
      return list.map(([a,target,b])=>'<button class="related" data-table="'+target+'"><small>'+a+' '+dir+' </small><strong>'+target+'</strong><small> ('+b+')</small></button>').join('')||'<span class="muted">无声明外键</span>'
    }
    $('#relation').innerHTML='<div class="rel"><div>引用本表'+joins(from,'←')+'</div><b>'+name+'</b><div>本表引用'+joins(t.refs,'→')+'</div></div><p class="muted">只画数据库外键。审计使用业务编号保留关联，未声明外键也能参与追溯。</p><h3>'+t.title+'</h3><div class="scroll"><table><thead><tr><th>字段</th><th>类型</th><th>含义</th></tr></thead><tbody>'+Object.entries(t.fields).map(([k,c])=>'<tr><td><code>'+k+'</code></td><td>'+escapeText(c.type)+'<small class="muted">'+c.flags+'</small></td><td>'+escapeText(c.note)+'</td></tr>').join('')+'</tbody></table></div><a href="#15-02">完整数据字典</a>'
    $$('[data-table]').forEach(b=>b.onclick=()=>show(b.dataset.table))
  }
  $('#table').onchange=e=>show(e.target.value);show('file_acl')
}
