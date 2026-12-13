"""从本项目约定格式的迁移、控制器和契约提取速查表。只读代码，不连接数据库。

这里有意限制输入格式，新增迁移必须先核对结构变化，防止词法提取静默给出过期结论。
"""
from pathlib import Path
import re
import yaml

book = Path(__file__).resolve().parents[1]
root = book.parent
db = root/'backend/src/main/resources/db/migration'
backend = root/'backend/src/main/java/com/miyu/backend'
reference = book/'15-项目速查手册'
reference.mkdir(exist_ok=True)


# 将生成的速查内容写入约定文件，便于教材和离线站点共用同一份数据。
def put(file, text):
    file.parent.mkdir(exist_ok=True)
    file.write_text(text.strip()+'\n',encoding='utf8')


# 将项目文件转换成相对教材的源码链接，需要精读时再附上具体行号。
def link(file, line=None):
    return '../../'+file.relative_to(root).as_posix()+(f'#L{line}' if line else '')


def schema():
    """V8 对已有列的注释替代旧文案。保留建表与新增列的出处，另列外键关系。"""
    tables = {}
    sql = sorted(db.glob('V*__*.sql'),key=lambda f:int(f.name[1:].split('_')[0]))
    assert len(sql)==11, '迁移数量已变化，请更新并复核数据字典'
    for f in sql:
        table=None
        source=f.read_text()
        for n,line in enumerate(source.splitlines(),1):
            m=re.match(r'(?:CREATE|ALTER) TABLE (\w+)',line)
            if m:
                table=m[1]
                if line.startswith('CREATE'):
                    tables[table]=dict(name=table, title='', fields={},refs=[],keys=[],path=link(f,n),version=f.name.split('_')[0])
                line=line[m.end():].strip()
            if not table: continue
            t=tables[table]
            if c:=re.search(r"COMMENT\s*=\s*'([^']+)'",line):
                t['title']=c[1]
            line=line.strip().rstrip(',')
            if 'FOREIGN KEY' not in line and (k:=re.search(r'(?:^| )((?:PRIMARY KEY|UNIQUE(?: KEY)?|KEY) (?:\w+ )?\(.+?\));?$',line)):
                t['keys'].append(k[1])
            col=re.match(r'(?:(?:ADD|MODIFY) COLUMN )?`?([a-z]\w*)`?\s+((?:tinyint|int|bigint|char|varchar|datetime|enum|binary|boolean|json|text|blob|varbinary|smallint)\b.*)$',line,re.I)
            if col:
                name,desc=col.groups()
                desc,_,comment=desc.partition(' COMMENT ')
                desc=desc.rstrip(';,')
                typ=re.split(r'\s+(?:CHARACTER|NOT|PRIMARY|NULL|UNIQUE|DEFAULT|GENERATED|AFTER)\b',desc,flags=re.I)[0]
                old=t['fields'].get(name,{})
                if 'PRIMARY KEY' in desc or ' UNIQUE' in desc:
                    t['keys'].append(('PRIMARY KEY' if 'PRIMARY KEY' in desc else 'UNIQUE')+' ('+name+')')
                flags='生成列' if 'GENERATED ALWAYS' in desc else '必填' if 'NOT NULL' in desc or 'PRIMARY KEY' in desc or old.get('flags')=='必填' else '可空'
                t['fields'][name]=dict(type=typ, flags=flags, note=comment.strip("';"), path=old.get('path',link(f,n)))
            if line.endswith(';'): table=None
        for block in re.split(r'(?=(?:CREATE|ALTER) TABLE )',source):
            if not (hit:=re.match(r'(?:CREATE|ALTER) TABLE (\w+)',block)):continue
            for a,other,b in re.findall(r'FOREIGN KEY\s*\(([^)]+)\)\s*REFERENCES\s+(\w+)\s*\(([^)]+)\)',block):
                tables[hit[1]]['refs'].append([a,other,b])
    assert len(tables)==22
    rules=(db/'afterMigrate.sql').read_text()
    rows=['# 数据字典与表间关系','按建表顺序读。字段链接回到首次定义，类型和含义结合 V8 及后续迁移。必填指列不接受空值，有默认值时可省略。生成列由数据库计算。键摘要不含全部检查约束，完整定义以迁移为准。','账号授权取自 [afterMigrate.sql]('+link(db/'afterMigrate.sql')+')。同一张表的多条授权合并阅读。']
    for name,t in tables.items():
        assert t['title'] and t['fields'],name
        perms=re.findall(r'GRANT (.*?) ON miyu\.'+name+r' TO ',rules)
        rows += [f"## {name} · {t['title']}",f"[{t['version']} 建表]({t['path']}) · 应用账号 `{' / '.join(perms)}`"]
        rows+=['键摘要：'+'，'.join('`'+s+'`' for s in t['keys']) if t['keys'] else '键约束请见建表定义。']
        if t['refs']:
            rows+=['外键：'+'，'.join(f'`{a}` → `{other}({b})`' for a,other,b in t['refs'])]
        lines=['| 字段 | 类型 | 空值 | 作用 |','|---|---|---|---|']
        for k,c in t['fields'].items():
            assert c['note'],(name,k,c)
            lines.append(f"| [`{k}`]({c['path']}) | `{c['type']}` | {c['flags']} | {c['note']} |")
        rows.append('\n'.join(lines))
    rows += ['> 自测：哪三个字段一起保证授权关联的是同一文件、同一申请人的那笔申请？',
             '> 答案：file_acl 的 file_id、subject_id 和 source_access_request_id 组成外键，对应 access_requests 的 file_id、applicant_id 和 id。']
    put(reference/'02-数据库完整数据字典.md','\n\n'.join(rows))
    return list(tables.values())


