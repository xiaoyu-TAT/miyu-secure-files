"""人工复核表、按文档家族划分与实验版本校验。任何文件都只写仓库外。
先用 review 生成待核表，人工核实来源、接收范围、脱敏、用途和依据后再执行 split。
程序只能检查声明完整性，不能替代授权，也不会将公开候选或模型预测自动转成真值。
"""
import argparse
from collections import Counter, defaultdict
import csv
import hashlib
import json
import os
from pathlib import Path
import random
import re
import unicodedata

from prompt import LEVELS, TOPICS, messages, supported, unique

PARTS = ("train", "valid", "test")
FIELDS = ("id", "group", "source", "original", "permitted", "deidentified", "review",
          "level", "reason", "text")
IDENT = re.compile(r"[A-Za-z0-9_.-]{1,80}")


def private_root(value):
    root = Path(value).expanduser().resolve()
    repo = Path(__file__).resolve().parents[1]
    if root.is_relative_to(repo) or repo.is_relative_to(root):
        raise ValueError("只使用独立的仓库外工作目录")
    for directory in ("data", "data/cleaned", "data/processed", "data/labeled", "data/pilot",
                      "models", "adapters", "reports"):
        if (root / directory).resolve() != root / directory:
            raise ValueError("请勿使用链接目录")
    return root


def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def fingerprint(folder, files):
    parts = {name: digest(Path(folder) / name) for name in files}
    return hashlib.sha256(json.dumps(parts, sort_keys=True).encode()).hexdigest()


def model_digest(model):
    return fingerprint(model, ("config.json", "tokenizer.json", "tokenizer_config.json",
                               "chat_template.jinja", "model.safetensors"))


def adapter_digest(adapter):
    return fingerprint(adapter, ("adapter_config.json", "adapters.safetensors"))


def lines(path):
    with path.open(encoding="utf-8") as f:
        for line in f:
            yield json.loads(line, object_pairs_hook=unique)


def review(root):
    """TSV 便于本地核标。首字符可能触发表格公式时直接拒绝导出。"""
    folder = root / "data/labeled"
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    items = list(lines(root / "data/cleaned/pilot.jsonl"))
    if any(any(str(val).lstrip().startswith(("=", "+", "-", "@")) for val in row.values()) for row in items):
        raise ValueError("候选中含不适合表格的字段")
    with (folder / "review.tsv").open("x", encoding="utf-8-sig", newline="") as f:
        writer = csv.DictWriter(f, FIELDS, delimiter="\t")
        writer.writeheader()
        for row in items:
            writer.writerow({key: row[key] for key in ("id", "group", "source", "text")})
    print(f"待核 {len(items)} 份，尚未赋予密级")


def read_review(root):
    with (root / "data/labeled/review.tsv").open(encoding="utf-8-sig", newline="") as f:
        reader = csv.DictReader(f, delimiter="\t")
        if tuple(reader.fieldnames or []) != FIELDS:
            raise ValueError("核标表字段不符")
        groups = defaultdict(list)
        seen = set()
        previous = []
        for i, row in enumerate(reader, 2):
            if row["review"] == "EXCLUDE":
                continue
            if (None in row or None in row.values() or row["review"] not in ("SELF", "INDEPENDENT")
                    or any(row[k] != "YES" for k in ("original", "permitted", "deidentified"))
                    or any(not IDENT.fullmatch(row[k]) for k in ("id", "group", "source"))
                    or row["id"] in seen or not supported(row["text"])
                    or TOPICS.get(row["reason"]) != row["level"]):
                raise ValueError(f"第 {i} 行未完成人工核标或授权、内容、标识或标签无效")
            # 同一事件、主体、版本链必须先人工编成同组。对跨组高度重叠再做兜底检查。
            normalized = re.sub(r"[\W\d_]+", "", unicodedata.normalize("NFKC", row["text"]).lower())
            grams = {normalized[j:j+3] for j in range(len(normalized)-2)}
            if not grams:
                raise ValueError(f"第 {i} 行有效文字过短")
            for other, group, features in previous:
                if normalized == other or (row["group"] != group and
                        len(grams & features) >= .8 * min(len(grams), len(features))):
                    raise ValueError(f"第 {i} 行重复或与其他家族过于相似，请先去重、合组")
            previous.append((normalized, row["group"], grams))
            seen.add(row["id"])
            groups[row["group"]].append(row)
    return groups


