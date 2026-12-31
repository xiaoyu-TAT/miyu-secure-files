"""离线评测入口。先核实数据与适配器，再逐份运行各组，最后仅输出统计量。

--pilot 只读未经人工核标的公告候选，可只运行 Java。正式评测使用同一次冻结的
训练、验证、测试划分，禁止试跑适配器和重复覆盖结论。所有文档均留在仓库外。
"""
import argparse
import base64
from collections import Counter
from datetime import datetime, timezone
import gc
from importlib.metadata import version
import json
import math
import os
from pathlib import Path
import platform
import resource
from statistics import median
import subprocess
import sys
from tempfile import TemporaryDirectory
from time import perf_counter_ns

from dataset import adapter_digest, digest, formal_digest, lines, model_digest, private_root, verify_adapter
from prompt import LEVELS, TOPICS, decode, supported
from report import render

HERE = Path(__file__).resolve().parent
REVIEW = "REVIEW"
OUTPUTS = (*LEVELS, REVIEW)


def ratio(a, b):
    return a / b if b else None


def summary(predicted, actual=None):
    """未给出建议保留在总分母内。无真值时不计算任何正确性指标。"""
    if actual is not None and set(actual) != set(LEVELS):
        raise ValueError("正式测试缺少四档真值或样本数不一致")
    return observed_metrics(predicted, actual)


def observed_metrics(predicted, actual=None):
    """两种评测共用的计数口径。研究集可以缺档，正式评测必须先通过 summary 校验。"""
    if not predicted or not set(predicted) <= set(OUTPUTS):
        raise ValueError("预测档位错误")
    n = len(predicted)
    counts = Counter(predicted)
    answered = n - counts[REVIEW]
    result = {"n": n, "counts": {k: counts[k] for k in OUTPUTS}, "coverage": answered / n}
    if actual is None:
        return result
    if len(actual) != n or not set(actual) <= set(LEVELS):
        raise ValueError("参考档位错误或样本数不一致")
    # 混淆矩阵固定行列顺序。某档从未被预测时精确率为空，有真值的该档 F1 为零。
    matrix = [[0] * len(OUTPUTS) for _ in LEVELS]
    for real, guess in zip(actual, predicted, strict=True):
        matrix[LEVELS.index(real)][OUTPUTS.index(guess)] += 1
    per_level = {}
    for i, label in enumerate(LEVELS):
        support, positive = sum(matrix[i]), sum(row[i] for row in matrix)
        hit = matrix[i][i]
        per_level[label] = {"n": support, "precision": ratio(hit, positive),
                            "recall": ratio(hit, support), "f1": 2 * hit / (support + positive) if support else None}
    available = [v["f1"] for v in per_level.values() if v["n"]]
    correct = sum(row[i] for i, row in enumerate(matrix))
    # 高度机密判为机密也是降档，但不能重复计入「敏感判为公开或内部」。
    sensitive = sum(map(sum, matrix[2:]))
    lows = sum(sum(row[:2]) for row in matrix[2:])
    public_raised = sum(matrix[0][1:4])
    result.update(matrix=matrix, perLevel=per_level, correct=correct, accuracy=correct / n,
                  answeredAccuracy=ratio(correct, answered),
                  macroF1=sum(available) / len(LEVELS) if len(available) == len(LEVELS) else None,
                  sensitive=sensitive, sensitiveLower=lows, sensitiveLowerRate=ratio(lows, sensitive),
                  sensitiveReview=matrix[2][-1] + matrix[3][-1],
                  restrictedToConfidential=matrix[3][2],
                  publicHigher=public_raised, publicHigherRate=ratio(public_raised, sum(matrix[0])))
    return result


def timing(ns):
    """首份单列。P95 用最近秩，至少 20 份才报告，不把估计的合并耗时当实测。"""
    ms = [t / 1e6 for t in ns]
    return {"firstMs": ms[0], "medianMs": median(ms), "totalMs": sum(ms),
            "warmMedianMs": median(ms[1:]) if len(ms) > 1 else None,
            "p95Ms": sorted(ms)[math.ceil(.95 * len(ms)) - 1] if len(ms) >= 20 else None}


