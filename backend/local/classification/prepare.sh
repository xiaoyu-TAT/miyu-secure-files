#!/bin/bash
set -euo pipefail

# 仅用已安装的 Mac SDK 和项目合成语料。模型、可执行文件和临时编译文件位于 .local。
source_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
runtime_dir="${MIYU_CLASSIFICATION_DIRECTORY:-$source_dir/../../.local/classification}"
target_dir="$runtime_dir/miyu-zh-v1"
umask 077
mkdir -p "$runtime_dir"
# 同一版本需要推理程序和已编译模型两部分，缺少任一项都要重新准备。
if [[ -x "$target_dir/miyu-classifier" && -d "$target_dir/model.mlmodelc" ]]; then
    exit 0
fi
if [[ "$(uname -s)" != Darwin || ! -x /usr/bin/sandbox-exec ]] ||
        ! /usr/bin/xcrun --find coremlcompiler >/dev/null 2>&1; then
    printf '本地模型需要 Mac 已安装的 Xcode、Core ML 编译器和本机进程隔离。\n' >&2
    exit 1
fi

build_dir="$(mktemp -d "$runtime_dir/build.XXXXXX")"
trap 'rm -rf -- "$build_dir"' EXIT
mkdir "$build_dir/publish"
/usr/bin/xcrun swiftc -O -module-cache-path "$build_dir/modules" \
    "$source_dir/MiyuClassifier.swift" -o "$build_dir/publish/miyu-classifier"
/usr/bin/sandbox-exec -p '(version 1)(allow default)(deny network*)' \
    "$build_dir/publish/miyu-classifier" train "$source_dir/training.csv" "$build_dir/model.mlmodel"
/usr/bin/xcrun coremlcompiler compile "$build_dir/model.mlmodel" "$build_dir/publish"

# 同版本的并行准备只保留一次完整发布。如果另一进程已发布，就使用其完整产物。
python3 - "$build_dir/publish" "$target_dir" <<'PY'
import errno
import os
import sys
from pathlib import Path

try:
    os.rename(sys.argv[1], sys.argv[2])
except OSError as error:
    target = Path(sys.argv[2])
    if error.errno not in (errno.EEXIST, errno.ENOTEMPTY) or not (
        os.access(target / 'miyu-classifier', os.X_OK) and (target / 'model.mlmodelc').is_dir()
    ):
        raise
PY