def allocate(groups):
    """同一家族作为整体。优先满足每档覆盖，随后最小化与 70/15/15 目标的偏差。"""
    totals = Counter(row["level"] for rows in groups.values() for row in rows)
    if any(sum(any(r["level"] == level for r in rows) for rows in groups.values()) < 3 for level in LEVELS):
        raise ValueError("每一档至少需要三个独立家族以隔离训练、验证和测试")
    splits = {part: [] for part in PARTS}
    counts = {part: Counter() for part in PARTS}
    order = sorted(groups)
    random.Random(42).shuffle(order)
    for name in sorted(order, key=lambda g: -len(groups[g])):
        batch = Counter(r["level"] for r in groups[name])

        def priority(part):
            target = .70 if part == "train" else .15
            return (sum(counts[part][k] == 0 for k in batch),
                    sum((target * totals[k] - counts[part][k]) * n / totals[k] for k, n in batch.items()))

        part = max(PARTS, key=priority)
        counts[part].update(batch)
        splits[part].extend(groups[name])
    if any(set(counts[p]) != set(LEVELS) for p in PARTS):
        raise ValueError("无法同时保持家族隔离与四档覆盖，请补充独立资料")
    return splits


def serialize(rows):
    for row in rows:
        yield json.dumps({"id": row["id"], "group": row["group"],
                          "messages": messages(row["text"], row["reason"])}, ensure_ascii=False) + "\n"


def pilot_split_digest(root):
    """将适配器绑定到确实用于更新和验证的两份清单，防止同批换组。"""
    return fingerprint(root / "data/pilot", ("train.jsonl", "valid.jsonl"))


def formal_digest(root):
    return fingerprint(root / "data", ("labeled/review.tsv", *(f"processed/{p}.jsonl" for p in PARTS)))


def split(root):
    inputs = allocate(read_review(root))
    target = root / "data/processed"
    target.mkdir(mode=0o700, parents=True, exist_ok=True)
    if any(target.iterdir()):
        raise ValueError("已有数据版本，请新建工作目录，不能改写原测试组")
    for part, rows in inputs.items():
        with (target / f"{part}.jsonl").open("x", encoding="utf-8") as f:
            f.writelines(serialize(rows))
    summary = {p: dict(Counter(x["level"] for x in rows)) for p, rows in inputs.items()}
    (target / "manifest.json").write_text(json.dumps({"counts": summary, "digest": formal_digest(root)}))
    return summary


def verify_formal(root):
    """重算来源、模板、分组与每一条目标，拒绝拼入试跑文件、人工标签改动或跨组泄漏。"""
    root = private_root(root)
    folder = root / "data/processed"
    digest_value = formal_digest(root)
    if json.loads((folder / "manifest.json").read_text())["digest"] != digest_value:
        raise ValueError("数据版本不符")
    for part, rows in allocate(read_review(root)).items():
        if (folder / f"{part}.jsonl").read_text(encoding="utf-8") != "".join(serialize(rows)):
            raise ValueError("划分或训练模板已变更")
    return digest_value


def verify_adapter(root, model_path, adapter_path):
    """试跑与正式实验不共享适配器。检查迁移权重时同时核对基座、模板和数据版本。"""
    meta = json.loads((Path(adapter_path) / "experiment.json").read_text(), object_pairs_hook=unique)
    if (meta.get("mode") != "formal" or meta.get("reload") is not True or meta.get("data") != verify_formal(root)
            or meta.get("model") != model_digest(model_path)
            or meta.get("adapter") != adapter_digest(adapter_path)):
        raise ValueError("试跑或不匹配的适配器不可用于正式评测和服务")
    return meta


def verify_serving_adapter(root, model_path, adapter_path):
    """仅服务端要求已生成同版留出评测。评测入口只验权重，防止循环依赖。
    检查结果完整性不代表效果获准，是否启用仍由负责人结合低判和转人工成本决定。
    """
    meta = verify_adapter(root, model_path, adapter_path)
    report = json.loads((root / "reports/evaluation.json").read_text(), object_pairs_hook=unique)
    total = sum(1 for _ in lines(root / "data/processed/test.jsonl"))
    if (report.get("pilot") is not False or report.get("documents") != total
            or any(report.get(k) != meta[k] for k in ("model", "adapter", "data"))
            or any(report.get("methods", {}).get(key, {}).get("n") != total
                   for key in ("A", "B", "AB", "C", "D", "E", "AB+D", "AB+E"))):
        raise ValueError("服务需要同一模型版本的完整正式评测")


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("review", "split", "verify"))
    parser.add_argument("--root", type=private_root, required=True)
    args = parser.parse_args()
    if args.action == "review":
        review(args.root)
    elif args.action == "split":
        print(split(args.root))
    else:
        verify_formal(args.root)
        print("版本一致")
