"""仅下载指定 revision 的 MLX 量化基座。不传授权头，不执行模型仓库代码，不覆盖本机文件。"""
import argparse
import os
from pathlib import Path
import tempfile
from urllib.request import urlopen

from dataset import digest, private_root

REVISION = "674aaa7240b91e8012fcad5d791b7dfe5ba90207"
URL = "https://huggingface.co/mlx-community/Qwen3.5-2B-4bit/resolve/" + REVISION
# 模型来源及 Apache 2.0 许可见训练指南。不同分词器或模板会改变训练目标，不混用缓存。
FILES = {
    "config.json": (3113, "beb7fc5a6e0405fe332821cf1a8ef7b69bb390a8c8933171647de5579debf949"),
    "tokenizer_config.json": (1139, "e98f1901ac6f0adff67b1d540bfa0c36ac1a0cf59eb72ed78146ef89aafa1182"),
    "chat_template.jinja": (7755, "273d8e0e683b885071fb17e08d71e5f2a5ddfb5309756181681de4f5a1822d80"),
    "tokenizer.json": (19989343, "87a7830d63fcf43bf241c3c5242e96e62dd3fdc29224ca26fed8ea333db72de4"),
    "model.safetensors.index.json": (81722, "8294c05cca7d53a6c33e3db2b379539bd296d054e0b689711b16b6ac93c7e49d"),
    "model.safetensors": (1722271785, "713fe7e5d3c3965f7106b0d0ee17615f7869c23c8d327996df8c1196fbcf07d5"),
}


def verify(path, size, expected):
    if (path.is_symlink() or not path.is_file() or path.stat().st_size != size or digest(path) != expected):
        raise ValueError("权重或配置不匹配，请使用独立空目录")


def provision(root, download):
    folder = root / "models/qwen35"
    if folder.is_symlink():
        raise ValueError("不能使用链接目录")
    folder.mkdir(parents=True, exist_ok=True, mode=0o700)
    for name, (size, expected) in FILES.items():
        path = folder / name
        if path.exists() or not download:
            verify(path, size, expected)
            continue
        with tempfile.NamedTemporaryFile(dir=folder, delete_on_close=False) as tmp:
            with urlopen(f"{URL}/{name}", timeout=120) as response:
                if not response.url.startswith("https://"):
                    raise ValueError("需要 HTTPS 来源")
                while block := response.read(1 << 20):
                    tmp.write(block)
                    if tmp.tell() > size:
                        raise ValueError("下载超限")
            tmp.close()
            verify(Path(tmp.name), size, expected)
            os.link(tmp.name, path)
    print("基座与模板校验通过", REVISION)


if __name__ == "__main__":
    os.umask(0o077)
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--root", type=private_root, required=True)
    cli.add_argument("--download", action="store_true")
    args = cli.parse_args()
    provision(args.root, args.download)
