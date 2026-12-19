#!/bin/bash
# Finder 中的企业版入口。固定选择独立的企业配置，保留「启动密屿」原有的校园入口。
# 实例复用、数据库准备、证书检查及浏览器打开都交给同一启动器，避免两份逻辑分叉。
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
if (( $# > 1 )) || [[ $# == 1 && "${1:-}" != --no-open ]]; then
    printf '用法 %s [--no-open]\n' "${0##*/}" >&2
    exit 2
fi
exec /bin/bash "$project_dir/启动密屿.command" --enterprise "$@"
