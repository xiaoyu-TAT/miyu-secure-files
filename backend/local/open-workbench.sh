#!/bin/bash
# 入口已用项目 CA 确认服务就绪。这里选择能验证该证书的浏览器，并将登录状态留在本机。
set -euo pipefail
umask 077
url="${1:?需要本机 HTTPS 工作台地址}"
ca="${2:?需要项目 CA 的绝对路径}"
[[ "$url" =~ ^https://(localhost:[0-9]+|127\.0\.0\.1:9443)/$ && "$ca" == /* && -f "$ca" ]] || {
    printf '请通过项目根目录的「启动密屿.command」打开工作台。\n' >&2
    exit 1
}
trap 'printf "浏览器未能打开。工作台地址为 %s，可再次双击启动脚本重试。\n" "$url" >&2' ERR

# 使用 macOS 自带的客户端检查默认信任；已信任时使用用户习惯的浏览器。
if /usr/bin/curl -qfsS --noproxy '*' --max-time 4 "${url}actuator/health" >/dev/null 2>&1; then
    open "$url"
    exit 0
fi

# 优先使用已安装的 Firefox，其次使用项目验收同款浏览器的本机缓存。
browser_cache="${PLAYWRIGHT_BROWSERS_PATH:-$HOME/Library/Caches/ms-playwright}"
# 向调用者返回可用的浏览器路径。找不到时由外层分支安装项目指定版本后重试。
find_firefox() {
    local candidate cached=''
    for candidate in /Applications/Firefox.app "$HOME/Applications/Firefox.app"; do
        if [[ -x "$candidate/Contents/MacOS/firefox" ]]; then printf '%s\n' "$candidate"; return 0; fi
    done
    for candidate in "$browser_cache"/firefox-*/firefox/Nightly.app; do
        if [[ -x "$candidate/Contents/MacOS/firefox" ]]; then cached="$candidate"; fi
    done
    [[ -n "$cached" ]] || return 1
    printf '%s\n' "$cached"
}
if ! firefox_app="$(find_firefox)"; then
    printf '首次打开工作台，正在下载项目浏览器…\n'
    PLAYWRIGHT_BROWSERS_PATH="$browser_cache" npm exec --yes --prefer-offline --package=playwright@1.65.2 -- playwright install firefox
    firefox_app="$(find_firefox)"
fi

# 指纹不同的工作台使用不同配置。锁只保护首次导入及打开窗口，退出后由系统释放。
fingerprint="$(shasum -a 256 < "$ca" | cut -d' ' -f1)"
profile="${ca%/*}/workbench-browser/$fingerprint"
mkdir -p "$profile"
exec 8>"$profile/start.lock"
perl -MFcntl=:flock -e 'flock(STDIN, LOCK_EX) or die "无法锁定工作台浏览器配置\n"' <&8

if [[ ! -f "$profile/ca-ready" ]]; then
    printf '正在为工作台浏览器载入本项目的证书…\n'
    if command -v certutil >/dev/null; then
        [[ -f "$profile/cert9.db" ]] || certutil -N -d "sql:$profile" --empty-password
        certutil -A -d "sql:$profile" -n 'Miyu Workspace CA' -t 'C,,' -i "$ca"
    else
        # 与本项目浏览器验收沿用同一 NSS 工具。在本机临时容器中只挂载该配置和公开证书。
        endpoint="$(docker context inspect --format '{{ .Endpoints.docker.Host }}')"
        if [[ "$endpoint" != unix://* || "${DOCKER_HOST:-$endpoint}" != unix://* ]]; then
            printf '请在 Docker Desktop 切回本机连接，然后再次双击启动脚本。\n' >&2
            exit 1
        fi
        docker run --rm -v "$profile:/profile" -v "$ca:/ca.pem:ro" debian:bookworm-slim sh -ec '
            apt-get -o Acquire::Retries=1 -o Acquire::http::Timeout=15 update -qq
            apt-get -o Acquire::Retries=1 -o Acquire::http::Timeout=15 install -y -qq libnss3-tools >/dev/null
            test -f /profile/cert9.db || certutil -N -d sql:/profile --empty-password
            certutil -A -d sql:/profile -n "Miyu Workspace CA" -t "C,," -i /ca.pem
        '
    fi
    touch "$profile/ca-ready"
fi

# Firefox 的配置锁标识已打开的独立窗口。再次双击时激活现有窗口，保留当前登录和页面。
if /usr/sbin/lsof -t "$profile/.parentlock" >/dev/null 2>&1; then
    open -a "$firefox_app"
else
    open -n -a "$firefox_app" --args -no-remote -profile "$profile" "$url"
    # LaunchServices 返回时 Firefox 可能还在初始化。等配置锁出现，再让下一次双击复用它。
    for ((attempt=0; attempt<40; attempt++)); do
        /usr/sbin/lsof -t "$profile/.parentlock" >/dev/null 2>&1 && break
        sleep .2
    done
fi
