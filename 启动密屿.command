#!/bin/bash
# Finder 双击入口。复用 start.sh 的构建、数据库和密钥配置，服务就绪后才打开页面。
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
cd "$project_dir"
export PATH="${PATH:-/usr/bin:/bin}:/opt/homebrew/bin:/usr/local/bin:$HOME/.docker/bin:/Applications/Docker.app/Contents/Resources/bin:/usr/sbin"

# 单一工作台复用已有的本地证书、账号和数据库。
open_page=true
if [[ $# -gt 1 || ( $# -eq 1 && "$1" != --no-open ) ]]; then
    printf '用法 %s [--no-open]\n' "${0##*/}" >&2
    exit 2
fi
if [[ $# -eq 1 ]]; then open_page=false; fi
# 先选择实例，防止用其他工作台的证书做就绪检查或持有错误的启动锁。
source "$project_dir/backend/local/mysql/instance.sh"
# 已选定的企业库和显式指定的私有桶均走网关。存储缺失要报告给操作者，
# 不因本次桶目录暂时不可见便回到另一写入位置，或另建一套空演示库。
mode=https
if [[ "${MIYU_COMPOSE_PROJECT:-}" == miyu-enterprise || -n "${MIYU_MINIO_HOME+x}" ||
      "${MIYU_ENTERPRISE_AI:-false}" == true ]]; then
    mode=enterprise
elif [[ -e "$project_dir/backend/.local/enterprise" || -L "$project_dir/backend/.local/enterprise" ]]; then
    echo '找到了企业演示目录，但未能选中原库。请核对实例标记及配套备份。' >&2
    exit 1
fi
port="${MIYU_HTTPS_PORT:-8443}"
[[ "$port" =~ ^[1-9][0-9]{0,4}$ ]] && (( port <= 65535 )) || { echo 'HTTPS 端口须为 1 至 65535 的整数。' >&2; exit 2; }
url="https://localhost:$port/"
state_dir="${MIYU_LOCAL_STATE_DIRECTORY:-$project_dir/backend/.local}"
cert_dir="${MIYU_HTTPS_DIRECTORY:-$project_dir/backend/.local/https}"
[[ "$cert_dir" == /* ]] || cert_dir="$project_dir/$cert_dir"
ca_file="$cert_dir/ca.pem"

# 每次调用都重新探测服务，既用于复用已有实例，也用于判断新进程何时可打开。
ready() {
    # 用工作台自己的 CA 确认身份。端口开始监听时，数据库和应用仍可能在初始化。
    [[ -r "$ca_file" ]] && [[ "$(curl --disable --silent --fail --max-time 2 --noproxy '*' \
        --cacert "$ca_file" "${url}actuator/health")" == '{"status":"UP"}' ]]
}

# 无窗口启动也要完成就绪检查，便于在终端验证同一条启动路径。
show_workspace() {
    printf '密屿工作台已就绪。\n%s\n' "$url"
    if [[ "$open_page" == true ]]; then
        /bin/bash "$project_dir/backend/local/open-workbench.sh" "$url" "$ca_file"
    fi
}

if ready; then
    show_workspace
    exit 0
fi

# macOS 的 Perl 提供 flock。让当前进程持有此文件描述符，启动失败或窗口退出时由系统释放锁。
umask 077
mkdir -p "$state_dir"
exec 9>>"$state_dir/start-$port.lock"
if ! /usr/bin/perl -MFcntl=:flock -e 'open(my $lock, ">&=9") or die $!; exit(flock($lock, LOCK_EX | LOCK_NB) ? 0 : 1)'; then
    printf '另一个密屿启动窗口正在运行。请查看该窗口的进度。\n%s\n' "$url"
    exit 0
fi
if ready; then show_workspace; exit 0; fi
if /usr/sbin/lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then
    printf '端口 %s 已有服务监听，尚未通过密屿健康检查。请查看原启动窗口，或用 lsof -nP -iTCP:%s -sTCP:LISTEN 确认占用进程。\n' "$port" "$port" >&2
    exit 1
fi

for tool in mvn node npm docker; do
    if ! command -v "$tool" >/dev/null; then
        printf '启动需要 %s。请按 README 的「快速开始」安装后重新双击。\n' "$tool" >&2
        exit 1
    fi
done
if ! docker compose version >/dev/null 2>&1; then
    echo '找不到 Docker Compose。请安装包含 Compose 的 Docker Desktop 后重新双击。' >&2
    exit 1
fi
endpoint="$(docker context inspect --format '{{ .Endpoints.docker.Host }}')"
if [[ "$endpoint" != unix://* || "${DOCKER_HOST:-$endpoint}" != unix://* ]]; then
    echo '请将 Docker 切换到本机 context 后重新双击。' >&2
    exit 1
fi
if ! docker info >/dev/null 2>&1; then
    echo '正在打开 Docker Desktop，等待本机数据库引擎就绪…'
    open -g -a Docker || { echo '无法打开 Docker Desktop。请安装并打开后重新双击。' >&2; exit 1; }
    deadline=$((SECONDS + 120))
    until docker info >/dev/null 2>&1; do
        if (( SECONDS >= deadline )); then
            echo 'Docker 引擎仍未就绪。请到 Docker Desktop 完成启动后重新双击。' >&2
            exit 1
        fi
        sleep 2
    done
fi

echo '正在启动密屿工作台。请保留此终端窗口，按 Control+C 可停止本次启动的服务。'
# start.sh 最终交给本轮协调器或 Java，沿用当前 PID。启动失败时后台检查随之退出。
launcher_pid=$$
(
    exec 9>&-
    while kill -0 "$launcher_pid" 2>/dev/null; do
        if ready; then show_workspace; exit; fi
        sleep 1
    done
) &
exec /bin/bash "$project_dir/start.sh" "$mode"
