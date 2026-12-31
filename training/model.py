"""只在本机加载模型。聊天模板与训练一致，长文件按字符边界分块并复查实际 token 数。"""
import os
from pathlib import Path
import time

from prompt import LEVELS, TOPICS, decode, messages, supported

os.environ["HF_HUB_OFFLINE"] = "1"
os.environ["HF_HUB_DISABLE_TELEMETRY"] = "1"


def load_local(model_path, adapter_path=None):
    """不接受仓库名或远程自定义代码。适配器的用途在正式评测与服务入口另外检查。"""
    from mlx_lm import load
    model = Path(model_path).resolve(strict=True)
    adapter = Path(adapter_path).resolve(strict=True) if adapter_path else None
    if not (model / "model.safetensors").is_file():
        raise ValueError("本机缺少完整权重")
    return load(str(model), adapter_path=str(adapter) if adapter else None,
                tokenizer_config={"trust_remote_code": False}, trust_remote_code=False)


def template(tokenizer, text):
    return tokenizer.apply_chat_template(messages(text), tokenize=True, add_generation_prompt=True,
                                         enable_thinking=False, return_dict=False)


def chunks(text, fits):
    """相邻块有重叠，避免关键短语被切开。绝不以截断前缀代表整份文本。"""
    start = 0
    while start < len(text):
        end = min(start + 3000, len(text))
        while not fits(text[start:end]):
            end = (start + end) // 2
            if end <= start:
                raise ValueError("超出上下文")
        yield text[start:end]
        if end == len(text):
            return
        start = end - min(64, (end - start) // 4)


def allowed_sampler(tokenizer):
    """限定生成空间为六种合法组合和空对象。每个分叉由模型选择，绝不纠正或复述自由文本。
    每次生成单独创建状态，避免前一份文件的选择影响下一份。空对象仍计入未判断。
    """
    import mlx.core as mx
    root = {}
    for choice in ["{}"] + [messages("", reason)[-1]["content"] for reason in TOPICS]:
        node = root
        for token in tokenizer.encode(choice, add_special_tokens=False):
            node = node.setdefault(token, {})
        node[tokenizer.eos_token_id] = {}
    current = root

    def sample(log_probs):
        nonlocal current
        if not current:
            return mx.array([tokenizer.eos_token_id])
        options = list(current)
        chosen = options[0] if len(options) == 1 else options[mx.argmax(log_probs[0, options]).item()]
        current = current[chosen]
        return mx.array([chosen])

    return sample


class Predictor:
    """一次判断只接受固定格式结果，任一块未能完整推理就放弃本次模型建议。"""
    def __init__(self, model_path, adapter_path=None):
        self.model, self.tokenizer = load_local(model_path, adapter_path)

    def one(self, text):
        from mlx_lm import stream_generate
        tokens = template(self.tokenizer, text)
        answer = []
        for item in stream_generate(self.model, self.tokenizer, prompt=tokens, max_tokens=48,
                                    sampler=allowed_sampler(self.tokenizer)):
            answer.append(item.text)
            if item.finish_reason == "stop":
                return decode("".join(answer))
        return None

    def predict(self, text, deadline=None):
        if not supported(text):
            return None
        best = None
        for part in chunks(text, lambda s: len(template(self.tokenizer, s)) <= 2000):
            if deadline and time.monotonic() >= deadline:
                return None
            answer = self.one(part) if part.strip() else None
            if not answer or (deadline and time.monotonic() >= deadline):
                return None
            if not best or LEVELS.index(answer["level"]) > LEVELS.index(best["level"]):
                best = answer
        return best
