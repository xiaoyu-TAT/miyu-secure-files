#!/usr/bin/env python3
"""只读复算本机正文分级。用与线上入口相同的 Java 源码和合成 TSV，在空白副本离线运行。

python3 -IB backend/local/classification/evaluate.py 输出脱敏 JSON
python3 -IB backend/local/classification/evaluate.py --check 核对本次验收记录
"""
import argparse
from collections import Counter
import hashlib
from itertools import combinations
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unicodedata
import xml.etree.ElementTree as ET

BACKEND = Path(__file__).resolve().parents[2]
EVIDENCE = BACKEND.parent / "docs/security-evidence/classification-2026-12-31.json"
LEVELS = ("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED")
OUTPUTS = (*LEVELS, "NONE")
DATA = {
    "train": "src/main/resources/classification/content-v1.tsv",
    "validation": "src/test/resources/classification/content-v1-validation.tsv",
    "holdout": "src/test/resources/classification/content-v1-holdout.tsv",
}
TRAIN_LABELS = {"PUBLIC_NOTICE": "PUBLIC", "INTERNAL_GUIDE": "INTERNAL", "BUSINESS_RECORD": "CONFIDENTIAL",
                "PAYROLL_DETAIL": "RESTRICTED", "BID_FLOOR": "RESTRICTED", "SECRET_CUSTODY": "RESTRICTED"}
PACKAGE = "java/com/miyu/backend/ai/classification"
TEST_NAME = "com.miyu.backend.ai.classification.ContentClassifierTests"
# 只复制本次评测必要的公开资源与依赖声明，不接触用户资料、私有模型、数据库或历史测试报告。
INPUTS = ["pom.xml", *DATA.values(), f"src/test/{PACKAGE}/ContentClassifierTests.java",
          *(f"src/main/{PACKAGE}/{name}.java" for name in ("ContentClassifier", "TextLevelModel", "LocalTextClassification")),
          *(f"src/main/resources/classification/{name}.txt" for name in
            ("public-notice", "internal-guide", "confidential-record", "restricted-policy"))]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def inspect_data(build):
    """固定场景和模板边界。忽略具体数值与标点，以汉字及数值占位符二元组的 Jaccard 检查近重复。"""
    groups, templates, features, labels, sizes = {}, set(), [], {}, {}
    for split, path in DATA.items():
        labels[split] = []
        scenarios = set()
        for line in (build / path).read_text(encoding="utf-8").splitlines():
            parts = line.split("\t")
            require(len(parts) == 4 and all(p.strip() for p in parts), "语料列不完整")
            scenario, template, label, sentence = parts
            require(groups.setdefault(scenario, split) == split, "场景跨越数据集")
            require(template not in templates, "模板重复")
            templates.add(template)
            scenarios.add(scenario)
            label = TRAIN_LABELS.get(label) if split == "train" else label
            require(label in LEVELS, "语料标签无效")
            labels[split].append(label)
            text = re.sub("[0-9][0-9,.]*", "#", unicodedata.normalize("NFKC", sentence))
            text = re.sub("[^\u3400-\u9fff#]", "", text)
            require(len(text) >= 2, "合成语料没有足够的对比特征")
            features.append({text[i:i + 2] for i in range(len(text) - 1)})
        counts = Counter(labels[split])
        require(set(counts) == set(LEVELS), "缺少应评估的密级")
        sizes[split] = {"rows": len(labels[split]), "scenarios": len(scenarios),
                        "supports": [counts[k] for k in LEVELS]}
    maximum = max(len(a & b) / len(a | b) for a, b in combinations(features, 2))
    require(maximum < 0.45, "存在近重复合成样本，须先重新划分、冻结和评测")
    return labels, {"splits": sizes, "templates": len(templates), "maxBigramJaccard": round(maximum, 6),
                    "excludeAtOrAbove": 0.45}


