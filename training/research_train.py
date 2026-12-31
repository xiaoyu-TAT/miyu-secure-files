"""只用于受托机器标注的离线 QLoRA 研究。

读取项目约定的完整分区，先检查分组，再训练和重载。绝不生成或补写人工复核声明。
只在仓库外保存研究权重，不能填入正式服务的适配器配置。
"""
import argparse
import gc
from importlib.metadata import version
import json
import math
import os
from pathlib import Path
import random
import time

from dataset import adapter_digest, fingerprint, lines, model_digest
from fetch_model import FILES, verify
from model import Predictor, load_local
from research_eval import FILES as PARTITION_FILES, check_files, partitions, research_root
from train import Examples, Loss, answer_loss

LIMIT = 2048
# 本项目白名单的答案很短。补足到 64 个位置，避免量化投影切换到另一条数值路径。
POSITIONS = 64


def data_version(root):
    folder = root / "data/processed"
    check_files(folder, PARTITION_FILES)
    return fingerprint(folder, PARTITION_FILES)


def training_config(count):
    """固定两轮和批量一，学习率预热后余弦下降。最少两个样本才能完成预热和退火。"""
    if count < 2:
        raise ValueError("研究训练至少需要两份材料")
    steps = 2 * count
    warmup = max(2, steps // 10)
    return {
        "fine_tune_type": "lora", "num_layers": 1, "seed": 42, "batch_size": 1,
        "lora_parameters": {"rank": 8, "scale": 16.0, "dropout": 0.0},
        "max_seq_length": LIMIT, "mask_prompt": True, "optimizer": "adam",
        "lr_schedule": {"name": "cosine_decay", "arguments": [1e-5, steps - warmup, 1e-6],
                        "warmup": warmup, "warmup_init": 1e-6},
    }


def selective_loss(model, batch, lengths):
    """完整正文参加注意力计算，仅对答案和结束符做词表投影，控制长文训练的峰值内存。"""
    import mlx.core as mx
    import mlx.nn as nn

    if batch.shape[0] != 1:
        raise ValueError("位置掩码仅适用于单样本批次")
    # MLX LM 每次验证之后会重置为训练模式。冻结的前缀层仍需走推理内核，
    # 否则线性注意力会展开长序列梯度。最后一个完整注意力层才有可训练参数。
    for layer in model.layers[:-1]:
        if layer.training:
            layer.eval()
    hidden = model.model(batch[:, :-1])
    positions = lengths[0, 0] + mx.arange(POSITIONS)
    active = positions < lengths[0, 1]
    positions = mx.minimum(positions, batch.shape[1] - 1)
    logits = model.model.embed_tokens.as_linear(hidden[:, positions - 1, :])
    ce = nn.losses.cross_entropy(logits, batch[:, positions])
    return (ce * active).astype(mx.float32).sum() / active.sum(), active.sum()


def check_loss(model, train, valid):
    """核验损失路径。每条样本的答案都必须完整，预检用短序列比对默认全词表实现。"""
    import mlx.core as mx

    for tokens, start in train.rows + valid.rows:
        if not 0 < start < len(tokens) or len(tokens) - start > POSITIONS:
            raise ValueError("答案超出可监督范围")
    tokens, start = min(train.rows, key=lambda row: len(row[0]))
    # 仅数值等价性检查限制长度，训练和验证始终读取 Examples 中的完整序列。
    offset = max(0, len(tokens) - 512)
    batch = mx.array([tokens[offset:] + [0] * 3])
    bounds = mx.array([[start - offset, len(tokens) - offset]])
    expected, n = answer_loss(model, batch, bounds)
    actual, m = selective_loss(model, batch, bounds)
    delta = abs(expected.item() - actual.item())
    if not (n.item() == m.item() == len(tokens) - start and math.isfinite(delta) and delta < 0.005):
        raise ValueError("答案位置或损失与全词表参考实现不符")
    return delta


def save(path, data):
    with path.open("x", encoding="utf-8") as out:
        json.dump(data, out, ensure_ascii=False, allow_nan=False, sort_keys=True, indent=2)
        out.write("\n")


def train_local(base, folder, out, stats):
    """只提供训练、验证两个分区给优化器。模型与梯度在函数返回后释放，随后独立验证重载。"""
    import mlx.core as mx
    from mlx.optimizers import Adam
    from mlx.utils import tree_flatten
    from mlx_lm.tuner.datasets import CacheDataset
    from mlx_lm.tuner.trainer import TrainingArgs, evaluate, train
    from mlx_lm.tuner.utils import build_schedule, linear_to_lora_layers
    import numpy as np

    config = training_config(stats["train"]["n"])
    seed = config["seed"]
    random.seed(seed)
    mx.random.seed(seed)
    np.random.seed(seed)
    mx.set_cache_limit(768 * 1024**2)
    model, tokenizer = load_local(base)
    if not model.language_model.args.tie_word_embeddings or model.layers[-1].is_linear:
        raise ValueError("低内存训练仅支持已核对的共享输出权重基座")
    training, valid = [Examples(list(lines(folder / (p + ".jsonl"))), tokenizer, LIMIT)
                       for p in ("train", "valid")]
    delta = check_loss(model, training, valid)
    steps = 2 * len(training)
    out.mkdir(mode=0o700)
    save(out / "adapter_config.json", config)
    mx.random.seed(seed)
    np.random.seed(seed)
    model.freeze()
    linear_to_lora_layers(model, config["num_layers"], config["lora_parameters"])
    count = sum(x.size for _, x in tree_flatten(model.trainable_parameters()))
    if not count or any(tree_flatten(layer.trainable_parameters()) for layer in model.layers[:-1]):
        raise ValueError("适配器没有隔离在最后一层")
    optimizer = Adam(learning_rate=build_schedule(config["lr_schedule"]))
    args = TrainingArgs(batch_size=1, iters=steps, val_batches=-1, steps_per_report=1,
                        steps_per_eval=len(training) + 1, max_seq_length=LIMIT,
                        steps_per_save=len(training), adapter_file=out / "adapters.safetensors")
    trace = Loss(model, out)
    mx.clear_cache()
    mx.reset_peak_memory()
    start = time.monotonic()
    train(model=model, optimizer=optimizer, train_dataset=CacheDataset(training),
          val_dataset=CacheDataset(valid), args=args, loss=selective_loss, training_callback=trace)
    # 训练器在更新前回调，末步更新后还需一次独立验证。只比较有更新的候选。
    final = evaluate(model, CacheDataset(valid), batch_size=1, num_batches=-1,
                     max_seq_length=LIMIT, loss=selective_loss)
    trace.on_val_loss_report({"iteration": steps, "val_loss": final})
    elapsed = time.monotonic() - start
    if len(trace.train) != steps or not (out / f"{steps:07d}_adapters.safetensors").is_file():
        raise ValueError("训练步数或末步检查点不完整")
    (out / "best.safetensors").replace(out / "adapters.safetensors")
    return dict(mode="research", humanReviewed=False, splits=stats, steps=steps, epochs=2,
                train_count=len(training), valid_count=len(valid), parameters=count, lossDelta=delta,
                train=trace.train, validation=trace.valid, selected_step=trace.step,
                train_seconds=round(elapsed, 3), peak_gb=round(mx.get_peak_memory() / 1e9, 3),
                versions={p: version(p) for p in ("mlx", "mlx-lm", "transformers")})


def run(root, base):
    """研究模式在独立目录运行。已有实验、链接或版本漂移一律拒绝，避免替换正式证据。"""
    root = research_root(root)
    base = Path(base).expanduser()
    out = root / "adapters/research"
    report = root / "reports/training.json"
    for path in (out, report, root / "reports/evaluation.json", root / "data/processed/manifest.json"):
        if path.exists() or path.is_symlink():
            raise FileExistsError("请为研究实验使用独立新目录")
    folder = root / "data/processed"
    data = data_version(root)
    _, stats = partitions(folder)
    check_files(base, FILES)
    for name, (size, expected) in FILES.items():
        verify(base / name, size, expected)
    pin = model_digest(base)
    out.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    result = train_local(base, folder, out, stats)
    gc.collect()
    import mlx.core as mx
    mx.clear_cache()
    weights = adapter_digest(out)
    predictor = Predictor(base, out)
    result["reload"] = any(predictor.predict(x["messages"][1]["content"])
                           for x in lines(folder / "valid.jsonl"))
    if not result["reload"] or (data, pin, weights) != (data_version(root), model_digest(base), adapter_digest(out)):
        raise ValueError("重载失败或数据、模型版本发生变化")
    result.update(model=pin, data=data, adapter=weights)
    report.parent.mkdir(mode=0o700, exist_ok=True)
    save(out / "experiment.json", result)
    save(report, result)
    return result


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--model", type=Path, required=True)
    args = parser.parse_args()
    try:
        result = run(args.root, args.model)
        print("研究适配器重载成功，选择步数", result["selected_step"])
    except Exception as exc:
        parser.error("研究训练中止，请检查独立目录、分区、基座及运行环境。错误类型 " + type(exc).__name__)