def request_sites():
    """手工选取代表性调用行。动态路径按构造函数定位，一个操作可能同时有多个页面调用。"""
    sites = {
        'api/workflow.ts': {'createLoginCaptcha':343,'login':350,'refreshSession':360,'logout':370,
            'changePassword':376,'deleteAcl':382,'previewFile':387,'downloadFile':394,'createShare':399,
            'inspectShareLink':404,'redeemShareLink':409,'previewSharedFile':414,'downloadSharedFile':414,
            'revokeShare':424,'revokeShareInvitation':424,'askKnowledgeQuestion':307,'searchCampusWebPages':313,
            'summarizeCampusWebPages':318,'suggestFileClassification':324,'loadLocalClassificationFixture':332},
        'LiveWorkspace': {'getProfile':111,'listKnowledgeBases':118},
        'EmployeeFiles': {'listFiles':98,'listAccessRequests':110,'getAccessRequest':126},
        'UploadFilePanel': {'getFileCapabilities':52,'uploadFile':212,'listDirectoryUsers':59},
        'FileDetails': {'getFile':149,'listAcl':159,'requestAccess':214},
        'ReviewRequests': {'decideAccessRequest':131},
        'ShareManager': {'listShares':71,'getShare':109},
        'RoleSettings': {'listWorkspaceRolePolicies':118,'saveWorkspaceRolePolicy':166},
        'KnowledgeDirectory': {'listReadableKnowledgeTopics':47},
        'HutbKnowledgeSource': {'getHutbKnowledgeSource':41},
        'HutbKnowledgeManagement': {'listHutbManagement':58,'syncHutbCorpus':74,'publishHutbSourceVersion':84,'changeHutbReadMembership':92},
        'AuditLog': {'listAuditEvents':89},'AuditOverview': {'getAuditSummary':91}
    }
    calls = {}
    for name,ops in sites.items():
        file = root/'frontend/src'/(name if name.endswith('.ts') else 'components/'+name+'.vue')
        for op,line in ops.items():
            calls[op]=f'[{file.name} · {line}]({link(file,line)})'
    return calls


