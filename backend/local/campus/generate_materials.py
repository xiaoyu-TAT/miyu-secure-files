#!/usr/bin/env python3
"""生成湖南工商大学主题的合成资料及导入清单。离线运行，需要 python-docx、reportlab、XlsxWriter。

入口读取同目录的 36 个教学情境。每个情境分别交付操作指引、研判案例、交接底稿和核对台账。
先在临时目录完整生成，再发布到指定的空目录；此脚本不访问业务库，也不处理账号凭据。
"""

import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import shutil
import tempfile
from xml.sax.saxutils import escape

from docx import Document
from docx.oxml.ns import qn
from docx.shared import Cm, Pt, RGBColor
from reportlab.lib import colors
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import ParagraphStyle
from reportlab.lib.units import mm
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab.platypus import Paragraph, SimpleDocTemplate, Spacer, Table, TableStyle
import xlsxwriter

SCHOOL = "湖南工商大学主题 · 课程演示合成资料"
DISCLAIMER = "场景、数量及编号均为课堂练习设定，不作为校方办事依据。"
PEOPLE = {
    "jw": "教务资料员",
    "js": "商科任课教师",
    "sp": "学院审批员",
    "gl": "校园平台管理员",
}
SOURCE = Path(__file__).with_name("scenarios.tsv")


def tasks():
    """检查资料源的字段、计量和协作双方。每一案例需有实际差异，才能用于复核演练。"""
    with SOURCE.open(encoding="utf-8", newline="") as source:
        records = list(csv.DictReader(source, delimiter="\t"))
    titles = set()
    for index, task in enumerate(records, start=1):
        if None in task or any(not v for v in task.values()) or task["场景"] in titles:
            raise ValueError(f"第 {index} 条场景不完整或标题重复")
        titles.add(task["场景"])
        task["code"] = f"HC-{index:03}"
        task["steps"] = task["办理步骤"].split("｜")
        task["items"] = []
        for entry in task["样例"].split("；"):
            label, baseline, checked = entry.split("|")
            task["items"].append((label, int(baseline), int(checked)))
        if (
            len(task["steps"]) != 3
            or len(task["items"]) != 3
            or task["归属"] not in PEOPLE
            or task["申请人"] not in PEOPLE
            or task["归属"] == task["申请人"]
            or all(a == b for _, a, b in task["items"])
        ):
            raise ValueError(f"场景 {task['code']} 的核对数据或岗位无效")
    return records


# 按同一任务的两组数值计算有符号的差额，无差异的条目不写入说明。
def difference(task):
    return "；".join(
        f"{name}差额 {b - a:+d} {task['计量']}"
        for name, a, b in task["items"]
        if a != b
    )


def guide(path, t):
    """指引提供输入、操作、判断口径与异常转交条件，便于直接在工作台预览。"""
    unit = t["计量"]
    body = [
        SCHOOL,
        t["主题"] + " / " + t["code"],
        "",
        t["场景"] + "操作指引",
        "",
        "使用场景",
        t["任务背景"],
        "",
        "开始前准备",
        t["交叉证据"] + "。",
        "",
        "办理顺序",
        *(f"{i}. {step}" for i, step in enumerate(t["steps"], start=1)),
        "",
        "核对口径",
        f"按{t['分组']}逐行核对，单位为{unit}。差额取“{t['核对']}”减“{t['基准']}”。",
        f"练习数据中的待查项目为{difference(t)}。先查这些项目，再核对分组合计。",
        "",
        "出现差异时",
        t["处理动作"],
        "",
        "交接前检查",
        t["结项标准"],
        "",
        DISCLAIMER,
    ]
    path.write_text("\n".join(body) + "\n", encoding="utf-8")


