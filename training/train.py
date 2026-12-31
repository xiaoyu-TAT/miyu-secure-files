"""本机 QLoRA。先做公开文本的十步工程试跑，正式模式必须来自人工复核的独立四档划分。
单卡、批量一。以完整正文训练，不用整份标签监督任意片段。超过上限则报告，禁止静默截断答案。
"""
import argparse
import gc
import json
import math
import os
from pathlib import Path
import time

from dataset import (adapter_digest, digest, lines, model_digest, pilot_split_digest, private_root,
                     verify_formal)
from model import Predictor, load_local, template
from prompt import messages, supported


class Examples:
    """显式关掉思考模式，并逐条核对监督起点；模板更新后前缀不一致时禁止训练。"""
    def __init__(self, rows, tokenizer, limit):
        self.rows = []
        for row in rows:
            chat = row["messages"]
            prefix = template(tokenizer, chat[1]["content"])
            tokens = tokenizer.apply_chat_template(chat, tokenize=True, enable_thinking=False,
                                                   return_dict=False)
            # 结束符之后的模板换行不属于服务生成目标。训练的目标必须与约束解码逐个 token 对齐。
            target = tokenizer.encode(chat[2]["content"], add_special_tokens=False) + [tokenizer.eos_token_id]
            if tokens[:len(prefix) + len(target)] != prefix + target:
                raise ValueError("训练和推理模板不一致")
            tokens = prefix + target
            if len(tokens) > limit:
                raise ValueError("存在过长样本，请调整长度或单独核标较短的完整文档")
            self.rows.append((tokens, len(prefix)))

    def __len__(self):
        return len(self.rows)

    def __getitem__(self, index):
        return self.rows[index]

    @staticmethod
    def process(item):
        return item


def pilot_data(root, tokenizer):
    """仅对来源明确的完整公告做格式试跑。来源推定不等于人工标签，单独存放。"""
    source = root / "data/cleaned/pilot.jsonl"
    summary = json.loads((root / "reports/prepare.json").read_text())
    if digest(source) != summary["sha256"]:
        raise ValueError("公开来源摘要不一致")
    eligible, groups = [], set()
    for item in lines(source):
        text = item["text"]
        if (item["source"] not in ("bid", "docfee") or not supported(text)
                or item["group"] in groups):
            continue
        if len(template(tokenizer, text)) + 48 <= 512:
            groups.add(item["group"])
            eligible.append({"id": item["id"], "group": item["group"],
                             "messages": messages(text, "PUBLIC_NOTICE")})
        if len(eligible) == 12:
            break
    if len(eligible) != 12:
        raise ValueError("需十二份来自独立分组的短公告")
    folder = root / "data/pilot"
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    for name, rows in (("train", eligible[:10]), ("valid", eligible[10:])):
        with (folder / f"{name}.jsonl").open("x", encoding="utf-8") as f:
            for row in rows:
                f.write(json.dumps(row, ensure_ascii=False) + "\n")
    return eligible[:10], eligible[10:], summary["sha256"]


class Loss:
    """只记标量。MLX 在更新之前回调验证损失，按实际已完成步数保留最佳权重。"""
    def __init__(self, model, folder):
        self.model, self.folder = model, folder
        self.train, self.valid = [], []
        self.best = math.inf

    def on_train_loss_report(self, data):
        if not math.isfinite(data["train_loss"]):
            raise ValueError("训练损失无效")
        self.train.append({k: float(data[k]) for k in ("iteration", "train_loss", "learning_rate",
                                                        "tokens_per_second", "peak_memory")})

    def on_val_loss_report(self, data):
        import mlx.core as mx
        from mlx.utils import tree_flatten
        loss = float(data["val_loss"])
        step = int(data["iteration"])
        if not math.isfinite(loss):
            raise ValueError("验证损失无效")
        self.valid.append({"iteration": step, "val_loss": loss})
        if step and loss < self.best:
            self.best, self.step = loss, step
            mx.save_safetensors(str(self.folder / "best.safetensors"),
                                dict(tree_flatten(self.model.trainable_parameters())))


def answer_loss(model, batch, lengths):
    """MLX LM 0.32.2 的默认损失使用闭区间，批处理器给出的却是右开区间。
    只保留首个答案 token 至结束标记，排除模板提示及结尾的首个填充位。训练和验证共用。
    """
    import mlx.core as mx
    from mlx_lm.tuner.trainer import default_loss
    return default_loss(model, batch, lengths - mx.array([0, 1]))


