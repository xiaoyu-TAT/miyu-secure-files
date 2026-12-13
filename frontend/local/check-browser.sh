#!/bin/bash
# 启动本机浏览器验收。默认走业务流程，--manual 留给人工操作，--boundaries 运行合成边界用例。
set -euo pipefail
cd "$(dirname -- "${BASH_SOURCE[0]}")/../.."
if [[ $# -gt 1 || ( $# -eq 1 && "$1" != '--manual' && "$1" != '--boundaries' ) ]]; then
    printf '用法：./frontend/local/check-browser.sh [--manual|--boundaries]\n' >&2
    exit 2
fi
# 后续挂载临时配置和本机 CA，只接受本地套接字，避免把路径交给远程 Docker 服务。
docker_endpoint="$(docker context inspect --format '{{ .Endpoints.docker.Host }}')"
if [[ "$docker_endpoint" != unix://* || "${DOCKER_HOST:-$docker_endpoint}" != unix://* ]]; then
    printf '浏览器验收需要本机 Docker context。\n' >&2
    exit 1
fi
# 验收依赖、浏览器及独立证书库共用临时目录。正常或失败退出时一并回收。
test_dir="$(mktemp -d /tmp/miyu-browser.XXXXXX)"
trap 'rm -rf -- "$test_dir"' EXIT
mkdir "$test_dir/profile"
cert_dir="${MIYU_HTTPS_DIRECTORY:-$PWD/backend/.local/https}"

# 用容器内的 NSS 工具创建独立 Firefox 证书数据库。不导入本机钥匙串或常用浏览器配置。
docker run --rm \
    --mount "type=bind,source=$test_dir/profile,target=/profile" \
    --mount "type=bind,source=$cert_dir/ca.pem,target=/project-ca.pem,readonly" \
    debian:bookworm-slim sh -ec '
        apt-get update -qq
        apt-get install -y -qq libnss3-tools >/dev/null
        certutil -N -d sql:/profile --empty-password
        certutil -A -d sql:/profile -n "Miyu Local Acceptance CA" -t "C,," -i /project-ca.pem
    '

# 仅在临时目录安装测试依赖，不改变前端应用的依赖清单。启动参数原样传给场景脚本。
npm --prefix "$test_dir" install --no-save --no-package-lock --no-audit --no-fund playwright@1.65.2
export PLAYWRIGHT_BROWSERS_PATH="$test_dir/browsers"
"$test_dir/node_modules/.bin/playwright" install firefox
MIYU_PLAYWRIGHT_DIR="$test_dir" MIYU_FIREFOX_PROFILE="$test_dir/profile" node frontend/local/verify-browser.mjs "$@"