def case_pdf(path, t):
    """嵌入中文字体子集，服务端 PDFBox 渲染首版和搜索复制均不依赖读者安装字体。"""
    doc = SimpleDocTemplate(
        str(path),
        pagesize=A4,
        rightMargin=22 * mm,
        leftMargin=22 * mm,
        topMargin=22 * mm,
        bottomMargin=21 * mm,
        title=t["场景"] + "研判案例",
        author="校园协作课程",
    )
    ink = colors.HexColor("#213534")
    muted = colors.HexColor("#546a68")

    def para(text, size=10.8, leading=17, color=ink):
        return Paragraph(
            escape(text),
            ParagraphStyle(
                "正文",
                fontName="CampusText",
                fontSize=size,
                leading=leading,
                wordWrap="CJK",
                textColor=color,
            ),
        )

    story = [
        para(SCHOOL + "  /  " + t["code"], 9, 13, muted),
        Spacer(1, 10),
        para(t["场景"] + "研判案例", 20, 29),
        Spacer(1, 4),
        para(t["主题"] + "  ·  教学讨论", 10, 15, muted),
    ]

    def section(title, body):
        story.extend([Spacer(1, 11), para(title, 12.2, 19), para(body)])

    section("情境", t["任务背景"])
    section("观察记录", f"按{t['分组']}取三个练习样本，单位为{t['计量']}。")
    table = Table(
        [[t["分组"], t["基准"], t["核对"]]]
        + [[k, str(a), str(b)] for k, a, b in t["items"]],
        colWidths=[61 * mm, 51 * mm, 51 * mm],
        hAlign="LEFT",
        repeatRows=1,
    )
    table.setStyle(
        TableStyle(
            [
                ("FONTNAME", (0, 0), (-1, -1), "CampusText"),
                ("FONTSIZE", (0, 0), (-1, -1), 10),
                ("LEADING", (0, 0), (-1, -1), 15),
                ("TEXTCOLOR", (0, 0), (-1, -1), ink),
                ("BACKGROUND", (0, 0), (-1, 0), colors.HexColor("#e1eae6")),
                (
                    "ROWBACKGROUNDS",
                    (0, 1),
                    (-1, -1),
                    [colors.white, colors.HexColor("#f3f6f4")],
                ),
                ("ALIGN", (1, 1), (-1, -1), "RIGHT"),
                ("TOPPADDING", (0, 0), (-1, -1), 5),
                ("BOTTOMPADDING", (0, 0), (-1, -1), 5),
            ]
        )
    )
    story.extend([Spacer(1, 6), table])
    section(
        "先讨论",
        f"哪些{t['分组']}要优先复查？请计算每行差额，再从“{t['交叉证据']}”中选择可以解释差异的记录。",
    )
    section("核对线索", difference(t) + "。" + t["异常原因"])
    section("处理与复盘", t["处理动作"] + t["结项标准"])

    def footer(canvas, _doc):
        canvas.setStrokeColor(colors.HexColor("#d2dcda"))
        canvas.line(22 * mm, 18 * mm, A4[0] - 22 * mm, 18 * mm)
        canvas.setFillColor(muted)
        canvas.setFont("CampusText", 8.5)
        canvas.drawString(22 * mm, 12 * mm, DISCLAIMER)
        canvas.drawRightString(A4[0] - 22 * mm, 12 * mm, str(canvas.getPageNumber()))

    doc.build(story, onFirstPage=footer, onLaterPages=footer)


