"""在 learning/ 以内生成静态阅读包。执行顺序为提取字典、解析章节、校验链接、写出索引。

浏览器无需构建环境，也无需网络。只收录指定源码目录的文本，不扫描运行目录和用户数据。
"""
import html
import json
import re
import os
from urllib.parse import unquote, urlsplit
from bs4 import BeautifulSoup
from markdown_it import MarkdownIt
from pygments import highlight
from pygments.formatters import HtmlFormatter
from pygments.lexers import get_lexer_by_name
from pygments.util import ClassNotFound
from catalog import schema, api, put, book, root, reference
from walk import read_walks

site=book/'website'
# 先更新自动生成的速查页，再建立课程清单，保证本次打包已包含当前接口和表结构。
tables=schema()
api_stats=api()
files=sorted(book.glob('[0-9][0-9]-*/*.md'))
ids={f: f.parent.name[:2]+'-'+(f.name[:2] if f.name[:2].isdigit() else '99') for f in files}
assert len(ids)==len(set(ids.values()))
groups={f.parent.name[:2]:f.parent.name[3:] for f in files}
pages=[]
errors=[]
counts={'内部引用':0,'外部参考':0,'面试题':0,'章节自测':0}
# 明确白名单，不跟随源码树以外的符号链接。其他脚本及文档仅链接到本地文件。
sources={}
for folder,ext in [('frontend/src',{'.vue','.ts','.css'}),('backend/src/main/java',{'.java'}),('backend/src/main/resources/db/migration',{'.sql'})]:
    for f in sorted((root/folder).rglob('*')):
        if f.suffix in ext and f.resolve()==f:
            sources[f.relative_to(root).as_posix()]=f.read_text()
for name in ['frontend/tsconfig.json','learning/exercises/answers.mjs','learning/exercises/check.mjs','frontend/index.html','frontend/vite.config.ts','frontend/package.json','backend/pom.xml','backend/src/main/resources/application.yml','backend/src/main/resources/application-mysql.yml','backend/src/main/resources/application-https.yml']:
    f=root/name
    if f.resolve()==f:sources[name]=f.read_text()

# 分层后新增接口、数据对象或仓库类时，提醒维护者同时补充 IDEA 阅读索引。
java_index=book/'05-后端基础与源码精读'/'类与方法速查.md'
indexed=set(re.findall(r'\]\(\.\./\.\./(backend/src/main/java/[^)#]+\.java)',java_index.read_text()))
java_files={name for name in sources if name.startswith('backend/src/main/java/')}
if indexed!=java_files:
    raise SystemExit('请核对后端类与方法速查中的源文件\n'+'\n'.join(sorted(indexed^java_files)))

def code_block(tokens,i,options,env):
    """按代码块语言着色。未知类型一律作为纯文本，禁止直接解释文档内的 HTML。"""
    token=tokens[i]
    kind=token.info.split()[0] if token.info else 'text'
    raw=token.content.rstrip('\n')
    try:
        rich=highlight(raw,get_lexer_by_name(kind),HtmlFormatter(nowrap=True)).rstrip('\n')
    except ClassNotFound:
        rich=html.escape(raw)
    return '<div class="codebox"><div class="lang">'+html.escape(kind)+'</div><pre><code>'+''.join('<span class="line">'+line+'</span>\n' for line in rich.splitlines())+'</code></pre></div>'

md=MarkdownIt('commonmark',{'html':False}).enable(['table','strikethrough'])
md.renderer.rules['fence']=code_block

