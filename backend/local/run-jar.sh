#!/bin/bash
# 供项目启动脚本和本地验收使用。传入已构建的 JAR，按当前进程隔离运行制品。
# Spring Boot 延迟加载 multipart 等类，Maven 下次重打包时不能覆盖 JVM 所读的归档。
set -euo pipefail
umask 077
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)"
runtime_dir="${MIYU_LOCAL_STATE_DIRECTORY:-$project_dir/backend/.local}/runtime"
mkdir -p -m 700 "$runtime_dir"

# exec 使 Java 沿用脚本 PID。只回收本启动器生成且对应进程已退出的副本和中断暂存，
# 并发启动的另一个脚本和仍在运行的 JVM 都保留自己的归档。
for old in "$runtime_dir"/miyu-*.jar "$runtime_dir"/.miyu-*.tmp; do
    [[ -f "$old" ]] || continue
    name="${old##*/}"
    if [[ "$name" =~ ^miyu-([1-9][0-9]*)\.jar$ || "$name" =~ ^\.miyu-([1-9][0-9]*)\.tmp$ ]]; then
        owner_pid="${BASH_REMATCH[1]}"
        if [[ "$owner_pid" == "$$" ]] || ! kill -0 "$owner_pid" 2>/dev/null; then
            rm -f -- "$old"
        fi
    fi
done

# 先在同一目录完整复制并设置只读权限，再改名发布，防止加载未复制完的归档。
runtime_copy="$runtime_dir/.miyu-$$.tmp"
runtime_jar="$runtime_dir/miyu-$$.jar"
trap 'rm -f -- "$runtime_copy"' EXIT
cp -- "${1:?需要已构建的 JAR 路径}" "$runtime_copy"
chmod 400 "$runtime_copy"
mv -- "$runtime_copy" "$runtime_jar"
trap - EXIT

# 只向实际 HTTPS 进程提供事件目录。校园与企业各自使用自己的私有状态，
# 不传给前面的 Maven 单元测试，也不开启包含原始请求路径的容器日志。
if [[ ",${SPRING_PROFILES_ACTIVE:-}," == *,https,* ]]; then
    export MIYU_HTTPS_EVENTS="${MIYU_LOCAL_STATE_DIRECTORY:-$project_dir/backend/.local}/api-events"
fi

# 保持前台运行与 Ctrl+C 行为；JDK 21 HTTP 客户端仅允许首次尝试并关闭调试日志。
exec "$JAVA_HOME/bin/java" "-Dmiyu.default-file-storage-directory=$project_dir/backend/.local/files" \
    -Djdk.httpclient.redirects.retrylimit=1 -Djdk.httpclient.disableRetryConnect=true \
    -Djdk.httpclient.HttpClient.log= -jar "$runtime_jar"