def handoff(path, t):
    """形成可编辑的单页交接底稿，区分已有证据、待办与接收意见。"""
    doc = Document()
    sect = doc.sections[0]
    sect.page_width, sect.page_height = Cm(21), Cm(29.7)
    sect.top_margin, sect.bottom_margin = Cm(2), Cm(1.9)
    sect.left_margin = sect.right_margin = Cm(2.3)
    for name, size, color in [
        ("Normal", 10.5, "263837"),
        ("Heading 1", 19, "203937"),
        ("Heading 2", 12, "305450"),
    ]:
        style = doc.styles[name]
        style.font.name = "Microsoft YaHei"
        style.element.get_or_add_rPr().rFonts.set(qn("w:eastAsia"), "Microsoft YaHei")
        style.font.size, style.font.color.rgb = Pt(size), RGBColor.from_string(color)
        style.paragraph_format.space_after = Pt(4)
        style.paragraph_format.space_before = Pt(0 if name == "Normal" else 8)
    doc.core_properties.title, doc.core_properties.author = (
        t["场景"] + "交接底稿",
        "校园协作课程",
    )
    doc.add_paragraph(SCHOOL + "  /  " + t["code"])
    doc.add_heading(t["场景"] + "交接底稿", 1)
    doc.add_paragraph(f"交出岗位：{PEOPLE[t['归属']]}　接收岗位：{PEOPLE[t['申请人']]}")
    doc.add_heading("本次交付", 2)
    doc.add_paragraph(t["任务背景"])
    table = doc.add_table(rows=1, cols=3)
    table.style = "Light Shading Accent 1"
    for cell, title in zip(
        table.rows[0].cells,
        [t["分组"], t["基准"] + f"（{t['计量']}）", t["核对"] + f"（{t['计量']}）"],
    ):
        cell.text = title
    for row in t["items"]:
        for cell, value in zip(table.add_row().cells, row):
            cell.text = str(value)
    doc.add_heading("一并移交的凭据", 2)
    doc.add_paragraph(t["交叉证据"] + "。接收组按编号逐项核对，并保存相应版本。")
    doc.add_heading("未结事项与下一步", 2)
    doc.add_paragraph(t["异常原因"] + t["处理动作"])
    doc.add_heading("接收意见（由练习组填写）", 2)
    doc.add_paragraph("复核条件　" + t["结项标准"])
    doc.add_paragraph("证据编号　________________　复核日期　________________")
    doc.add_paragraph("处理结果　□ 已核实　□ 待补件　　待补内容　________________")
    sect.footer.paragraphs[0].text = DISCLAIMER
    doc.save(path)


def ledger(path, t):
    """表格内嵌差额和合计公式及初值，可直接打开或继续改写数据。"""
    with xlsxwriter.Workbook(path) as book:
        book.set_properties(
            {
                "title": t["场景"] + "核对台账",
                "author": "校园协作课程",
                "comments": DISCLAIMER,
            }
        )
        sheet = book.add_worksheet("分组核对")
        base = {"font_name": "Microsoft YaHei", "font_size": 11, "valign": "vcenter"}

        def fmt(**options):
            return book.add_format({**base, **options})

        title = fmt(bold=True, font_size=17, font_color="#ffffff", bg_color="#304943")
        note = fmt(font_color="#455956", text_wrap=True)
        head = fmt(bold=True, bg_color="#dae7df", text_wrap=True)
        number = fmt(num_format="#,##0;[Red]-#,##0;0", bg_color="#f1f6f3")
        calculated = fmt(num_format="+#,##0;[Red]-#,##0;0", bold=True)
        total = fmt(bold=True, top=1, num_format="#,##0;[Red]-#,##0;0")
        sheet.hide_gridlines(2)
        for col, width in zip("ABCDEF", [20, 18, 18, 15, 15, 34]):
            sheet.set_column(col + ":" + col, width)
        sheet.set_row(0, 34)
        sheet.merge_range("A1:F1", t["场景"] + "核对台账", title)
        sheet.merge_range(
            "A2:F2", SCHOOL + "  /  " + t["code"] + "　　单位：" + t["计量"], note
        )
        sheet.merge_range(
            "A3:F3",
            f"浅色单元格可编辑。差额 = {t['核对']} − {t['基准']}。合计为零时仍需逐行复核。",
            note,
        )
        sheet.set_row(2, 26)
        sheet.write_row(
            4,
            0,
            [t["分组"], t["基准"], t["核对"], "差额", "核对状态", "复核备注（可填写）"],
            head,
        )
        sheet.set_row(4, 28)
        for i, (group, a, b) in enumerate(t["items"], 5):
            n = i + 1
            sheet.set_row(i, 25)
            sheet.write(i, 0, group)
            sheet.write_number(i, 1, a, number)
            sheet.write_number(i, 2, b, number)
            sheet.write_formula(i, 3, f"=C{n}-B{n}", calculated, b - a)
            sheet.write_formula(
                i,
                4,
                f'=IF(D{n}=0,"相符","待复核")',
                None,
                "相符" if a == b else "待复核",
            )
        sheet.write(8, 0, "合计", total)
        sums = [sum(row[1] for row in t["items"]), sum(row[2] for row in t["items"])]
        for col, value in zip("BCD", [*sums, sums[1] - sums[0]]):
            sheet.write_formula(col + "9", f"=SUM({col}6:{col}8)", total, value)
        sheet.freeze_panes(5, 1)
        sheet.autofilter("A5:F8")
        sheet.set_landscape()
        sheet.fit_to_pages(1, 1)
        sheet.print_area("A1:F9")
        notes = book.add_worksheet("复核说明")
        notes.set_column("A:A", 19)
        notes.set_column("B:B", 84)
        notes.hide_gridlines(2)
        notes.merge_range("A1:B1", "核对说明 · " + t["场景"], title)
        notes.set_row(0, 34)
        for i, (label, text) in enumerate(
            [
                ("使用场景", t["任务背景"]),
                ("核对凭据", t["交叉证据"]),
                ("练习异常", t["异常原因"]),
                ("处理建议", t["处理动作"]),
                ("完成条件", t["结项标准"]),
                ("资料说明", DISCLAIMER),
            ],
            2,
        ):
            notes.write(i, 0, label, head)
            notes.write(i, 1, text, note)
            notes.set_row(i, 36)


