#!/usr/bin/env python3
"""从人工编写的企业协作清单生成 UTF-8 原件和索引清单。

每个可检索答案均逐字写入原件，用于导入时核对摘要和回答时引用文件版本。
脚本只生成本地文件。账号映射描述演练中的所有者和指定申请人，实际授权由工作台处理。
"""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import tempfile

SOURCE = Path(__file__).resolve().parents[3] / "src/main/resources/knowledge/enterprise-playbooks.tsv"
ACCOUNTS = {"jw", "js", "sp", "gl"}
LEVELS = {"PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED"}
QA_COLUMNS = [
    ("问题一", "答案一"), ("问题二", "答案二"),
    ("问题三", "答案三"), ("案例问题", "案例答案"),
]
REQUIRED = {
    "主题", "场景", "所有者", "指定申请人", "密级", "经办岗位", "复核岗位", "启用条件", "表单字段",
    *(name for pair in QA_COLUMNS for name in pair),
}


def load_playbooks():
    """在写出任何文件前检查责任关系、问题唯一性和文件名，便于准确回溯。"""
    with SOURCE.open(encoding="utf-8", newline="") as stream:
        reader = csv.DictReader(stream, delimiter="\t")
        if set(reader.fieldnames or ()) != REQUIRED:
            raise ValueError("资料源列名与导入结构不一致")
        rows = list(reader)
    if not rows:
        raise ValueError("企业协作资料源为空")
    names = set()
    questions = set()
    for line, row in enumerate(rows, 2):
        if None in row or any(not value or value.strip() != value for value in row.values()):
            raise ValueError(f"第 {line} 行存在缺项、多余字段或首尾空白")
        if (row["所有者"] not in ACCOUNTS or row["指定申请人"] not in ACCOUNTS
                or row["所有者"] == row["指定申请人"] or row["密级"] not in LEVELS):
            raise ValueError(f"第 {line} 行的资料分配或密级无效")
        for name in (row["主题"], row["场景"]):
            if "/" in name or "\\" in name or name.startswith("."):
                raise ValueError(f"第 {line} 行含无效文件名")
        identity = (row["主题"], row["场景"])
        if identity in names:
            raise ValueError(f"资料标题重复：{identity}")
        names.add(identity)
        for q, _ in QA_COLUMNS:
            question = row[q]
            if question in questions:
                raise ValueError(f"检索问题重复：{question}")
            questions.add(question)
    return rows


def render(row):
    """办事依据、复核岗位、表单字段和问答保存在同一原件内。"""
    title = row["主题"] + " · " + row["场景"]
    qa = [{"question": row[q], "answer": row[a]} for q, a in QA_COLUMNS]
    lines = [
        "# " + title,
        "",
        "中小企业协作演练资料",
        "本文采用虚构企业的流程与算例，实际办理以所在组织批准的流程及适用要求为准。",
        "",
        "使用场景",
        row["启用条件"],
        "",
        "岗位与记录",
        "经办岗位：" + row["经办岗位"],
        "复核岗位：" + row["复核岗位"],
        "办理记录字段：" + row["表单字段"],
        "",
        "办理步骤与复核问题",
    ]
    for item in qa:
        lines.extend(["", "问：" + item["question"], "答：" + item["answer"]])
    return title + ".txt", ("\n".join(lines) + "\n").encode("utf-8"), qa


# 逐条生成原件和清单，文件摘要用于后端导入时确认内容一致。
def generate(destination):
    """先在同卷临时目录生成全套原件与摘要，再一次性发布至新目录或空目录。"""
    records = load_playbooks()
    destination = destination.expanduser().absolute()
    if destination.is_symlink() or (destination.exists() and (
            not destination.is_dir() or any(destination.iterdir()))):
        raise ValueError("请选择新目录或空目录，以免覆盖现有原件")
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".enterprise-build-", dir=destination.parent) as temp:
        build = Path(temp) / "corpus"
        build.mkdir()
        files = []
        for row in records:
            name, body, questions = render(row)
            relative = Path(row["主题"]) / name
            output = build / relative
            output.parent.mkdir(exist_ok=True)
            output.write_bytes(body)
            files.append({
                "name": name, "path": relative.as_posix(), "level": row["密级"],
                "owner": row["所有者"], "applicant": row["指定申请人"],
                "category": row["主题"], "scenario": row["场景"], "kind": "guide",
                "sha256": hashlib.sha256(body).hexdigest(), "size": len(body),
                "questions": questions,
            })
        (build / "manifest.json").write_text(
            json.dumps({"files": files}, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        build.replace(destination)
    return len(files), sum(len(item["questions"]) for item in files)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="输出原件及 manifest.json 的新目录或空目录")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        count, questions = generate(args.directory)
    except ValueError as error:
        parser.error(str(error))
    print(f"已生成 {count} 份企业协作资料，覆盖 {questions} 个有原文依据的问题。")
