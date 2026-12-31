"""机器标注语料的离线研究评测。不得将结果解释为人工核标的正式评测。

先校验研究适配器和分区，再用完全相同的测试文档比较各方法。报告仅保留
计数、耗时和版本信息。分区读取也供 research_train 使用，不加载推理框架。
"""
import argparse
from datetime import datetime, timezone
import gc
from importlib.metadata import version
import json
import os
from pathlib import Path
from time import perf_counter
import unicodedata

from dataset import IDENT, PARTS, adapter_digest, fingerprint, lines, model_digest, private_root
from evaluate import OUTPUTS, fit_logistic, java_groups, measure, merge, observed_metrics, ratio
from prompt import LEVELS, TOPICS, decode, messages, supported, unique

FILES = tuple(part + ".jsonl" for part in PARTS)


def research_root(value):
    """先检查调用者提供的目录，再让项目共用校验检查仓库边界和子目录。"""
    root = Path(value).expanduser()
    if root.is_symlink():
        raise ValueError("研究根目录不能是链接")
    return private_root(root)


def check_files(folder, names):
    """读数据与计算指纹前均检查路径，避免链接指向另一场实验或链接到特殊文件。"""
    if folder.parent.is_symlink() or folder.is_symlink() or not folder.is_dir():
        raise ValueError("实验目录无效或为链接")
    for name in names:
        path = folder / name
        if path.is_symlink() or not path.is_file() or not path.stat().st_size:
            raise ValueError("实验输入必须是非空普通文件")


def sample(row):
    """目标必须能按当前提示协议原样重建，防止角色、理由和密级不匹配。"""
    if not isinstance(row, dict) or any(
            not isinstance(row.get(k), str) or not IDENT.fullmatch(row[k]) for k in ("id", "group", "source")):
        raise ValueError("文件、家族或来源标识缺失或无效")
    chat = row.get("messages")
    if not isinstance(chat, list) or len(chat) != 3 or not all(isinstance(x, dict) for x in chat):
        raise ValueError("消息结构不完整")
    text = chat[1].get("content")
    target = decode(chat[2].get("content"))
    if not target or not supported(text) or chat != messages(text, target["reason"]):
        raise ValueError("模板、正文或标签不符合协议")
    return text, target["level"]


def partitions(folder):
    """家族仅可在同一分区内复用。重复文件或规范化后相同的正文在任何位置都拒绝。"""
    folder = Path(folder)
    check_files(folder, FILES)
    owners, identifiers, documents = {}, set(), set()
    data, stats = {}, {}
    for part in PARTS:
        texts, labels, groups = [], [], set()
        for row in lines(folder / (part + ".jsonl")):
            text, label = sample(row)
            group = row["group"]
            if owners.setdefault(group, part) != part:
                raise ValueError("同一家族不得跨分区")
            normalized = "".join(unicodedata.normalize("NFKC", text).split()).casefold()
            if not normalized or row["id"] in identifiers or normalized in documents:
                raise ValueError("文件标识或正文重复，或正文为空")
            identifiers.add(row["id"])
            documents.add(normalized)
            groups.add(group)
            texts.append(text)
            labels.append(label)
        if not texts:
            raise ValueError("研究分区不得为空")
        data[part] = (texts, labels)
        stats[part] = dict(n=len(texts), groups=len(groups), counts={k: labels.count(k) for k in LEVELS},
                           missingLevels=[k for k in LEVELS if k not in labels])
    return data, stats


def validate(root, model, adapter):
    """仅接受指定实验已重载的研究权重。训练、验证、测试三个文件共同绑定到适配器。"""
    root = research_root(root)
    model, adapter = Path(model).expanduser(), Path(adapter).expanduser()
    if adapter.is_symlink() or adapter.resolve() != root / "adapters/research":
        raise ValueError("只允许使用当前目录的研究适配器")
    folder = root / "data/processed"
    check_files(folder, FILES)
    check_files(adapter, ("experiment.json", "adapter_config.json", "adapters.safetensors"))
    check_files(model, ("config.json", "tokenizer.json", "tokenizer_config.json",
                        "chat_template.jinja", "model.safetensors"))
    meta = json.loads((adapter / "experiment.json").read_text(encoding="utf-8"), object_pairs_hook=unique)
    if (not isinstance(meta, dict) or meta.get("mode") != "research"
            or meta.get("reload") is not True or meta.get("humanReviewed") is not False):
        raise ValueError("需要已重载且明确声明未人工核标的研究适配器")
    versions = dict(data=fingerprint(folder, FILES), model=model_digest(model), adapter=adapter_digest(adapter))
    if any(meta.get(k) != v for k, v in versions.items()):
        raise ValueError("数据、基座或适配器与训练记录不一致")
    return versions