def java_groups(texts):
    """只编译两份生产类和同包入口。子进程只接收正文，无法从参数或管道取得真值。"""
    main = HERE.parent / "backend/src/main"
    package = main / "java/com/miyu/backend/ai/classification"
    env = {k: os.environ[k] for k in ("HOME", "PATH", "LANG", "JAVA_HOME", "TMPDIR") if k in os.environ}
    if sys.platform == "darwin":
        home = subprocess.check_output(["/usr/libexec/java_home", "-v", "21"], env=env, text=True).strip()
        env["PATH"] = str(Path(home) / "bin") + os.pathsep + env["PATH"]
    with TemporaryDirectory(prefix="miyu-benchmark-") as temp:
        def run(cmd, data=None):
            return subprocess.run(cmd, cwd=temp, env=env, input=data, capture_output=True,
                                  timeout=240, check=True).stdout
        run(["javac", "-proc:none", "-encoding", "UTF-8", "--release", "21", "-d", temp,
             package / "ContentClassifier.java", package / "TextLevelModel.java", HERE / "Benchmark.java"])
        payload = b"".join(base64.b64encode(text.encode()) + b"\n" for text in texts)
        output = run(["java", "-cp", temp + os.pathsep + str(main / "resources"),
                      "com.miyu.backend.ai.classification.Benchmark"], payload).decode("ascii").splitlines()
    if len(output) != len(texts) + 1:
        raise ValueError("Java 结果条数异常")
    rule, neighbor, combined, cost_a, cost_b = zip(*(line.split() for line in output[1:]), strict=True)
    if tuple(merge(rule, neighbor)) != combined:
        raise ValueError("Java 组合判定与离线合并不一致")
    return {"A": (rule, timing(list(map(int, cost_a)))),
            "B": (neighbor, dict(timing(list(map(int, cost_b))), loadMs=int(output[0]) / 1e6)),
            "AB": (combined, {})}


def merge(first, second):
    """同一批文件按最严格的有效档位合并，缺失结果不能导致降档。"""
    order = (REVIEW, *LEVELS)
    return [max(a, b, key=order.index) for a, b in zip(first, second, strict=True)]


def logistic(train_text, labels):
    """C 组固定超参数。词表和文档频率只在训练集拟合，连验证集都不参与向量构建。"""
    if set(labels) != set(LEVELS) or len(train_text) != len(labels):
        raise ValueError("训练数据缺少完整四档标签")
    return fit_logistic(train_text, labels)


def fit_logistic(train_text, labels):
    """共享同一套字符向量与平衡逻辑回归参数。只能拟合训练分区实际出现的档位。"""
    if len(train_text) != len(labels) or len(set(labels)) < 2 or not set(labels) <= set(LEVELS):
        raise ValueError("逻辑回归要求至少两档有效训练标签且数量一致")
    from sklearn.feature_extraction.text import TfidfVectorizer
    from sklearn.linear_model import LogisticRegression
    from sklearn.pipeline import make_pipeline

    pipeline = make_pipeline(TfidfVectorizer(analyzer="char", ngram_range=(2, 4)),
                             LogisticRegression(class_weight="balanced", max_iter=1000, random_state=42))
    pipeline.fit(train_text, labels)
    return lambda text: str(pipeline.predict([text])[0])


def measure(texts, predict):
    """拒判和超时继续计入分母；实现故障中止整组，禁止跳过异常样本。"""
    answers, durations = [], []
    timeouts = 0
    for text in texts:
        start = perf_counter_ns()
        try:
            guess = predict(text)
        except TimeoutError:
            guess = None
            timeouts += 1
        durations.append(perf_counter_ns() - start)
        answers.append(REVIEW if guess is None else guess)
    return answers, dict(timing(durations), timeouts=timeouts)


def read(path, pilot):
    """读取完整文档，保留换行。超出应用输入范围时拒绝整个批次，禁止截断再测。"""
    texts, labels, groups, identifiers = [], [], set(), set()
    if path.is_symlink():
        raise ValueError("文档不能是链接文件")
    for row in lines(path):
        if not row["id"] or row["id"] in identifiers or not row["group"]:
            raise ValueError("批内缺少分组或文档重复")
        groups.add(row["group"])
        identifiers.add(row["id"])
        if pilot:
            text = row["text"]
        else:
            _, user, assistant = row["messages"]
            text = user["content"]
            target = decode(assistant["content"])
            if not target:
                raise ValueError("目标档位或依据不符")
            labels.append(target["level"])
        if not supported(text):
            raise ValueError("正文不符合分级输入要求")
        texts.append(text)
    if not texts or (not pilot and set(labels) != set(LEVELS)):
        raise ValueError("未取得有效文档或四档不完整")
    return texts, None if pilot else labels, len(groups)


