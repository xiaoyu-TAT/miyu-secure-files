#!/usr/bin/env python3
"""同步学校官网的公开师资名单，仅保留姓名、学院和师资主页。"""

import os
import re
import sys
import unicodedata
from collections import Counter
from dataclasses import dataclass
from html.parser import HTMLParser
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.parse import urljoin, urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


# 每个学院的名单抓取范围，限定站点、分页路径和可接受的资料地址。
@dataclass(frozen=True)
class Roster:
    host: str  # 该学院允许访问的主机
    college: str  # 在索引中显示的学院名称
    first_page: str  # 名单入口路径
    pagination_stem: str  # 用于识别其他页的地址前缀
    profile_prefix: str  # 学校师资主页的路径前缀
    max_pages: int  # 单个名单最多读取的页数


# 只处理校方已公开的名单页面和可核对的分页；不会访问个人主页正文或将用户问句发送给校方。
ROSTERS = (
    Roster("cee.hutb.edu.cn", "计算机学院", "/szdw/jsml", "/szdw/jsml", "/szdw/jsml/", 2),
    Roster("cee.hutb.edu.cn", "计算机学院", "/szdw/gccrc", "/szdw/gccrc", "/szdw/gccrc/", 3),
    Roster("cee.hutb.edu.cn", "计算机学院", "/szdw/yjsds", "/szdw/yjsds", "/szdw/yjsds/", 3),
    Roster("sports.hutb.edu.cn", "体育与健康学院", "/szdw/jsml", "/szdw/jsml", "/szdw/jsml/", 5),
    Roster("ggx.hutb.edu.cn", "工商管理学院", "/szdw_1", "/szdw", "/szdw/", 4),
)
MAX_HTML = 512 * 1024
ARTICLE = re.compile(r"/szdw(?:/[a-zA-Z0-9_-]+)*/content_[0-9]+(?:\.html)?/?")
NAME_LABEL = re.compile(
    r"(?P<name>[\u3400-\u4dbf\u4e00-\u9fff]{2,4}?)"
    r"(?:[\s,、，]*(?:副教授|教授|讲师|博士后|博士|硕士|教师|老师|个人简介|个人简历|个人主页|简介|简历))*"
)
STATE = Path(__file__).resolve().parents[2] / ".local"


# 不跟随重定向，保证抓取范围与已核对的站点配置一致。
class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, file, status, message, headers, new_url):
        return None


# 收集名单链接及可见文字，后续再区分分页和师资主页。
class RosterPage(HTMLParser):
    def __init__(self):
        super().__init__()
        self.title = []
        self.links = []
        self.in_title = False
        self.anchor = None

    def handle_starttag(self, tag, attributes):
        if tag == "title":
            self.in_title = True
        if tag == "a":
            href = dict(attributes).get("href")
            self.anchor = (href, []) if href else None

    def handle_data(self, text):
        if self.in_title:
            self.title.append(text)
        if self.anchor:
            self.anchor[1].append(text)

    def handle_endtag(self, tag):
        if tag == "title":
            self.in_title = False
        if tag == "a" and self.anchor:
            href, parts = self.anchor
            self.links.append((href, " ".join("".join(parts).split())))
            self.anchor = None


# 相对路径按当前页面展开，只接受指定站点内的路径。
def same_host_path(base, href, host):
    try:
        url = urlsplit(urljoin(base, href.strip()))
    except ValueError:
        return None
    if url.scheme == "https" and url.netloc == host and not url.query and not url.fragment:
        return url.path
    return None


# 读取单页名单并分别返回合格条目和后续页码。
def fetch_roster_page(opener, roster, page):
    url = f"https://{roster.host}{page}"
    request = Request(url, headers={"User-Agent": "Miyu public faculty directory", "Accept": "text/html"})
    with opener.open(request, timeout=10) as response:
        if response.status != 200 or response.headers.get_content_type() != "text/html":
            raise ValueError(f"目录页面格式不可用：{url}")
        content = response.read(MAX_HTML + 1)
    if len(content) > MAX_HTML:
        raise ValueError(f"目录页面超过大小上限：{url}")
    parsed = RosterPage()
    parsed.feed(content.decode("utf-8"))
    if not "".join(parsed.title).strip().endswith("_" + roster.college):
        raise ValueError(f"无法核对学院目录标题：{url}")

    entries = set()
    pages = set()
    for href, label in parsed.links:
        path = same_host_path(url, href, roster.host)
        if not path:
            continue
        pager = re.fullmatch(re.escape(roster.pagination_stem) + r"_([2-9])", path)
        if pager and int(pager[1]) <= roster.max_pages:
            pages.add(path)
        if not path.startswith(roster.profile_prefix) or not ARTICLE.fullmatch(path):
            continue
        name = NAME_LABEL.fullmatch(unicodedata.normalize("NFKC", label))
        if name:
            entries.add((name["name"], roster.college, f"https://{roster.host}{path.rstrip('/')}"))
    if not entries:
        raise ValueError(f"目录页面无可核对的师资主页链接：{url}")
    return entries, pages


# 逐个核对学院目录和分页结果，汇总可用的公开索引。
def collect(opener):
    entries = set()
    for roster in ROSTERS:
        visited = set()
        pending = {roster.first_page}
        while pending:
            page = min(pending)
            pending.remove(page)
            found, linked_pages = fetch_roster_page(opener, roster, page)
            entries.update(found)
            visited.add(page)
            pending.update(linked_pages - visited)
    return entries


# 先完整写入临时文件，再替换索引，防止运行中的查询读到半份名单。
def save_index(entries):
    directory = STATE / "hutb-faculty"
    if STATE.is_symlink() or directory.is_symlink():
        raise ValueError("公开师资索引目录须位于项目本机状态目录内")
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    target = directory / "official.tsv"
    # 所有官方目录均取回后才原子替换。请求或解析失败时保留上一版完整名单。
    with NamedTemporaryFile(mode="w", encoding="utf-8", prefix="faculty-", dir=directory, delete=False) as output:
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
    return target


# 仅当采集与核验全部完成时更新本机名单，失败返回非零退出码。
def main():
    try:
        entries = collect(build_opener(ProxyHandler({}), NoRedirect()))
        target = save_index(entries)
    except (OSError, ValueError) as error:
        print(f"同步未完成，原有索引保留。{error}", file=sys.stderr)
        return 1
    counts = Counter(college for _, college, _ in entries)
    print(f"已写入 {len(entries)} 条公开师资主页记录：{target}")
    for college, count in sorted(counts.items()):
        print(f"{college} {count} 条")
    return 0


if __name__ == "__main__":
    sys.exit(main())