def convert(f,raw):
    """教材与站点共用正文。题目在阅读器中默认折叠答案，源码链接定位原文件或站内源码视图。"""
    h,body=raw.split('\n',1)
    assert h.startswith('# '),f
    title=h[2:].strip()
    question=answer=''
    match=re.search(r'^> 自测[：:]\s*(.*?)\n\s*> 答案[：:]\s*([^\n]+)\s*$',body,re.M)
    if match:
        counts['章节自测']+=1
        question,answer=[md.renderInline(s.strip()) for s in match.groups()]
        body=body[:match.start()]+body[match.end():]
    dom=BeautifulSoup(md.render(body),'html.parser')
    for a in dom.select('a[href]'):
        url=urlsplit(a['href'])
        if url.scheme in ['http','https']:
            counts['外部参考']+=1
            a['rel']='noopener noreferrer'
            a['target']='_blank'
            continue
        if not url.path:continue
        path=(f.parent/unquote(url.path)).resolve()
        if not path.is_relative_to(root) or '.local' in path.parts or not path.exists():
            errors.append(f'{f.name} 引用无效 {path}')
            continue
        counts['内部引用']+=1
        key=path.relative_to(root).as_posix()
        if m:=re.match(r'L(\d+)',url.fragment):
            if int(m[1])>len(path.read_text().splitlines()):
                errors.append(f'{f.name} 行号越界 {key} {m[1]}')
        if path==site/'index.html' and url.fragment.startswith('walk-'):
            a['href']='#'+url.fragment
        elif path in ids:
            a['href']='#'+ids[path]
        else:
            a['href']=os.path.relpath(path,site)+('#'+url.fragment if url.fragment else '')
            a['target']='_blank'
            a['rel']='noopener'
            if key in sources:
                a['data-file']=key
                if m:a['data-line']=m[1]
    for t in dom.select('table'):
        t.wrap(dom.new_tag('div',attrs={'class':'scroll','tabindex':'0'}))
    if f.parent.name.startswith('14-'):
        for head in dom.select('h3'):
            if not re.match(r'^\d+\.',head.get_text()):continue
            counts['面试题']+=1
            d=dom.new_tag('details',attrs={'class':'exam'})
            head.insert_before(d)
            while head.next_sibling and head.next_sibling.name not in ('h2','h3'):
                d.append(head.next_sibling.extract())
            head.name='summary'
            d.insert(0,head.extract())
    return dict(id=ids[f],title=title,group=ids[f][:2],path=f.relative_to(book).as_posix(),body=str(dom),q=question,a=answer,plain=dom.get_text(' ',strip=True)+' '+BeautifulSoup(question+' '+answer,'html.parser').get_text())

for f in files:
    pages.append(convert(f,f.read_text().strip()))


# 预先生成阅读顺序和可勾选日历。根据文件编号解析真实标题，以免目录改名后生成坏链。
learning_plan=[
('讲出一份文件的故事','01-01 01-02','画出申请和邀请两条线，标记各自的撤销人'),
('认识五个岗位','01-03 01-04 01-05','区分规格、实现、真实运行和验收证据'),
('浏览器与异步数据','02-01 02-02 02-03','画出两次请求倒序返回时的页面状态'),
('读懂 Java 与容器','02-04 02-05','圈出方法参数、返回值和依赖'),
('看懂本机运行','03','辨认三类端口、配置、构建与脚本'),
('从 Vue 入口读起','04-01 04-02 04-03','找出根组件与分页事件的传递方向'),
('登录与路由','04-04 04-05 04-06','说明一次 401 的处理过程'),
('布局与文件工作台','04-07 04-08 04-09','画出列表、上传与过时响应之间的关系'),
('文件、申请和分享','04-10 04-11 04-12','找出按钮可见条件与服务端复核点'),
('专题组件与前端复盘','04-13 04-14 04-15 04-16 04-17 04-99','从组件索引反查一个状态来源'),
('Java 对象与请求映射','05-01 05-02 05-03','从控制器追到服务实现，再找执行 SQL 的仓库方法'),
('会话、查询、事务','05-04 05-05 05-06','说出一次读锁和一次写操作的作用'),
('后端规则复盘','05-07 05-08 05-09 05-10 05-99','区分审批、授权和分享连续性'),
('数据库与第一条 SQL','06-01 06-02 06-03','手算左连接，解释空值和迁移顺序'),
('并发与审计','06-04 06-05 15-02','找出一个防重约束和一个时间边界'),
('接口契约','07 15-03 15-04','解释每个输入字段，区分路径存在与实际可用'),
('登录到存储','08-01 08-02 08-03 08-04 08-05','复述从验证码到上传登记的顺序'),
('查看、下载和审批','08-06 08-07 08-08 08-09 08-10','用一份 PDF 对比查看和下载'),
('到期与分享','08-11 08-12 08-13 08-14 08-15','在实验室分别撤销两种访问路径'),
('角色、审计与知识问答','08-16 08-17 08-18 08-19 08-20','区分权限、证据和内容来源'),
('文件进入系统','09-01 09-02 09-03 09-04','说明传输、格式、配额和加密各管哪一段'),
('文件交付与恢复','09-05 09-06 09-07 09-08','区分授权失败和原件故障'),
('知识范围和检索','10-01 10-02 10-03','手算点积，解释权限过滤为什么先做'),
('模型、校园与分级','10-04 10-05 10-06','列出失权、超时和手动确认三条路径'),
('调试与断言','11','从一次异常倒查到具体断言'),
('构建与部署边界','12 15-05','辨认源码、构建产物和正在运行的实例'),
('实战练习上','13-01 13-02 13-03','完成小练习并核对参考答案'),
('实战练习下','13-04 13-05 15-06','为扩展功能画出授权和审计边界'),
('口述与答辩上','14-01 14-02 14-03','合上答案，抽取十题口述并对照源码'),
('复现与复盘','14-04 14-05 15-01','复画第一天的图，解释每一个失败分支')]
plan=['# 30 天学习路线与进度表','每天先读指定章节，再不看材料完成当天任务。章节多时可拆成两天。站内进度按逐篇标记计算，Markdown 勾选仅用于手写记录。']
scheduled=set()
for i,(subject,matches,task) in enumerate(learning_plan,1):
    day=[p for p in pages if p['group'] in matches.split() or p['id'] in matches.split()]
    scheduled.update(p['id'] for p in day)
    plan+=['## 第 %02d 天 · %s'%(i,subject),'\n'.join(f"- [ ] [{p['title']}]({p['path']})" for p in day),f'完成标准：{task}。']
