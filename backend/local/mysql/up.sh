#!/bin/bash
set -euo pipefail

# 根据脚本位置解析路径，凭据仅写进 Git 忽略的本机目录，不随终端日志输出。
script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
source "$script_dir/instance.sh"
local_dir="${MIYU_LOCAL_STATE_DIRECTORY:-$script_dir/../../.local}"
credentials="$local_dir/mysql.env"
project="${MIYU_COMPOSE_PROJECT:-miyu-local}"

# 这个脚本只允许本机 Docker Unix socket，以免在远程 Docker context 上创建项目数据库。
docker_endpoint="$(docker context inspect --format '{{ .Endpoints.docker.Host }}')"
if [[ "$docker_endpoint" != unix://* || "${DOCKER_HOST:-$docker_endpoint}" != unix://* ]]; then
    printf '启动失败：请将 Docker 切到本机 context。\n' >&2
    exit 1
fi
# 先验证本机引擎可达，避免把连不上 Docker 误判为卷不存在而创建不匹配的口令。
if ! docker compose version >/dev/null 2>&1 || ! docker info >/dev/null 2>&1; then
    printf '启动失败：请确认 Docker 引擎和 Compose 可用。Windows 请在 Docker Desktop 启用当前发行版的 WSL 集成。\n' >&2
    exit 1
fi

# 企业演示只复用已有卷。Docker 连接失败或卷丢失时拒绝按新库执行初始化。
if [[ "$project" == miyu-enterprise ]]; then
    labels='{{index .Labels "com.docker.compose.project"}}:{{index .Labels "com.docker.compose.volume"}}'
    if [[ "$(docker volume inspect --format "$labels" "${project}_mysql-data" 2>/dev/null)" != "miyu-enterprise:mysql-data" ]]; then
        echo '企业演示卷不可用，请先核对 Docker 及原库备份。' >&2
        exit 1
    fi
fi

umask 077
mkdir -p "$local_dir/files"
# 数据库卷和本机凭据必须配套。创建新环境时一次生成三套口令，重启复用原文件。
if [[ ! -f "$credentials" ]]; then
    # 已有卷缺少配套凭据时保留现场，避免把旧卷当作空实例。
    if docker volume inspect "${project}_mysql-data" >/dev/null 2>&1; then
        printf '数据库卷已存在，但配套凭据文件缺失。请恢复原凭据后重试。\n' >&2
        exit 1
    fi
    root_password="$(openssl rand -hex 32)"
    migration_password="$(openssl rand -hex 32)"
    app_password="$(openssl rand -hex 32)"
    # 禁止覆盖已有文件，防止重新生成的口令与数据卷里的账号不一致。
    (
        set -o noclobber
        printf 'MIYU_DB_ROOT_PASSWORD=%s\nMIYU_DB_MIGRATION_PASSWORD=%s\nMIYU_DB_APP_PASSWORD=%s\n' \
            "$root_password" "$migration_password" "$app_password" > "$credentials"
    )
fi

# 沿用与数据卷配套的环境文件，避免从调用终端继承旧的项目口令。
unset MIYU_DB_ROOT_PASSWORD MIYU_DB_MIGRATION_PASSWORD MIYU_DB_APP_PASSWORD
docker compose --project-name "$project" --env-file "$credentials" -f "$script_dir/compose.yaml" up -d --wait --wait-timeout 90