def experiment(root, pilot, model, adapter):
    root = private_root(root)
    if pilot:
        if adapter is not None:
            raise ValueError("公告观察不能使用适配器")
        sample = root / "data/cleaned/pilot.jsonl"
    else:
        if model is None or adapter is None:
            raise ValueError("正式对照须有基座和正式适配器")
        # verify_adapter 同时重放 verify_formal，检查核标记录、分组和数据版本。
        verify_adapter(root, model, adapter)
        sample = root / "data/processed/test.jsonl"
    start = perf_counter_ns()
    texts, actual, groups = read(sample, pilot)
    result = {"pilot": pilot, "documents": len(texts), "groups": groups, "rows": LEVELS, "columns": OUTPUTS,
              "startedUtc": datetime.now(timezone.utc).isoformat(), "platform": platform.system(),
              "machine": platform.machine(), "parseMs": (perf_counter_ns() - start) / 1e6,
              "medianChars": median(map(len, texts)), "maxChars": max(map(len, texts)), "methods": {}}
    # 只在本机保存整个批次的摘要，防止拼接不同模型或不同语料版本的损失与评测结果。
    result["data"] = digest(sample) if pilot else formal_digest(root)
    if model is not None:
        result["model"] = model_digest(model)
    if adapter is not None:
        result["adapter"] = adapter_digest(adapter)
    scores = result["methods"]
    java = java_groups(texts)
    for name, (answers, cost) in java.items():
        scores[name] = dict(summary(answers, actual), timing=cost)
    if not pilot:
        train_text, labels, _ = read(sample.with_name("train.jsonl"), False)
        start = perf_counter_ns()
        predict = logistic(train_text, labels)
        fit_ms = (perf_counter_ns() - start) / 1e6
        answers, cost = measure(texts, predict)
        scores["C"] = dict(summary(answers, actual), timing=cost, fitMs=fit_ms,
                           sklearnVersion=version("scikit-learn"))
        del predict, train_text
    if model is not None:
        import mlx.core as mx
        from model import Predictor

        result["versions"] = {k: version(k) for k in ("mlx", "mlx-lm", "transformers")}
        variants = [("D", None)] if pilot else [("D", None), ("E", adapter)]
        for name, weights in variants:
            # 分开测基座与适配器的 MLX 活跃分配峰值，仅在单独的评测进程内重置。
            mx.clear_cache()
            mx.reset_peak_memory()
            start = perf_counter_ns()
            predictor = Predictor(model, adapter_path=weights)
            load_ms = (perf_counter_ns() - start) / 1e6

            def classify(text):
                reply = predictor.predict(text)
                if reply and reply.get("level") in LEVELS and TOPICS.get(reply.get("reason")) == reply["level"]:
                    return reply["level"]
                return None

            answers, cost = measure(texts, classify)
            mx.synchronize()
            scores[name] = dict(summary(answers, actual), timing=dict(cost, loadMs=load_ms),
                                mlxPeakMiB=mx.get_peak_memory() / 1024**2)
            scores["AB+" + name] = summary(merge(java["AB"][0], answers), actual)
            del predictor
            gc.collect()
    # ru_maxrss 只涵盖当前 Python 进程，勿将其标为整机峰值、Metal 显存或独立模型开销。
    result["pythonPeakRssMiB"] = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / (
        1024**2 if sys.platform == "darwin" else 1024)
    return result


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--root", required=True, type=private_root, help="仓库外的私有实验目录")
    cli.add_argument("--pilot", action="store_true", help="只观察未核标公告的输出分布")
    cli.add_argument("--model", type=Path, help="本机模型目录")
    cli.add_argument("--adapter", type=Path, help="经核验的正式适配器目录")
    args = cli.parse_args()
    os.umask(0o077)
    root = args.root
    output = root / "reports" / ("pilot-evaluation" if args.pilot else "evaluation")
    paths = (output.with_suffix(".json"), output.with_suffix(".html"))
    if any(p.is_symlink() for p in paths):
        cli.error("请使用仓库外的独立实验目录")
    if not args.pilot and any(p.exists() for p in paths):
        cli.error("正式报告已存在，禁止覆盖留出集结果")
    try:
        result = experiment(root, args.pilot, args.model, args.adapter)
        data = json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
        files = (data, render(result))
        output.parent.mkdir(exist_ok=True)
        for path, contents in zip(paths, files, strict=True):
            with path.open("w" if args.pilot else "x", encoding="utf-8") as stream:
                stream.write(contents)
        print(output.name, result["documents"], "份", ", ".join(result["methods"]))
    except Exception:
        # 外部工具报错可能附带输入片段、私人目录或模型生成文本，禁止在终端回显。
        cli.error("评测中止，请检查数据核标与分组、基座和适配器版本、JDK 21 以及运行环境")


if __name__ == "__main__":
    main()