def fit(root, model_path, mode, epochs, limit):
    """只将训练和验证组交给 MLX。无外部记录器，保留最优步和完整训练末步供复核。"""
    from mlx_lm.tuner.utils import build_schedule, linear_to_lora_layers
    from mlx_lm.tuner.datasets import CacheDataset
    from mlx_lm.tuner.trainer import TrainingArgs, evaluate, train as train_loop
    from mlx.optimizers import Adam
    import mlx.core as mx
    import numpy as np
    import importlib.metadata

    if mode == "formal":
        data_version = verify_formal(root)
        folder = root / "data/processed"
        train_rows, valid_rows = [list(lines(folder / (p + ".jsonl"))) for p in ("train", "valid")]
    model, tokenizer = load_local(model_path)
    if json.loads((model_path / "config.json").read_text())["quantization"]["bits"] != 4:
        raise ValueError("请指定已核对的 4bit 基座")
    if mode == "pilot":
        train_rows, valid_rows, data_version = pilot_data(root, tokenizer)
        limit, epochs = 512, 1
        split_version = pilot_split_digest(root)
    train = Examples(train_rows, tokenizer, limit)
    valid = Examples(valid_rows, tokenizer, limit)
    steps = len(train) * epochs
    target = root / "adapters" / mode
    target.mkdir(parents=True, exist_ok=False, mode=0o700)
    config = {"fine_tune_type": "lora", "num_layers": 4,
              "lora_parameters": {"rank": 8, "scale": 16.0, "dropout": 0.0},
              "seed": 42, "mask_prompt": True, "batch_size": 1, "max_seq_length": limit,
              "optimizer": "adam", "lr_schedule": {"name": "cosine_decay",
                  "arguments": [1e-5, steps, 1e-6], "warmup": max(1, steps // 20), "warmup_init": 1e-6}}
    (target / "adapter_config.json").write_text(json.dumps(config, indent=2))
    np.random.seed(config["seed"])
    mx.random.seed(config["seed"])
    model.freeze()
    linear_to_lora_layers(model, config["num_layers"], config["lora_parameters"])
    args = TrainingArgs(batch_size=config["batch_size"], iters=steps, val_batches=-1,
                        max_seq_length=limit, steps_per_save=len(train),
                        steps_per_eval=5 if mode == "pilot" else len(train),
                        steps_per_report=1 if mode == "pilot" else 10,
                        adapter_file=target / "adapters.safetensors")
    trace = Loss(model, target)
    start = time.monotonic()
    train_loop(model=model, optimizer=Adam(learning_rate=build_schedule(config["lr_schedule"])),
               train_dataset=CacheDataset(train), val_dataset=CacheDataset(valid),
               args=args, loss=answer_loss, training_callback=trace)
    # 末次权重尚未参加更新前的验证回调，补验后才选择正式适配器。
    final_loss = evaluate(model, CacheDataset(valid), batch_size=1, num_batches=-1, max_seq_length=limit, loss=answer_loss)
    trace.on_val_loss_report({"iteration": steps, "val_loss": final_loss})
    if mode == "formal":
        (target / "best.safetensors").replace(target / "adapters.safetensors")
    result = dict(mode=mode, steps=steps, epochs=epochs, train_count=len(train), valid_count=len(valid),
                  train=trace.train, validation=trace.valid, selected_step=trace.step if mode == "formal" else steps,
                  train_seconds=round(time.monotonic()-start, 3), peak_gb=round(mx.get_peak_memory()/1e9, 3),
                  model=model_digest(model_path), data=data_version, adapter=adapter_digest(target),
                  versions={key: importlib.metadata.version(key) for key in ("mlx", "mlx-lm", "transformers")})
    if mode == "pilot":
        result["split"] = split_version
    return result


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=private_root, required=True)
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--mode", required=True, choices=("pilot", "formal"))
    parser.add_argument("--epochs", type=int, default=2, choices=(1, 2, 3))
    parser.add_argument("--limit", type=int, choices=(512, 1024, 2048), default=2048)
    args = parser.parse_args()
    root, model = args.root, args.model.resolve(strict=True)
    result = fit(root, model, args.mode, args.epochs, args.limit)
    gc.collect()
    folder = root / "adapters" / args.mode
    # 合成探针只检查加载和输出结构，不参与训练或评测，不保存回答文本。
    result["reload"] = Predictor(model, folder).predict("已向社会发布的公告，欢迎转载。") is not None
    if not result["reload"]:
        raise ValueError("重载后未得到合法的结构化结果")
    (root / "reports").mkdir(mode=0o700, exist_ok=True)
    data = json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
    (root / "reports" / (args.mode + "-training.json")).write_text(data)
    (folder / "experiment.json").write_text(data)
    print("训练完成并通过重载检查", args.mode, result["steps"])


if __name__ == "__main__":
    main()
