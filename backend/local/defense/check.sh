#!/bin/bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/environment.sh"
cd "$defense_project"
umask 077

# 根据参数选择手动浏览、接口或浏览器验收。自动验收的结果按轮次放在答辩实例目录。
case "${1:-}" in
    api|browser|manual) ;;
    *)
        printf '用法：bash backend/local/defense/check.sh [api|browser|manual]\n' >&2
        exit 2
        ;;
esac

if [[ ! -f "$MIYU_HTTPS_DIRECTORY/ca.pem" || ! -f "$MIYU_HTTPS_DIRECTORY/demo.env" ]]; then
    printf '答辩 HTTPS 状态未初始化，请先运行 ./start.sh defense。\n' >&2
    exit 1
fi
# 在执行任何业务请求前确认独立 CA 和回环端口，防止误跑到普通演示。
curl --noproxy '*' --fail --silent --show-error --cacert "$MIYU_HTTPS_DIRECTORY/ca.pem" \
    "$MIYU_HTTPS_ORIGIN/actuator/health"
printf '\n'
if [[ "$1" == manual ]]; then
    exec ./frontend/local/check-browser.sh --manual
fi

mkdir -p "$MIYU_LOCAL_STATE_DIRECTORY/evidence"
evidence="$(mktemp -d "$MIYU_LOCAL_STATE_DIRECTORY/evidence/$1.XXXXXX")"
printf '本轮证据目录\n%s\n' "$evidence"

if [[ "$1" == api ]]; then
    (
        python3 - <<'PY'
import os
import pathlib
import socket
import ssl

ca = pathlib.Path(os.environ['MIYU_HTTPS_DIRECTORY']) / 'ca.pem'
context = ssl.create_default_context(cafile=str(ca))
context.minimum_version = ssl.TLSVersion.TLSv1_3
with socket.create_connection(('127.0.0.1', int(os.environ['MIYU_HTTPS_PORT'])), timeout=5) as connection:
    with context.wrap_socket(connection, server_hostname='localhost') as secure:
        print('证书与 localhost 主机名验证通过', secure.version(), secure.cipher()[0])
PY
        python3 backend/local/https/verify.py
        python3 backend/local/https/verify-share.py
        python3 backend/local/https/verify-classification.py
        python3 backend/local/https/verify-local-classification.py
        python3 backend/local/https/verify-knowledge.py
    ) 2>&1 | tee "$evidence/results.log"
else
    MIYU_BROWSER_EVIDENCE_DIRECTORY="$evidence" ./frontend/local/check-browser.sh 2>&1 | tee "$evidence/results.log"
fi
