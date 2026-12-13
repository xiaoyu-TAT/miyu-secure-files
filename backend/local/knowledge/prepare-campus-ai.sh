#!/bin/bash
set -euo pipefail
umask 077

# 只在项目忽略目录保存固定版本的 Apple Silicon 推理程序和公开模型权重。
# 准备步骤不读取知识库或问句，也不安装系统软件。
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
backend="$(cd -- "$here/../.." && pwd -P)"
state="$backend/.local"
assets="$state/campus-ai"
runtime="$assets/runtime"
model="$assets/model.gguf"
release="b12977"
archive_name="llama-$release-bin-macos-arm64.tar.gz"
runtime_url="https://github.com/ggml-org/llama.cpp/releases/download/$release/$archive_name"
runtime_sha="3eca6041c3a4e1a42c56136c34b88c55f5dc52028b8947f3e688548de1d7b1c9"
model_commit="91cad51170dc346986eccefdc2dd33a9da36ead9"
model_url="https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/$model_commit/qwen2.5-1.5b-instruct-q4_k_m.gguf"
model_sha="6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e"

if [[ "$(uname -s)" != Darwin || "$(uname -m)" != arm64 || ! -x /usr/bin/sandbox-exec ]]; then
    printf '校园 AI 本机准备脚本需要支持 sandbox-exec 的 Apple Silicon Mac。\n' >&2
    exit 1
fi
for path in "$state" "$assets" "$runtime" "$model"; do
    if [[ -L "$path" ]]; then
        printf '校园 AI 安装路径不能为符号链接：%s\n' "$path" >&2
        exit 1
    fi
done

mkdir -p -- "$assets"
lock="$assets/.prepare-lock"
if ! mkdir -- "$lock" 2>/dev/null; then
    printf '校园 AI 准备目录正在使用：%s\n' "$lock" >&2
    exit 1
fi
stage=""
# 异常退出也要释放准备锁，下一次启动才能重新尝试。
cleanup() {
    if [[ -n "$stage" ]]; then rm -rf -- "$stage"; fi
    rmdir -- "$lock"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
stage="$(mktemp -d "$assets/prepare.XXXXXX")"

# 只校验完整下载。中断时清理暂存文件，已通过校验的安装可安全复用。
verify() {
    printf '%s  %s\n' "$1" "$2" | /usr/bin/shasum -a 256 -c -
}

download() {
    /usr/bin/curl --disable --fail --location --silent --show-error \
        --proto '=https' --proto-redir '=https' --retry 2 --connect-timeout 15 --max-time 900 \
        --output "$2" "$1"
    verify "$3" "$2"
}

if [[ -e "$runtime" ]]; then
    if [[ ! -x "$runtime/llama-completion" || ! -f "$runtime/.release" || "$(< "$runtime/.release")" != "$release" ]]; then
        printf '已有的校园 AI 运行时与固定版本不符：%s\n' "$runtime" >&2
        exit 1
    fi
else
    printf '正在下载本机推理程序 %s…\n' "$release"
    archive="$stage/$archive_name"
    download "$runtime_url" "$archive" "$runtime_sha"
    /usr/bin/tar -xzf "$archive" -C "$stage"
    extracted="$stage/llama-$release"
    [[ -x "$extracted/llama-completion" ]]
    printf '%s\n' "$release" > "$extracted/.release"
    mv -- "$extracted" "$runtime"
fi

if [[ -f "$model" ]]; then
    verify "$model_sha" "$model"
else
    printf '正在下载通义千问 1.5B 指令模型（约 1.12 GB）…\n'
    download "$model_url" "$stage/model.gguf" "$model_sha"
    mv -- "$stage/model.gguf" "$model"
fi

# 禁网检查可执行文件能否在本机加载同目录的依赖库。
/usr/bin/env -i PATH=/usr/bin:/bin /usr/bin/sandbox-exec -p '(version 1)(allow default)(deny network*)' \
    "$runtime/llama-completion" --version
printf '校园 AI 模型和运行时已准备完成：%s\n' "$assets"
