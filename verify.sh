#!/bin/bash
# 仅为本次命令选择项目工具链。不要继承日常工作台的连接配置或修改全局设置。
set -eu
cd "$(dirname "$0")"
if [ "$(uname -s)" = Darwin ]; then
    if home="$(/usr/libexec/java_home -v 21 2>/dev/null)"; then
        export JAVA_HOME="$home"
        export PATH="$JAVA_HOME/bin:$PATH"
    fi
    for dir in /opt/homebrew/opt/openssl@3/bin /usr/local/opt/openssl@3/bin; do
        if [ -x "$dir/openssl" ]; then export PATH="$dir:$PATH"; break; fi
    done
fi
for python in python3.12 /opt/homebrew/opt/python@3.12/bin/python3.12 /usr/local/opt/python@3.12/bin/python3.12 python3; do
    if command -v "$python" >/dev/null && "$python" -IB -c 'import sys; sys.exit(sys.version_info < (3, 12))'; then
        exec "$python" -IB backend/local/verify.py "$@"
    fi
done
echo '{"status":"unavailable","reason":"python-3.12"}'
exit 2