planfile=book/'00-学习路线与进度表.md'
put(planfile,'\n\n'.join(plan))
ids[planfile]='plan'
calendar=convert(planfile,planfile.read_text().strip())
primer=book/'第一次读函数.md'
ids[primer]='walk-start'
walk_intro=convert(primer,primer.read_text().strip())
del ids[primer]
if errors:raise SystemExit('\n'.join(errors))
index=['# 按专题读完密屿','从[总入口](README.md)选择路线，或按[30 天计划](00-学习路线与进度表.md)阅读。编号 99 用于组件和类型速查。','刚接触代码时可以先看[第一次读函数](第一次读函数.md)，再用[函数目录](walkthroughs/README.md)按业务选择讲解。']
for group,name in groups.items():
    index+=['## '+group+' · '+name, '\n'.join(f"- [{p['id']}　{p['title']}]({p['path']})" for p in pages if p['group']==group)]
put(book/'00-完整目录.md','\n\n'.join(index))
terms=[list(map(str.strip,s.strip('|').split('|'))) for s in (reference/'01-专业术语.md').read_text().splitlines() if s.startswith('| ')][2:]
atlas=[p.name for p in sorted((book/'diagrams').glob('*.svg'))]
assert len(atlas)==10 and len(tables)==22 and sum(len(t['refs']) for t in tables)==31
assert counts['面试题']==100 and all(p['q'] and p['a'] for p in pages)
assert scheduled==set(ids.values())-{'plan'},'新增篇目需同步学习计划'
data=dict(groups=groups,pages=pages,calendar=calendar,tables=tables,terms=terms,atlas=atlas,walkIntro=walk_intro)
walks=read_walks(sources)
assert set(re.findall(r'href="#(walk-[^"]+)"',walk_intro['body']))<={w['id'] for w in walks}
for filename,name,obj in [('book.js','BOOK',data),('sources.js','SOURCES',sources),('walks.js','WALKS',walks)]:
    put(site/filename,'// 由 tools/build.py 生成。修改原始文件后重新构建。\nwindow.'+name+'='+json.dumps(obj,ensure_ascii=False,separators=(',',':'))+';')
missing=set(ids.values())-scheduled-{'plan'}
print(len(pages),len(sources),len(terms),counts,api_stats,'计划外',missing)
put(book/'tools'/'覆盖记录.md',f"""# 教材构建覆盖记录

静态核对项目源码、迁移及文档。生成器未连接数据库或真实业务服务。

- {len(groups)} 个专题，共 {len(pages)} 篇，{counts['章节自测']} 道章末自测，{counts['面试题']} 道面试题，{len(terms)} 个术语。
- 另有[第一次读函数](../第一次读函数.md)和[按业务分组的函数精读](../walkthroughs/README.md)，覆盖 {len(walks)} 个函数，共 {sum(len(w['steps']) for w in walks)} 步，包含 {sum(len(w['inputs'])+len(w['outputs']) for w in walks)} 项输入、输出及相关状态说明。同一行可分多步，跨层的同名字段会分别讲解。函数名、起止范围与非空步骤行在构建时核对。
- {len(tables)} 张业务表和 {sum(len(t['fields']) for t in tables)} 个字段。数据字典针对 V1–V11 源文件，不包含数据库工具内部表。
- 控制器与契约按方法及路径比较，{api_stats[0]} 个匹配，{api_stats[1]} 个未匹配，{api_stats[2]} 个固定路径特例。消息表含 {api_stats[3]} 个错误码。
- 校验 {counts['内部引用']} 个站内与本地链接及其起始行范围，{counts['外部参考']} 个外部引用未做自动可用性检查。收录 {len(sources)} 份前后端与迁移等源码文本用于站内阅读。
- 学习计划未排入的篇目数为 {len(missing)}。源码索引按文件覆盖，课程重点精读核心路径，非逐行全量注释。
""")