# 每个场景分别生成指引、案例、底稿和台账。按原始字节取摘要，供 Java 导入端再次核对。
def generate(output):
    material_types = [
        ("guide", "操作指引", "txt", guide),
        ("case", "研判案例", "pdf", case_pdf),
        ("handoff", "交接底稿", "docx", handoff),
        ("ledger", "核对台账", "xlsx", ledger),
    ]
    rows = []
    for index, t in enumerate(tasks()):
        for kind, suffix, ext, write in material_types:
            name = t["场景"] + " · " + suffix + "." + ext
            path = output / t["主题"] / name
            path.parent.mkdir(mode=0o700, exist_ok=True)
            write(path, t)
            digest = hashlib.sha256(path.read_bytes()).hexdigest()
            # 密级是合成练习的分类设定；每个主题都留有可用来申请和分享的普通样本。
            level = {
                "guide": "PUBLIC",
                "case": "INTERNAL",
                "handoff": "CONFIDENTIAL",
                "ledger": "RESTRICTED" if index % 4 == 0 else "INTERNAL",
            }[kind]
            rows.append(
                {
                    "name": name,
                    "path": str(path.relative_to(output)),
                    "level": level,
                    "owner": t["归属"],
                    "applicant": t["申请人"],
                    "category": t["主题"],
                    "scenario": t["场景"],
                    "kind": kind,
                    "size": path.stat().st_size,
                    "sha256": digest,
                }
            )
    (output / "manifest.json").write_text(
        json.dumps({"files": rows}, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    return len(rows), sum(row["size"] for row in rows)


# 校验输出目录和中文字体后再生成整批合成资料，避免覆盖已有材料。
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "directory", type=Path, help="用于存放清单和资料的新目录或空目录"
    )
    parser.add_argument(
        "--font",
        type=Path,
        default=Path("/System/Library/Fonts/STHeiti Light.ttc"),
        help="允许嵌入并含简体中文字形的 TrueType 字体或字体集",
    )
    parser.add_argument(
        "--font-index",
        type=int,
        default=1,
        help="字体集中的字型序号；独立 TTF 通常使用 0",
    )
    args = parser.parse_args()
    os.umask(0o077)
    destination = args.directory.expanduser().absolute()
    if destination.is_symlink() or (
        destination.exists()
        and (not destination.is_dir() or any(destination.iterdir()))
    ):
        parser.error("输出路径需是新目录或空目录，以免覆盖已有资料。")
    if not args.font.is_file():
        parser.error("未找到中文字体，请使用 --font 与 --font-index 指定。")
    pdfmetrics.registerFont(
        TTFont("CampusText", str(args.font), subfontIndex=args.font_index)
    )
    destination.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(
        tempfile.mkdtemp(prefix=".campus-materials-", dir=destination.parent)
    )
    try:
        count, size = generate(staging)
        staging.replace(destination)
    finally:
        if staging.exists():
            shutil.rmtree(staging)
    print(f"{count} 份资料，共 {size} 字节。清单位于 {destination / 'manifest.json'}")


if __name__ == "__main__":
    main()
