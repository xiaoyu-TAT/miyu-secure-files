#!/usr/bin/env python3
"""同步学校机构设置页，只保留公开机构名称和官网链接。"""

import argparse
from base64 import b64decode
from html.parser import HTMLParser
import os
from pathlib import Path
import re
import sys
from tempfile import NamedTemporaryFile
from urllib.parse import unquote, urljoin, urlsplit, urlunsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


BACKEND = Path(__file__).resolve().parents[2]
DOMAIN = "hutb.edu.cn"
# 固定来源和合理的条目数下限用来识别错误页及目录结构变化。
DIRECTORIES = (("jxyb", "教学机构", 15), ("dzgl", "党政管理", 10), ("jfzs", "教辅机构", 4))
MAX_HTML_BYTES = 512 * 1024
NAME = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff、（）]{2,48}")
WRAPPED_LINK = re.compile(r"javascript:openexternallink\('([A-Za-z0-9+/=]{1,256})'\)")


# 禁止自动跳至未配置的目录地址，避免把跳转页误作有效名单。
class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, file, status, message, headers, new_url):
        return None


class DirectoryPage(HTMLParser):
    """只取机构设置正文的表格行，忽略导航、站点下拉框和页面其他栏目。"""

    def __init__(self):
        super().__init__()
        self.content_depth = 0
        self.row = None
        self.links = []
        self.anchor = None
        self.rows = []
        self.title = []
        self.in_title = False

    def handle_starttag(self, tag, attributes):
        options = dict(attributes)
        if tag == "title":
            self.in_title = True
        if tag == "div" and (self.content_depth or "ejcon" in (options.get("class") or "").split()):
            self.content_depth += 1
        if not self.content_depth:
            return
        if tag == "tr":
            self.row = []
            self.links = []
        if tag == "a" and self.row is not None and options.get("href"):
            self.anchor = (options["href"], [])

    def handle_data(self, text):
        if self.in_title:
            self.title.append(text)
        if self.row is not None:
            self.row.append(text)
        if self.anchor is not None:
            self.anchor[1].append(text)

    def handle_endtag(self, tag):
        if tag == "title":
            self.in_title = False
        if tag == "a" and self.anchor is not None:
            href, fragments = self.anchor
            self.links.append((clean_label(fragments).strip("（）"), href))
            self.anchor = None
        if tag == "tr" and self.row is not None:
            self.rows.append((clean_label(self.row), self.links))
            self.row = None
        if tag == "div" and self.content_depth:
            self.content_depth -= 1


# 拼接标签内的多段文字，消除排版空白带来的名称差异。
def clean_label(fragments):
    return "".join("".join(fragments).split())


def official_link(base, href):
    """部分官网链接由站点编码后放在 HTML 属性里，解码为 URL 后继续核对域名。"""
    wrapped = WRAPPED_LINK.fullmatch(href.strip())
    if wrapped:
        href = unquote(b64decode(wrapped[1], validate=True).decode("ascii"))
    url = urlsplit(urljoin(base, href))
    if (url.scheme == "https" and url.hostname
            and (url.hostname == DOMAIN or url.hostname.endswith("." + DOMAIN))
            and url.netloc == url.hostname and not url.query and not url.fragment
            and re.fullmatch(r"/[a-zA-Z0-9/_.-]*", url.path or "/")):
        return urlunsplit((url.scheme, url.netloc, url.path or "/", "", ""))
    return None


# 从页面提取机构名与公开链接，先过滤再交给目录完整性检查。
def parse_rows(page, source):
    entries = set()
    for label, raw_links in page.rows:
        if not NAME.fullmatch(label):
            continue
        links = [(name, official_link(source, href)) for name, href in raw_links]
        verified = [(name, url) for name, url in links if NAME.fullmatch(name) and url]
        if len(verified) > 1:
            # 并列写在同一行的两个正式机构各自指向自己的站点。
            entries.update(verified)
        else:
            homepage = verified[0][1] if verified else source
            entries.add((label, homepage))
    return entries


# 核对目录页面与最低条目数，避免将错误页当作空目录发布。
def fetch_directory(opener, slug, label, minimum):
    source = f"https://{DOMAIN}/jgsz/{slug}"
    request = Request(source, headers={"User-Agent": "Miyu public organization directory", "Accept": "text/html"})
    with opener.open(request, timeout=10) as response:
        if response.status != 200 or response.headers.get_content_type() != "text/html":
            raise ValueError(f"机构页面格式不可用：{source}")
        content = response.read(MAX_HTML_BYTES + 1)
    if len(content) > MAX_HTML_BYTES:
        raise ValueError(f"机构页面超过大小上限：{source}")
    page = DirectoryPage()
    page.feed(content.decode("utf-8"))
    if clean_label(page.title) != f"{label}_机构设置_湖南工商大学":
        raise ValueError(f"无法核对学校机构页面标题：{source}")
    entries = parse_rows(page, source)
    if not minimum <= len(entries) <= 100:
        raise ValueError(f"无法核对完整机构列表：{source}")
    return entries


# 先在目标目录写好完整临时文件，再替换原索引。
def save_index(target, entries):
    if target.parent.is_symlink() or target.parent.parent.is_symlink():
        raise ValueError("机构索引目录须位于项目内")
    target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    # 全部目录核对成功后才原子替换。同步中断时仍能读到上一份完整目录。
    with NamedTemporaryFile(mode="w", encoding="utf-8", prefix="organizations-", dir=target.parent,
                            delete=False) as output:
        staged = Path(output.name)
        try:
            for row in sorted(entries):
                output.write("\t".join(row) + "\n")
            output.flush()
            os.fsync(output.fileno())
            output.close()
            os.replace(staged, target)
        finally:
            staged.unlink(missing_ok=True)


# 合并通过检查的机构目录，任一来源异常时保留上次的有效结果。
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bundle", action="store_true", help="更新随代码发布的校方机构目录快照")
    args = parser.parse_args()
    directory = BACKEND / "src/main/resources/knowledge" if args.bundle else BACKEND / ".local/hutb-organizations"
    target = directory / ("hutb-organizations.tsv" if args.bundle else "official.tsv")
    try:
        opener = build_opener(ProxyHandler({}), NoRedirect())
        entries = set().union(*(fetch_directory(opener, *source) for source in DIRECTORIES))
        save_index(target, entries)
    except (OSError, ValueError) as error:
        print(f"同步未完成，原有机构索引保留。{error}", file=sys.stderr)
        return 1
    print(f"已写入 {len(entries)} 条校方公开机构记录：{target}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
