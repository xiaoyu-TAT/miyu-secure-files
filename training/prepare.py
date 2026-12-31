"""从公开公告建立只供筛选的本机样本池。运行 python prepare.py --work 仓库外目录 [--download]。

顺序为固定来源校验、读取正文、排除高风险条目、文档级分组、输出本人核标清单。
全文一直留在外部工作目录，不读取 output、业务库或用户上传。候选没有密级真值。
"""
import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import unicodedata
import urllib.request

BID_VERSION = 'c8d907f83e466b7d2fe1714f9b7c4d27c10f9b71'
BID = 'https://huggingface.co/datasets/Qiaowenshu/bid-announcement-zh-v1.0'
DOC = 'https://doi.org/10.6084/m9.figshare.28632464.v3'
# 文件按源站版本固定。原 test 独立存放，不能提前用其挑选训练样本或调参。
FILES = {
    'bid.parquet': (f'{BID}/resolve/{BID_VERSION}/data/train-00000-of-00001.parquet',
                    3783597, 'f1492b216342e9addaa0f1716a4d17b2415910d4ccdb3ae41b2c37761b352e1c'),
    'docfee-train.jsonl': ('https://ndownloader.figshare.com/files/53129894',
                           107610160, 'aed1eafab0d1ca5bbf4b6364fa4a65af002bd11fccbbd104e4649ae982c2c8be'),
    'docfee-test.jsonl': ('https://ndownloader.figshare.com/files/53129888',
                          3419393, 'eef543ba8eee45fb6f569978d69bfb50736b995918e20ef99a80802bbedfac84'),
}
SOURCES = {
    'bid': dict(author='Tongda / Qiaowenshu', title='Bid Announcement Dataset',
                version=BID_VERSION, page=BID, license='MIT', field='input'),
    'docfee': dict(author='Yubo Chen, Tong Zhou, Sirui Li, Jun Zhao', title='DocFEE',
                   version='3', page=DOC, license='https://creativecommons.org/licenses/by/4.0/',
                   field='content'),
}

# 公告也可能含有自然人信息。宁可整份排除，不保留带联系方式、人员名单等线索的条目。
# 这是保守筛查，未命中并不表示没有个人信息，正式入选前仍须人工逐件复核。
EXCLUDE = re.compile(
    r'联系|手机|电话|邮箱|传真|[＠@]|姓名|先生|女士|身份证|保密|机密|签字|签名|代表|负责人|'
    r'经理|总监|董事长|监事|总裁|董秘|高管|董事[^会局及保]|自然人|持有|转让|增持|质押|'
    r'股东|员工|职工|事故|伤亡|死亡|去世|逝世|身故|病故|人选|任命|简历|辞职|离职|'
    r'被告|诉讼|律师|委托人|代理人|专家|项目成员|人员名单|住址|户名|账号|账户|银行卡|'
    r'密码|口令|验证码|签章|出生|公民|工资|地址\s*:|[0-9]{17}[0-9Xx]|'
    r'(?<!\d)1[3-9]\d[ -]?\d{4}[ -]?\d{4}(?!\d)|[\ufffd\x00]|(?:\.\.\.|…+)\s*$')
LINK = re.compile(r'\[([^\]\n]*)\]\(https?://[^\s)]*\)', re.I)
CODE = re.compile(r'证券代码[:\s]*([0-9]{6})')
HAN = re.compile(r'[\u4e00-\u9fff]')


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()[:24]


