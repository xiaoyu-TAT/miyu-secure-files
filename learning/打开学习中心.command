#!/bin/zsh
# 只打开随教材提供的静态入口，不连接密屿服务。按脚本所在目录定位，兼容 Finder 双击。
set -eu
entry="${0:A:h}/website/index.html"
# 入口缺失时直接提示，避免把不存在的本地路径交给浏览器。
if [[ ! -f "$entry" ]]; then
    printf '%s\n' '缺少 website/index.html，请检查学习资料目录是否完整。' >&2
    exit 1
fi
exec /usr/bin/open "$entry"