def score(predicted, actual):
    """缺档时四档宏 F1 留空，另报有参考标签的各档平均值。低判与转人工分开统计。"""
    if not actual:
        raise ValueError("研究评测需要非空参考标签")
    result = observed_metrics(predicted, actual)
    levels = result["perLevel"]
    available = [row["f1"] for row in levels.values() if row["n"]]
    result.update(presentMacroF1=sum(available) / len(available),
                  sensitiveReviewRate=ratio(result["sensitiveReview"], result["sensitive"]),
                  restrictedToConfidentialRate=ratio(result["restrictedToConfidential"], levels["RESTRICTED"]["n"]))
    return result


def linear(train_text, labels, tests, actual):
    """只拟合训练分区，显式列出不能由逻辑回归输出的档位。训练只有一档时不伪造结果。"""
    levels = dict(trainedLevels=[k for k in LEVELS if k in labels],
                  missingTrainLevels=[k for k in LEVELS if k not in labels])
    if len(set(labels)) == 1 and levels["trainedLevels"]:
        return dict(unavailable=True, reason="训练只有一类，逻辑回归不可拟合", **levels)
    start = perf_counter()
    predict = fit_logistic(train_text, labels)
    elapsed = 1000 * (perf_counter() - start)
    guesses, timing = measure(tests, predict)
    return dict(score(guesses, actual), timing=timing, fitMs=elapsed,
                sklearnVersion=version("scikit-learn"), **levels)


def qwen(model, weights, texts):
    """分别加载基座和研究适配器，清理上一组缓存。未判断或理由不匹配均按转人工计。"""
    import mlx.core as mx
    from model import Predictor

    gc.collect()
    mx.clear_cache()
    mx.reset_peak_memory()
    start = perf_counter()
    predictor = Predictor(model, adapter_path=weights)
    mx.synchronize()
    load_ms = (perf_counter() - start) * 1000

    def classify(text):
        answer = predictor.predict(text)
        if answer and answer.get("level") in LEVELS and TOPICS.get(answer.get("reason")) == answer["level"]:
            return answer["level"]
        return None

    answers, cost = measure(texts, classify)
    mx.synchronize()
    return answers, dict(cost, loadMs=load_ms), mx.get_peak_memory() / 1024**2


def run(root, model, adapter):
    """按固定顺序执行八种方法。整批结束再次核对指纹，任一版本漂移均不出报告。"""
    root = research_root(root)
    model, adapter = Path(model).expanduser(), Path(adapter).expanduser()
    output = root / "reports/evaluation.json"
    if output.exists() or output.is_symlink():
        raise FileExistsError("已有报告，拒绝重复评测及覆盖")
    versions = validate(root, model, adapter)
    data, stats = partitions(root / "data/processed")
    texts, actual = data["test"]
    methods = {}
    results = dict(
        mode="research", humanReviewed=False, annotation="受托 AI 标注及来源推定，无人工企业密级真值",
        caveat="缺档时四档宏 F1 留空。presentMacroF1 仅平均有样本的档位。组合按较严档离线模拟，不估算组合耗时。",
        startedUtc=datetime.now(timezone.utc).isoformat(), splits=stats, rows=LEVELS, columns=OUTPUTS,
        documents=len(texts), groups=stats["test"]["groups"], missingTrainLevels=stats["train"]["missingLevels"],
        missingTestLevels=stats["test"]["missingLevels"], methods=methods,
        versions={k: version(k) for k in ("mlx", "mlx-lm", "transformers", "scikit-learn")}, **versions,
    )
    java = java_groups(texts)
    for tag, (answers, cost) in java.items():
        methods[tag] = dict(score(answers, actual), timing=cost)
    methods["C"] = linear(*data["train"], texts, actual)
    for tag, weights in (("D", None), ("E", adapter)):
        answers, cost, peak = qwen(model, weights, texts)
        methods[tag] = dict(score(answers, actual), timing=cost, mlxPeakMiB=peak)
        methods["AB+" + tag] = score(merge(java["AB"][0], answers), actual)
    if versions != validate(root, model, adapter):
        raise ValueError("评测期间实验版本发生变化")
    results["completedUtc"] = datetime.now(timezone.utc).isoformat()
    serialized = json.dumps(results, allow_nan=False, ensure_ascii=False, indent=2)
    output.parent.mkdir(mode=0o700, exist_ok=True)
    with output.open("x", encoding="utf-8") as stream:
        stream.write(serialized + "\n")
    return results


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True, help="仓库外的独立研究目录")
    parser.add_argument("--model", type=Path, required=True, help="训练时使用的本机基座目录")
    args = parser.parse_args()
    try:
        root = research_root(args.root)
        result = run(root, args.model.expanduser(), root / "adapters/research")
        print("研究评测完成", result["documents"], "份，训练缺档", result["missingTrainLevels"],
              "测试缺档", result["missingTestLevels"])
    except Exception as exc:
        # 第三方异常可能含文档正文、路径等私有内容，终端只展示类型。
        parser.error("请核对分区、实验版本、依赖和报告目录。错误类型 " + type(exc).__name__)


if __name__ == "__main__":
    main()