def evaluate(build, labels):
    """核对新建副本的 Surefire 结果和每条合成标签。任何一组缺样都不能发布完整报告。"""
    env = {key: os.environ[key] for key in ("HOME", "JAVA_HOME", "PATH", "LANG", "TMPDIR") if key in os.environ}
    if sys.platform == "darwin":
        env["JAVA_HOME"] = subprocess.check_output(["/usr/libexec/java_home", "-v", "21"],
                                                  env=env, text=True, stderr=subprocess.DEVNULL).strip()
    run = subprocess.run(["mvn", "-o", "-B", "-ntp", "-DargLine=-Djava.awt.headless=true",
                          "-Dtest=ContentClassifierTests", "test"], cwd=build, env=env,
                         stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=180)
    require(run.returncode == 0, "离线 Maven 测试未通过，请核对 JDK 21、依赖缓存和 ContentClassifierTests")
    suite = ET.parse(build / "target/surefire-reports" / f"TEST-{TEST_NAME}.xml").getroot()
    cases = suite.findall("testcase")
    require(suite.get("name") == TEST_NAME and suite.get("tests") == str(len(cases))
            and all(suite.get(k) == "0" for k in ("errors", "failures", "skipped"))
            and any(case.get("name") == "measuresRulesModelAndCombinationOnDisjointSyntheticGroups"
                    for case in cases), "分级测试记录缺失或不完整")
    outputs = {"validation": {}, "holdout": {}}
    for raw in run.stdout.splitlines():
        if not raw.startswith(b"MIYU_CONTENT_EVAL"):
            continue
        row = raw.decode("ascii").split()
        require(len(row) == 7 and row[0] == "MIYU_CONTENT_EVAL" and row[1] in outputs
                and row[2].isdigit() and all(p in OUTPUTS for p in row[4:]), "评测行格式有误")
        split, index = row[1], int(row[2])
        require(1 <= index <= len(labels[split]) and index not in outputs[split]
                and labels[split][index - 1] == row[3], "样本编号或预期标签不一致")
        # 较严档位优先。规则从不推断公开或内部，缺乏证据时为 NONE。
        order = ("NONE", *LEVELS)
        require(row[4] in ("NONE", "CONFIDENTIAL") and max(row[4:6], key=order.index) == row[6],
                "组合建议与两个独立构件不一致")
        outputs[split][index] = row[3:]
    result = {}
    for split, rows in outputs.items():
        require(len(rows) == len(labels[split]), "本轮评测样本数不完整")
        result[split] = {name: metrics(rows, i) for i, name in enumerate(("rules", "model", "combined"), 1)}
    return result


def metrics(rows, method):
    """矩阵行是真实密级，列是建议或未判。NONE 保留在召回率分母，低判和未判分别统计。"""
    matrix = [[0] * len(OUTPUTS) for _ in LEVELS]
    misses = {"lower": [], "higher": [], "unavailable": []}
    for index, row in sorted(rows.items()):
        expected, actual = LEVELS.index(row[0]), OUTPUTS.index(row[method])
        matrix[expected][actual] += 1
        if actual != expected:
            reason = "unavailable" if actual == len(LEVELS) else "lower" if actual < expected else "higher"
            misses[reason].append(index)
    precision, recall, f1 = [], [], []
    for i, row in enumerate(matrix):
        true, proposed, support = row[i], sum(r[i] for r in matrix), sum(row)
        precision.append(round(true / proposed, 6) if proposed else None)
        recall.append(round(true / support, 6))
        f1.append(2 * true / (support + proposed))
    return {"confusion": matrix, "precision": precision, "recall": recall, "macroF1": round(sum(f1) / len(f1), 6),
            "correct": sum(row[i] for i, row in enumerate(matrix)),
            "lower": len(misses["lower"]), "higher": len(misses["higher"]),
            "unavailable": len(misses["unavailable"]),
            "sensitiveLower": sum(sum(matrix[i][:i]) for i in (2, 3)),
            "sensitiveUnavailable": sum(matrix[i][-1] for i in (2, 3)),
            "lowerRowIds": misses["lower"], "higherRowIds": misses["higher"],
            "unavailableRowIds": misses["unavailable"] if method == 3 else None}


def report():
    with tempfile.TemporaryDirectory(prefix="miyu-content-eval-") as temp:
        build = Path(temp)
        for name in INPUTS:
            path = build / name
            path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(BACKEND / name, path)
        labels, data = inspect_data(build)
        results = evaluate(build, labels)
        digest = {name: hashlib.sha256((build / name).read_bytes()).hexdigest() for name in INPUTS}
        digest["local/classification/evaluate.py"] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
        return {"modelVersion": "content-v1",
                "protocol": {"learner": "binary TF-IDF nearest neighbor", "characterNgrams": [2, 3],
                             "minSimilarity": 0.20, "minLeadAcrossLevels": 0.035, "window": 72, "stride": 36},
                "scope": "自编合成中文 TXT。开发集用于调参，留出集单独计量。"
                "分数为最近邻相似度，实际企业文档表现未知。", "rows": LEVELS, "columns": OUTPUTS,
                "meaning": "按行、列给出计数。未给建议计入召回率分母。无预测的档位精确率为空、F1 为零。"
                "敏感档为机密及以上，低于真实档位的建议和未给建议分别计数。样本编号从 1 起。",
                "data": data, "results": results, "inputSha256": digest}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="离线复算合成正文分级三组结果")
    parser.add_argument("--check", action="store_true", help="同时校对固定验收批次输入摘要和明细")
    args = parser.parse_args()
    try:
        payload = json.dumps(report(), ensure_ascii=False, indent=2)
        if args.check:
            require(json.loads(payload) == json.loads(EVIDENCE.read_text(encoding="utf-8")), "评测结果或输入摘要与存档不一致")
        print(payload)
    except (ValueError, OSError, subprocess.SubprocessError, ET.ParseError) as error:
        print(str(error) if type(error) is ValueError else "本机复验环境或评测文件不可用", file=sys.stderr)
        raise SystemExit(1)
