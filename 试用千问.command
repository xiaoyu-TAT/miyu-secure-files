#!/bin/bash
# 仅本次工作台显示第二轮研究判断。普通启动方式及其服务配置保持不变。
set +x
set -euo pipefail
umask 077
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
cd "$project_dir"
export PATH="${PATH:-/usr/bin:/bin}:/opt/homebrew/bin:/usr/local/bin:$HOME/.docker/bin:/Applications/Docker.app/Contents/Resources/bin:/usr/sbin"
if [[ $# -gt 1 || ( $# -eq 1 && "$1" != --no-open ) ]]; then
    echo '用法 ./试用千问.command [--no-open]' >&2
    exit 2
fi
home="${MIYU_MODEL_HOME:-$(dirname "$project_dir")/miyu-model-training}"
root="${MIYU_PREVIEW_ROOT:-$home/round2-20261231}"
if [[ ! -x "$home/.venv/bin/python" || ! -f "$root/sha256.json" ]]; then
    echo '缺少本机实验环境或第二轮清单。请按 training/README.md 指定实验目录。' >&2
    exit 1
fi
port="${MIYU_HTTPS_PORT:-8443}"
if [[ ! "$port" =~ ^[1-9][0-9]{0,4}$ ]] || (( port > 65535 || port == 8089 )); then
    echo '请指定与本机试用端口 8089 不同的有效工作台端口。' >&2
    exit 2
fi
if [[ "${MIYU_QWEN_ENABLED:-false}" != false ]]; then
    echo '正式建议与研究试用不能同时打开，请先关闭正式千问建议。' >&2
    exit 2
fi
# 不能直接复用已运行的普通工作台，否则浏览器会看到上一轮的开关和凭据路径。
for check_port in "$port" 8089; do
    if /usr/sbin/lsof -nP -iTCP:"$check_port" -sTCP:LISTEN >/dev/null 2>&1; then
        echo "端口 $check_port 已被使用。请查看已运行的工作台，切换模式前先在原窗口停止。" >&2
        exit 1
    fi
done
echo '正在核对第二轮实验记录并加载本机千问…'
exec "$home/.venv/bin/python" -EBs "$project_dir/training/preview.py" --home "$home" --root "$root" "$@"
