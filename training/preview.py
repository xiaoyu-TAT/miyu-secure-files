"""仅用于本机查看第二轮微调结果。和工作台同启同停，独立于正式建议服务。

按 verify_preview、PreviewServer、run 阅读。启动时核对研究权重、原分区及同版评测，
只对本机受保护的调用返回限定类别。此入口不能导出权重或将其转成正式适配器。
"""
import argparse
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
from tempfile import TemporaryDirectory

from dataset import digest, private_root
from model import Predictor
from prompt import unique
from research_eval import check_files, partitions, research_root, validate
from server import LocalServer, local_key

PROJECT = Path(__file__).resolve().parents[1]
PREVIEW_MODEL = "miyu-qwen-r2-preview"
PORT = 8089


class PreviewServer(LocalServer):
    """复用同连接鉴权与最小回执。正式客户端的请求标识在此入口无效。"""
    model_id = PREVIEW_MODEL


def verify_preview(root, model):
    """实验必须有完整的四档训练、重载、同版评测和第二轮对照记录，拒绝误选对照权重。"""
    root = research_root(root)
    adapter = root / "adapters/research"
    versions = validate(root, model, adapter)
    reports = root / "reports"
    files = ("training.json", "evaluation.json", "benchmark-pins.json", "checked.json")
    check_files(reports, files)
    check_files(root, ("sha256.json",))

    def read(path):
        return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)

    # 版本清单用于防止无意混入其他轮次的文件，不能代替人工标签复核。
    manifest = read(root / "sha256.json")
    experiment = adapter / "experiment.json"
    for path in [experiment, *(reports / name for name in files)]:
        if not isinstance(manifest, dict) or manifest.get(str(path.relative_to(root))) != digest(path):
            raise ValueError("试用所需的实验记录与本机清单不一致")
    training, evaluation, pins, checked = (read(reports / name) for name in files)
    _, stats = partitions(root / "data/processed")
    if (training != read(experiment) or training.get("splits") != stats or stats["train"]["missingLevels"]
            or pins.get("models", {}).get("R2") != versions or checked.get("matricesVerified") is not True
            or any(evaluation.get(k) != v for k, v in versions.items())
            or evaluation.get("mode") != "research" or evaluation.get("humanReviewed") is not False
            or evaluation.get("splits") != stats or evaluation.get("documents") != stats["test"]["n"]
            or not evaluation.get("completedUtc")):
        raise ValueError("需要完成四档训练和对照评测的第二轮研究权重")
    return adapter


def run(home, root, no_open):
    """优先启动单线程 MLX。工作台沿用原入口与实例，退出时清理本次临时回环凭据。"""
    model = home / "models/qwen35"
    adapter = verify_preview(root, model)
    predictor = Predictor(model, adapter)
    with TemporaryDirectory(prefix=".preview-", dir=home) as folder:
        with PreviewServer(predictor, local_key(folder), port=PORT) as service:
            print("第二轮千问已就绪，仅供本机对照。按 Control+C 停止试用和本次启动的工作台。", flush=True)
            args = ["/bin/bash", PROJECT / "启动密屿.command"]
            if no_open:
                args.append("--no-open")
            env = dict(os.environ, MIYU_QWEN_PREVIEW="true", MIYU_QWEN_ENABLED="false",
                       MIYU_QWEN_KEY_FILE=str(Path(folder) / "loopback.key"), MIYU_ENTERPRISE_AI="false")
            # 轮询前台工作台的退出状态，模型始终在主线程串行推理。只回收本轮创建的进程组。
            service.timeout = 0.4
            workbench = subprocess.Popen(args, cwd=PROJECT, env=env, start_new_session=True)
            try:
                while workbench.poll() is None:
                    service.handle_request()
                return workbench.returncode
            finally:
                if workbench.poll() is None:
                    try:
                        os.killpg(workbench.pid, signal.SIGTERM)
                    except ProcessLookupError:
                        pass
                    workbench.wait()


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--home", required=True, type=private_root)
    parser.add_argument("--root", required=True, type=research_root)
    parser.add_argument("--no-open", action="store_true")
    args = parser.parse_args()
    # 关窗或按下停止键都走同一清理路径，避免模型独自驻留。
    def stop(signum, frame):
        raise KeyboardInterrupt
    for sig in (signal.SIGHUP, signal.SIGTERM):
        signal.signal(sig, stop)
    try:
        return run(args.home, args.root, args.no_open)
    except KeyboardInterrupt:
        return 130
    except (OSError, ValueError, KeyError, TypeError, AttributeError, RuntimeError, ImportError):
        sys.exit("试用启动失败，请检查 8089 端口、本机 MLX 环境、基座和第二轮实验清单。")


if __name__ == "__main__":
    sys.exit(main())
