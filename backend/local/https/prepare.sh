#!/bin/bash
set -euo pipefail
cd "$(dirname -- "${BASH_SOURCE[0]}")/../../.."
umask 077
directory="${MIYU_HTTPS_DIRECTORY:-$PWD/backend/.local/https}"
mkdir -p "$directory" "${MIYU_MULTIPART_DIRECTORY:-$PWD/backend/.local/parts}"

# 本地 CA 只用于项目验收。生成证书文件本身不会修改系统或浏览器的全局信任设置。
if [[ ! -f "$directory/server.pem" ]]; then
    if [[ -f "$directory/ca.pem" || -f "$directory/server.key" ]]; then
        printf 'HTTPS 证书初始化不完整，请检查原证书和密钥：%s\n' "$directory" >&2
        exit 1
    fi
    openssl req -x509 -newkey rsa:3072 -nodes -days 365 -sha256 -subj '/CN=Miyu Local Acceptance CA' \
        -addext 'basicConstraints=critical,CA:TRUE,pathlen:0' -addext 'keyUsage=critical,keyCertSign,cRLSign' \
        -keyout "$directory/ca.key" -out "$directory/ca.pem" >"$directory/cert-generation.log" 2>&1
    openssl req -new -newkey rsa:3072 -nodes -subj '/CN=localhost' -keyout "$directory/server.key" \
        -out "$directory/server.csr" >>"$directory/cert-generation.log" 2>&1
    printf '%s\n' 'basicConstraints=critical,CA:FALSE' 'keyUsage=critical,digitalSignature,keyEncipherment' \
        'extendedKeyUsage=serverAuth' 'subjectAltName=DNS:localhost,IP:127.0.0.1' >"$directory/server.ext"
    openssl x509 -req -in "$directory/server.csr" -CA "$directory/ca.pem" -CAkey "$directory/ca.key" \
        -CAcreateserial -days 180 -sha256 -extfile "$directory/server.ext" -out "$directory/server.pem" \
        >>"$directory/cert-generation.log" 2>&1
fi
openssl verify -CAfile "$directory/ca.pem" "$directory/server.pem"

# 凭证只通过忽略的本地文件供启动命令加载。一旦建成，重启复用原密钥以保留已登记文件。
if [[ ! -f "$directory/runtime.env" ]]; then
    signing_key="$(openssl rand -base64 32)"
    file_key="$(openssl rand -base64 32)"
    (set -o noclobber; printf 'MIYU_SESSION_SIGNING_KEY=%s\nMIYU_FILE_STORAGE_KEY=%s\n' \
        "$signing_key" "$file_key" >"$directory/runtime.env")
fi

if [[ ! -f "$directory/demo.env" ]]; then
    owner="$(openssl rand -hex 16)"
    applicant="$(openssl rand -hex 16)"
    admin="$(openssl rand -hex 16)"
    auditor="$(openssl rand -hex 16)"
    (set -o noclobber; printf 'MIYU_DEMO_OWNER=%s\nMIYU_DEMO_APPLICANT=%s\nMIYU_DEMO_ADMIN=%s\nMIYU_DEMO_AUDITOR=%s\n' \
        "$owner" "$applicant" "$admin" "$auditor" >"$directory/demo.env")
fi