def file_hash(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def check_file(path, size, expected):
    if path.stat().st_size != size or file_hash(path) != expected:
        raise ValueError('来源文件不完整或版本不符，未覆盖原件')


def obtain(folder, download):
    """不继承浏览器会话。仅首次显式下载缺失的固定文件，核验成功才发布本机副本。"""
    for name, (url, size, expected) in FILES.items():
        path = folder / name
        if not path.exists() and download:
            with tempfile.NamedTemporaryFile(dir=folder, delete_on_close=False) as output:
                with urllib.request.urlopen(url, timeout=90) as response:
                    if not response.url.startswith('https://'):
                        raise ValueError('下载重定向未使用 HTTPS')
                    while block := response.read(1024 * 1024):
                        output.write(block)
                        if output.tell() > size:
                            raise ValueError('文件超过登记大小')
                output.close()
                check_file(Path(output.name), size, expected)
                os.link(output.name, path)
        if not path.is_file() or path.is_symlink():
            raise ValueError('缺少来源文件或源路径异常')
        check_file(path, size, expected)


def iter_texts(folder):
    """只投影原公告列。公告抽取结果、指令、人工和机器混合事件标签均不参与定级。"""
    import pyarrow.parquet as pq
    with pq.ParquetFile(folder / 'bid.parquet') as parquet:
        for batch in parquet.iter_batches(batch_size=128, columns=['input']):
            for row in batch.to_pylist():
                yield 'bid', row['input']
    with (folder / 'docfee-train.jsonl').open(encoding='utf-8') as stream:
        for line in stream:
            yield 'docfee', json.loads(line)['content']


def candidate(source, raw):
    """选短且具备发布标志的整篇候选。长度限制用于整份排除，从不切掉末尾的内容。"""
    if not isinstance(raw, str) or len(raw) > 1200:
        return None
    clean = unicodedata.normalize('NFKC', raw).strip()
    if EXCLUDE.search(clean):
        return None
    if source == 'bid':
        if '原文链接地址' not in clean or not re.search('招标|中标|成交|采购|竞价|挂牌', clean):
            return None
        # 摘除网页导航链接，保留标题、公告正文和表格单元格，不下载任何外链或附件。
        clean = LINK.sub(lambda m: '' if m[1] == '原文链接地址' else m[1], clean)
        clean = re.sub(r'[#|*]+|(?:-\s*){3,}', ' ', clean)
        if '发布时间' not in clean or len(HAN.findall(clean.split('发布时间', 1)[1])) < 45:
            return None
        subject = re.search(r'(?:采购人|招标人|项目名称)\s*:?\s*([^\s:]{5,40})', clean)
        key = subject[1] if subject else clean.split('发布时间', 1)[0]
        key = ''.join(HAN.findall(key))
    elif source == 'docfee':
        match = CODE.search(clean)
        if not match or '董事会' not in clean or '特此公告' not in clean[-140:]:
            return None
        key = match[1]
    else:
        raise ValueError('来源未登记')
    # 网址、号码及文档标识不得作为捷径。含未解析链接的样本直接排除。
    if not key or re.search(r'https?://|www\.|\.com\b|\.cn\b', clean, re.I):
        return None
    clean = re.sub(r'[a-zA-Z\d_]*\d[a-zA-Z\d_-]*', '□', clean)
    clean = ' '.join(clean.split())
    if len(HAN.findall(clean)) < 60 or len(clean.encode()) > 65536:
        return None
    return clean, digest(source + '/' + key)


def select(folder):
    """优先选整篇短公告。同一主体只取一份，按正文三字组重叠率排除近似模板和事件。"""
    counts = Counter()
    buckets = {'docfee': [], 'bid': []}
    for source, raw in iter_texts(folder):
        counts[source] += 1
        item = candidate(source, raw)
        if item:
            text, group = item
            buckets[source].append((len(text), counts[source], text, group))
    chosen, inventory, groups, templates = [], [], set(), []
    for source in ('bid', 'docfee'):
        for _, index, text, group in sorted(buckets[source]):
            if group in groups:
                continue
            normalized = ''.join(HAN.findall(text))
            features = {normalized[i:i+3] for i in range(len(normalized) - 2)}
            if any(len(features & other) >= .70 * min(len(features), len(other)) for other in templates):
                continue
            ident = digest(source + ':' + text)
            chosen.append(dict(id=ident, source=source, text=text, group=group))
            inventory.append(dict(id=ident, source=source, row=index, group=group,
                                  textDigest=digest(text), review='PENDING'))
            templates.append(features)
            groups.add(group)
            if len(chosen) == 100 or (source == 'bid' and len(chosen) == 30):
                break
    return chosen, inventory, counts


def write_rows(path, rows):
    """每次原子替换机器生成的清单。人工标注另存 data/labeled，脚本绝不覆盖。"""
    with tempfile.NamedTemporaryFile(dir=path.parent, mode='w', encoding='utf-8', delete=False) as f:
        for row in rows:
            f.write(json.dumps(row, ensure_ascii=False) + '\n')
    os.replace(f.name, path)


def run(work, download=False):
    work = work.expanduser().resolve()
    repo = Path(__file__).resolve().parents[1]
    for part in ['data/raw', 'data/cleaned', 'reports']:
        dest = work / part
        if dest.resolve().is_relative_to(repo) or dest.resolve() != dest:
            raise ValueError('数据和报告必须位于独立工作目录')
        dest.mkdir(mode=0o700, parents=True, exist_ok=True)
    folder = work / 'data/raw'
    obtain(folder, download)
    chosen, inventory, counts = select(folder)
    if len(chosen) != 100 or len(set(row['source'] for row in chosen)) != 2:
        raise ValueError('筛选数量不足，不补造样本')
    pilot = work / 'data/cleaned/pilot.jsonl'
    write_rows(pilot, chosen)
    write_rows(pilot.with_name('inventory.jsonl'), inventory)
    summary = dict(sources=SOURCES, files={name: row[2] for name, row in FILES.items()},
                   changes='整篇筛选，格式规范化，排除联系方式等风险项，移除链接，掩码数字，去重。未人工核标。',
                   scanned=counts, selected=Counter(row['source'] for row in chosen),
                   short350=sum(len(row['text']) <= 350 for row in chosen),
                   groups=len(set(row['group'] for row in chosen)), sha256=file_hash(pilot))
    write_rows(work / 'reports/prepare.json', [summary])
    return summary


if __name__ == '__main__':
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--work', type=Path, required=True)
    parser.add_argument('--download', action='store_true')
    args = parser.parse_args()
    try:
        print(json.dumps(run(args.work, args.download), ensure_ascii=False))
    except (ValueError, OSError, KeyError, RuntimeError, ImportError):
        # 下载异常的原始消息可能包含临时地址，解析异常可能包含正文。
        parser.exit(1, '未生成候选。请核对外部目录、网络、来源版本及 Python 依赖。\n')
