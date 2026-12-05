#!/bin/bash
set -euo pipefail

# 使用已有的 Apple SDK。在项目本地编译，验证系统已具备简体中文向量能力后才发布。
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
runtime="${MIYU_EMBEDDING_DIRECTORY:-$here/../../.local/knowledge}"
target="$runtime/miyu-embedding"
[[ "$(uname -s)" == Darwin && -x /usr/bin/sandbox-exec ]]
[[ ! -L "$runtime" && ! -L "$target" ]]
umask 077
mkdir -p "$runtime"
build="$(mktemp -d "$runtime/build.XXXXXX")"
trap 'rm -rf -- "$build"' EXIT
/usr/bin/xcrun swiftc -O -module-cache-path "$build/modules" "$here/MiyuEmbedding.swift" -o "$build/miyu-embedding"
printf '%s' '["本机模型","本地语义检索"]' |
    /usr/bin/sandbox-exec -p '(version 1)(allow default)(deny network*)' "$build/miyu-embedding" >/dev/null
mv -f -- "$build/miyu-embedding" "$target"
