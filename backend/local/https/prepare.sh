#!/bin/bash
set -euo pipefail
cd "$(dirname -- "${BASH_SOURCE[0]}")/../../.."
umask 077
# 隔离验收已指定独立证书目录，单独运行准备脚本时沿用工作台选择。
if [[ -z "${MIYU_HTTPS_DIRECTORY:-}" ]]; then source ./backend/local/mysql/instance.sh; fi
directory="${MIYU_HTTPS_DIRECTORY:-$PWD/backend/.local/https}"
mkdir -p "$directory" "${MIYU_MULTIPART_DIRECTORY:-$PWD/backend/.local/parts}"

# 本地 CA 只用于项目验收。生成证书文件本身不会修改系统或浏览器的全局信任设置。
# 发现残缺证书时停止，避免一部分文件被新签发的密钥替换后无法互相验证。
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
        -CAserial "$directory/ca.srl" -CAcreateserial -days 180 -sha256 -extfile "$directory/server.ext" -out "$directory/server.pem" \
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

# 已有演示库升级时只补平台账号。独占同一文件，避免并发启动分别加载两个新口令。
perl -MFcntl=:flock -e '
    open my $envfile, "+<", $ARGV[0] or die "无法打开本机演示账号文件\n";
    flock($envfile, LOCK_EX) or die "无法锁定本机演示账号文件\n";
    while (<$envfile>) { exit 0 if /^MIYU_DEMO_SUPERADMIN=/; }
    my $password = qx(openssl rand -hex 16);
    die "无法生成平台账号口令\n" unless $? == 0 && $password =~ /^[0-9a-f]{32}\n$/;
    seek($envfile, 0, 2) or die "无法定位演示账号文件\n";
    print {$envfile} "MIYU_DEMO_SUPERADMIN=$password" or die "无法保存平台账号口令\n";
    close $envfile or die "无法写入演示账号文件\n";
' "$directory/demo.env"
