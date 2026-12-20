#!/bin/bash
set -euo pipefail

# 以脚本所在的目录作为项目根目录，确保从其他目录调用时也能找到后端和配置。
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
cd "$project_dir"

mode="${1:-}"
# 所有工作台共用一套配置。尽早拒绝旧启动参数，避免误连接到其他实例。
if [[ $# -gt 1 || ( -n "$mode" && "$mode" != mysql && "$mode" != https ) ]]; then
    printf '用法：./start.sh [mysql|https]\n' >&2
    exit 2
fi
umask 077

# Maven 和实际服务必须使用同一套 JDK 21。优先使用有效的 JAVA_HOME，
# 再查系统默认编译器。Ubuntu（含 WSL 2）允许同时安装多个 OpenJDK。
find_jdk21() {
    local candidate compiler version system_home=""
    if [[ "$(uname -s)" == Darwin ]]; then
        system_home="$(/usr/libexec/java_home -F -v 21 2>/dev/null || true)"
    elif compiler="$(command -v javac)" && compiler="$(readlink -f "$compiler")"; then
        # 解开 /usr/bin/javac 的多层符号链接，不能把 /usr 直接当成 JAVA_HOME。
        system_home="${compiler%/bin/javac}"
    fi
    for candidate in "${JAVA_HOME:-}" "$system_home" /usr/lib/jvm/java-21-openjdk-*; do
        [[ -n "$candidate" && -x "$candidate/bin/java" && -x "$candidate/bin/javac" ]] || continue
        version="$("$candidate/bin/javac" -version 2>/dev/null)" || continue
        if [[ "$version" == "javac 21" || "$version" == "javac 21."* ]]; then
            (cd -- "$candidate" && pwd -P)
            return
        fi
    done
    return 1
}
if ! jdk_home="$(find_jdk21)"; then
    printf '启动失败：请在当前系统安装 JDK 21，或将 JAVA_HOME 指向其安装目录。Windows 请在 WSL 2 内安装 Linux 版 JDK。\n' >&2
    exit 1
fi
export JAVA_HOME="$jdk_home"
export PATH="$JAVA_HOME/bin:$PATH"

# 先检查当前终端的工具，避免缺少构建依赖时已创建数据库和本机凭据。
tools=(mvn)
if [[ -n "$mode" ]]; then tools+=(docker openssl); fi
if [[ "$mode" == https ]]; then tools+=(node npm perl python3); fi
for tool in "${tools[@]}"; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        printf '启动失败：请按 README 安装 %s，并确认它可以在当前终端运行。\n' "$tool" >&2
        exit 1
    fi
done

# 先按模式准备依赖和运行配置，再执行构建，最后把本轮生成的 JAR 交给 run-jar.sh。
case "$mode" in
    '') ;;
    mysql|https)
        # 显式选择 MySQL 时才启动项目专用容器。管理员口令只供容器初始化，不传给 Java。
        # 显式调用 Bash，兼容从压缩包解压时未保留可执行位的辅助脚本。
        /bin/bash ./backend/local/mysql/up.sh
        set -a
        source "${MIYU_LOCAL_STATE_DIRECTORY:-backend/.local}/mysql.env"
        set +a
        unset MIYU_DB_ROOT_PASSWORD
        export SPRING_PROFILES_ACTIVE=mysql
        if [[ "$mode" != mysql ]]; then
            # 文件安全检测独立于应用和业务库。确认是项目专属回环网关后才启动工作台。
            python3 -IB backend/local/antivirus/runtime.py start
            /bin/bash ./backend/local/https/prepare.sh
            set -a
            source "${MIYU_HTTPS_DIRECTORY:-backend/.local/https}/runtime.env"
            source "${MIYU_HTTPS_DIRECTORY:-backend/.local/https}/demo.env"
            set +a
            export SPRING_PROFILES_ACTIVE=mysql,https MIYU_DEMO_ENABLED=true
            # 显式启用时才准备本机模型；缺少已有 SDK 或编译失败仍可使用手动分级。
            if [[ "${MIYU_LOCAL_CLASSIFIER:-false}" == true ]] && ! /bin/bash ./backend/local/classification/prepare.sh; then
                printf '本地分类器暂不可用，可继续使用手动分级。\n' >&2
            fi
            if [[ "${MIYU_KNOWLEDGE_SEMANTIC:-false}" == true ]] &&
                    ! /bin/bash ./backend/local/knowledge/prepare.sh; then
                export MIYU_KNOWLEDGE_SEMANTIC=false
                printf '本机句向量暂不可用，继续使用词法检索。\n' >&2
            fi
            npm --prefix frontend ci
            npm --prefix frontend run build
        fi
        ;;
esac

# package 会先执行启动测试。构建失败时立即退出，避免启动上次留下的 JAR。
printf '正在构建密屿后端并执行测试…\n'
mvn -B -ntp -f backend/pom.xml package

# 用 Java 进程接替脚本并保持前台运行，让 Ctrl+C 直接停止服务。
# 地址独占一行，方便直接点击或复制，避免把中文标点带进请求路径。
if [[ "$mode" == https ]]; then
    printf '正在启动密屿本机验收，启动后打开工作台：\nhttps://localhost:%s/\n' "${MIYU_HTTPS_PORT:-8443}"
else
    printf '正在启动密屿后端，启动后可检查服务状态：\nhttp://127.0.0.1:8080/actuator/health\n'
fi
# 交给独立启动器固定本进程的 JAR，第二次打包不会影响已启动实例。
exec /bin/bash backend/local/run-jar.sh "$project_dir/backend/target/miyu-backend-0.0.1-SNAPSHOT.jar"
