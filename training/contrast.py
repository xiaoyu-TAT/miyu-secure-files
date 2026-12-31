"""在工程试跑之外的公告上检查适配器前后输出方向。没有人工真值，不能用于判断精度或发布。
只接受 pilot 适配器。核对原样本、两个试跑分组、提示模板与权重，不允许模型见到 ID 或来源。
"""
import argparse
import gc
import json
import os
from pathlib import Path

from dataset import adapter_digest, digest, lines, model_digest, pilot_split_digest, private_root
from evaluate import OUTPUTS, REVIEW, measure, summary
from model import Predictor
from prompt import messages, supported


def remaining(pool, train, valid):
    """按完整家族排除参与训练或选模的资料。每份试跑文件必须来自本次候选清单。"""
    records = {row["id"]: row for row in pool}
    if len(records) != len(pool) or len(train) != 10 or len(valid) != 2:
        raise ValueError("样本批次不符")
    seen = set()
    for row in train + valid:
        doc = records[row["id"]]
        if (row["group"] in seen or row["group"] != doc["group"]
                or row["messages"] != messages(doc["text"], "PUBLIC_NOTICE")):
            raise ValueError("分组冲突或正文和模板不一致")
        seen.add(row["group"])
    texts = [d["text"] for d in pool if d["group"] not in seen]
    if not texts or not all(map(supported, texts)):
        raise ValueError("没有可复核的剩余样本")
    return texts


def contrast(root, model):
    pilot = root / "adapters/pilot"
    pool = root / "data/cleaned/pilot.jsonl"
    mark = json.loads((pilot / "experiment.json").read_text())
    if (mark["mode"] != "pilot" or not mark["reload"] or mark["data"] != digest(pool)
            or mark.get("split") != pilot_split_digest(root)
            or mark["model"] != model_digest(model) or mark["adapter"] != adapter_digest(pilot)):
        raise ValueError("版本不一致")
    texts = remaining(list(lines(pool)), *(list(lines(root / f"data/pilot/{p}.jsonl"))
                                           for p in ("train", "valid")))
    result = {"documents": len(texts), "pilot": True, "labels": OUTPUTS,
              "data": mark["data"], "split": mark["split"], "model": mark["model"], "adapter": mark["adapter"],
              "note": "不含试跑组。只观察输出变化，无人工真值，不计算正确率。"}
    changed = [[0] * len(OUTPUTS) for _ in OUTPUTS]
    for name, adapter in (("before", None), ("after", pilot)):
        predictor = Predictor(model, adapter)

        def classify(text):
            reply = predictor.predict(text)
            return reply["level"] if reply else REVIEW

        answers, cost = measure(texts, classify)
        result[name] = dict(summary(answers), timing=cost)
        if not adapter:
            before = answers
        else:
            for a, b in zip(before, answers, strict=True):
                changed[OUTPUTS.index(a)][OUTPUTS.index(b)] += 1
        del predictor
        gc.collect()
    result["beforeToAfter"] = changed
    return result


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=private_root, required=True)
    parser.add_argument("--model", type=Path, required=True)
    args = parser.parse_args()
    data = contrast(args.root, args.model)
    with (args.root / "reports/pilot-contrast.json").open("x", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    print(data["before"]["counts"], data["after"]["counts"])
