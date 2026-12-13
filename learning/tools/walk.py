"""把手工核对的函数讲解与实际源码拼在一起，生成阅读站数据和可独立阅读的中文讲义。

每条讲解绑定文件名、函数名和行号。生成时从站点已有源码白名单精确取行，不去扫描私有目录。
标题与来源行错位时直接报错，避免把旧解说贴到工程中新写的函数上。
"""
import json
import re
from pathlib import Path
from textwrap import dedent
from catalog import book, put


def prose(text):
    """把正文里的泛型类型名标作行内代码，防止 Markdown 预览器把 <T> 等当成 HTML。"""
    return re.sub(r'[A-Za-z][A-Za-z0-9.]*<[A-Za-z0-9.<>]+>',lambda m:'`'+m[0]+'`',text)


def table(rows):
    """示例保留引号与首尾空格。转义正文的竖线，避免操作符被误拆为新列。"""
    def cell(text):
        return text.replace('|',r'\|').replace('\n',' ')
    lines=['| 名字 | 把值代进去 | 含义与用途 |','|---|---|---|']
    for key,example,note in rows:
        lines.append(f'| `{cell(key)}` | `{cell(example)}` | {prose(cell(note))} |')
    return '\n'.join(lines)


# 把人工编写的步骤绑定到已收录的源码。行号、函数名或示例结构不匹配时中止，避免发布错位讲解。
def read_walks(sources):
    folder=book/'walkthroughs'
    index=['# 我第一次读函数','[先看一页入门示例](../第一次读函数.md) · [在浏览器里逐步跟读](../website/index.html#walk-01-01) · [回到原教材](../README.md)',
           '先试读 [downloadFile](01-下载与预览.md)。把 F1 写在纸上，跟着找它进入了网址的哪一段。然后看 [apply](02-申请与审批.md)，找出文件编号、申请动作、理由分别去了哪里。',
           '## 先弄清五个词',
           '1. **函数**是一段能反复执行的代码。写下 `downloadFile("F1")`，就是请它为 F1 做一次下载请求。F1 是教学代号，引号表示这是一段文本。\n2. **参数**是交给它的输入。定义里写 id，调用时把 F1 填进这个位置。\n3. **字段**是带名字的一项数据。一个对象里可以同时有 id、name、permissions。看到 props.id，就读成“从 props 这组数据里取出 id”。\n4. **返回值**是调用者收到的正常结果。函数也可能只改页面、写数据库或发通知，没有需要交回的数据。\n5. **异常**表示这次走了另一条路。遇到 throw 时先停下来找谁处理这个错误，不能假设下面的 return 还会执行。',
           '## 同一份合成文件',
           '甲 U1 上传 F1《季度核对表.pdf》，当前版本 V1。乙 U2 提申请 R1，丙 U3 批准后生成授权 G1。某次网络请求的追踪号记作 T1。教学短名代表不同类型的编号，不可直接作为接口值。各讲里的分支和时刻可以独立推演。',
           '## 按业务查函数']
    parts=[]
    seen=set()
    for data in sorted(folder.glob('[0-9][0-9]-*.json')):
        group,title=data.stem.split('-',1)
        entries=json.loads(data.read_text())
        doc=['# '+title+' · 函数精读',
             '[全部函数](README.md) · [网站跟读](../website/index.html#walk-'+group+'-01)',
             '每节先读业务问题，再把示例值代入参数。行号对应本机原始文件，点源码位置可对照。F1、U2、R1、G1、T1 等均为合成短代号，真实标识符请按接口类型理解。各节按学习顺序排列，分支和辅助函数不一定每次都执行。']
        index+=[f'### [{title} · {len(entries)} 个函数]({data.stem}.md)']
        listing=[]
        for pos,item in enumerate(entries,1):
            file,name,lo,hi=(item[k] for k in ('file','name','start','end'))
            paths=[path for path in sources if Path(path).name==file]
            assert len(paths)==1,(file,paths)
            path=paths[0]
            lines=sources[path].splitlines()
            assert 1<=lo<=hi<=len(lines),(file,name,lo,hi)
            assert re.search(r'\b'+re.escape(name)+r'\b',' '.join(lines[lo-1:min(lo+3,hi)])),(file,name,lo)
            assert (path,lo) not in seen,(file,name,lo)
            seen.add((path,lo))
            assert all(item[k].strip() for k in ('title','business','failure','why'))
            for key in ('inputs','outputs'):
                assert item[key] and all(len(line)==3 and all(isinstance(s,str) and s.strip() for s in line) for line in item[key]),(name,key)
            assert len(item['steps'])>=2
            ident=f'walk-{group}-{pos:02}'
            item.update(id=ident,path=path,group=group,topic=title,doc=data.stem+'.md')
            parts.append(item)
            src='../../'+path
            listing.append(f'- [`{file} · {name}`](../website/index.html#{ident})　{item["title"]}')
            code=dedent('\n'.join(lines[lo-1:hi]))
            lang='java' if file.endswith('.java') else 'ts'
            doc += [f'## {pos:02}　{item["title"]}',prose(item['business']),
                    f'[`{file} · {name}` 第 {lo}–{hi} 行]({src}#L{lo}) · [交互讲解](../website/index.html#{ident})',
                    f'```{lang}\n{code}\n```','### 输入和用到的数据',table(item['inputs']),'### 跟着代码走']
            for ln,note in item['steps']:
                assert isinstance(ln,int) and lo<=ln<=hi and lines[ln-1].strip() and note,(file,name,ln)
                doc.extend([f'[第 {ln} 行]({src}#L{ln})　{prose(note)}'])
            doc += ['### 返回、传输与状态变化',table(item['outputs']),'### 换个条件',prose(item['failure']),'### 这样设计的理由',prose(item['why'])]
        index+=['\n'.join(listing)]
        put(data.with_suffix('.md'),'\n\n'.join(doc))
    put(folder/'README.md','\n\n'.join(index))
    return parts