def api():
    """只匹配方法和路径。额外记录字面量校园路由，它在契约中由通用问题模板覆盖。"""
    spec=root/'docs/openapi.yaml'
    raw=spec.read_text()
    contract=yaml.safe_load(raw)
    code={}
    for f in sorted((backend/'controller').rglob('*Controller.java')):
        lines=f.read_text().splitlines()
        base=''
        for i,line in enumerate(lines):
            if m:=re.search(r'@RequestMapping\("/api/v1([^"]*)"',line):
                base=m[1]
            if m:=re.search(r'@(Get|Post|Delete|Put|Patch)Mapping(?:\((?:path = )?"(.*?)")?',line):
                method=m[1].upper()
                path=base+(m[2] or '')
                signature=' '.join(lines[i+1:i+5])
                func=re.search(r'(\w+)\(',signature)[1]
                assert (method,path) not in code, f'控制器路由重复，请复核 {f.name} {method} {path}'
                code[method,path]=f'[{f.stem}.{func}]({link(f,i+1)})'
    sites=request_sites()
    mapped=[]
    planned=[]
    for path,ops in contract['paths'].items():
        for verb,op in ops.items():
            if verb not in ('get','post','put','patch','delete'): continue
            key=verb.upper(),path
            loc=raw[:raw.index('operationId: '+op['operationId']+'\n')].count('\n')+1
            dest=code.pop(key,None)
            row=f"| `{key[0]} {path}` | [{op['operationId']}]({link(spec,loc)}) | "+(dest or '未匹配')+" |"
            (mapped if dest else planned).append(row+(' '+sites[op['operationId']]+' |' if dest else ''))
    assert mapped, '未读到业务接口，请检查控制器所在包和请求映射格式'
    lines=['# 接口与控制器对应表','比较 [OpenAPI]('+link(spec)+') 与 `controller` 包下的控制器。省略前缀 `/api/v1`。这是方法和路径的静态对照，不能证明配置已启用、字段完全一致或某个页面已调用。点击操作名查输入输出，点击方法名查接收端。页面组件与请求组合请对照第八章。',
           f'共 {len(mapped)+len(planned)} 个契约操作，{len(mapped)} 个匹配，{len(planned)} 个未匹配。另有 {len(code)} 条控制器映射未以相同路径单列。']
    for title,items in [('找到同方法同路径的控制器',mapped),('尚未匹配，含规划能力',planned),('额外映射，注意路径特例',[f'| `{m} {p}` | 特例或未单列 | {d} |' for (m,p),d in code.items()])]:
        head = '| 请求 | 契约操作 | 后端方法 | 前端调用示例 |\n|---|---|---|---|' if items is mapped else '| 请求 | 契约操作 | 后端方法 |\n|---|---|---|'
        lines+=['## '+title,head+'\n'+'\n'.join(items)]
    lines+=['校园问题固定路径与 `{scopeId}/questions` 这一通用模板相交。授权、知识库开关和请求字段仍需逐一核实。']
    lines+=['> 自测：为什么不能从 createAcl 操作名推断工作台一定有新增授权按钮？',
            '> 答案：契约覆盖规划。要同时核对后台映射、前端调用和运行条件。审批产生授权也不等于开放独立创建接口。']
    put(reference/'03-接口对应表.md','\n\n'.join(lines))
    src=backend/'exception/LocalResponses.java'
    messages=re.findall(r'Map.entry\("(\w+)", "([^"]+)"\)',src.read_text())
    rows=['# 业务错误码与排查','先记操作、时间、请求编号和错误码。不要留存凭据、分享地址、私有内容或完整请求。下面提取 [LocalResponses]('+link(src)+') 的消息表。审计原因、浏览器网络故障和其他内部错误可能使用不同的代码。','## 判断从哪里开始','401 先区分登录会话与分享短期凭证。403 看当前动作、身份和有效授权。404 还可能是不可见。409 先核对最新状态再操作。413 看单件大小。422 结合具体业务码判断，例如 QUOTA_EXCEEDED 表示账号剩余配额不足。415 区分上传格式不符与不支持预览。遇到 5xx，先保留请求号，经授权查相应事件，避免反复提交写操作。','## 消息对照','| 业务码 | 用户反馈 |\n|---|---|\n'+'\n'.join(f'| `{k}` | {v} |' for k,v in messages)]
    rows+=['> 自测：一个 415 是否足以判断文件丢失？',
           '> 答案：不够。先看是上传格式被拒还是预览格式不支持，再查具体业务码。找不到原件另有 FILE_CONTENT_MISSING。']
    put(reference/'04-错误码与排查.md','\n\n'.join(rows))
    return len(mapped),len(planned),len(code),len(messages)


if __name__=='__main__':
    tables=schema()
    print('表、字段、接口统计',len(tables),sum(len(t['fields']) for t in tables),api())
