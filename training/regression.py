"""用项目已有、相互独立的合成留出样例检查单档过拟合。只做推理，禁止将它用于训练或选模。
结果与真实公告观察、正式留出评测分开。本实验不启动业务系统，不对外发送任何文件。
"""
import argparse
import gc
import json
import os
from pathlib import Path

from dataset import adapter_digest, digest, model_digest, private_root
from evaluate import LEVELS, OUTPUTS, java_groups, measure, merge, summary
from model import Predictor


def regression(root, model):
    adapter = root / "adapters/pilot"
    meta = json.loads((adapter / "experiment.json").read_text())
    if (meta["mode"] != "pilot" or not meta["reload"] or meta["adapter"] != adapter_digest(adapter)
            or meta["model"] != model_digest(model)):
        raise ValueError("试跑权重与记录不一致")
    holdout = Path(__file__).resolve().parents[1] / "backend/src/test/resources/classification/content-v1-holdout.tsv"
    rows = [row.split("\t") for row in holdout.read_text(encoding="utf-8").splitlines()]
    if len(rows) != 80 or not all(len(row) == 4 and row[2] in LEVELS for row in rows):
        raise ValueError("项目合成留出集不符")
    texts, actual = [r[3] for r in rows], [r[2] for r in rows]
    java = java_groups(texts)
    scores = {name: summary(ans, actual) for name, (ans, _) in java.items()}
    for name, weights in (("base", None), ("pilot", adapter)):
        predictor = Predictor(model, weights)

        def classify(text):
            reply = predictor.predict(text)
            return reply["level"] if reply else None

        answers, _ = measure(texts, classify)
        scores[name] = summary(answers, actual)
        scores["AB+" + name] = summary(merge(java["AB"][0], answers), actual)
        del predictor
        gc.collect()
    return {"syntheticOnly": True, "holdout": digest(holdout), "documents": len(rows),
            "rows": LEVELS, "columns": OUTPUTS, "methods": scores,
            "model": meta["model"], "adapter": meta["adapter"]}


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=private_root, required=True)
    parser.add_argument("--model", type=Path, required=True)
    args = parser.parse_args()
    result = regression(args.root, args.model)
    with (args.root / "reports/synthetic-regression.json").open("x") as f:
        json.dump(result, f, indent=2)
    for key, s in result["methods"].items():
        print(key, "合成正确数", s["correct"], "敏感低判", s["sensitiveLower"], "/", s["sensitive"])
