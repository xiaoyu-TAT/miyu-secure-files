#!/bin/bash
set +x
set -euo pipefail
# 正式口令在构建完成后按选定实例重新读取。避免之前命令残留的账号和密钥进入准备进程。
unset MIYU_DB_ROOT_PASSWORD MIYU_DB_MIGRATION_PASSWORD MIYU_DB_APP_PASSWORD MIYU_FILE_STORAGE_KEY MIYU_SESSION_SIGNING_KEY
unset MIYU_DEMO_OWNER MIYU_DEMO_APPLICANT MIYU_DEMO_ADMIN MIYU_DEMO_AUDITOR MIYU_DEMO_SUPERADMIN DEEPSEEK_API_KEY SILICONFLOW_API_KEY DIFY_APP_KEY

# 项目工具只接受存储配置文件路径。禁止从终端把存储密钥及覆盖项传入 Maven、npm 或其他准备进程。
if [[ -n "${MIYU_STORAGE_PROVIDER+x}${MIYU_MINIO_ENDPOINT+x}${MIYU_MINIO_BUCKET+x}${MIYU_MINIO_ACCESS_KEY+x}${MIYU_MINIO_SECRET_KEY+x}" ||
      -n "${!MIYU_STORAGE_MINIO*}" ]]; then
    echo '请清除直接导出的存储配置。工作台只通过 MIYU_MINIO_ENV_FILE 选择对象存储。' >&2
    exit 2
fi
if [[ -n "${MIYU_MINIO_ENV_FILE+x}" ]]; then
    if [[ -z "$MIYU_MINIO_ENV_FILE" || ( "${1:-}" != https && "${1:-}" != gateway ) ]]; then
        echo 'MIYU_MINIO_ENV_FILE 仅供 https 或 gateway。enterprise 请只指定 MIYU_MINIO_HOME 目录。' >&2
        exit 2
    fi
    export -n MIYU_MINIO_ENV_FILE
fi

# 以脚本所在的目录作为项目根目录，确保从其他目录调用时也能找到后端和配置。
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
cd "$project_dir"

mode="${1:-}"
# 所有工作台共用一套配置。尽早拒绝旧启动参数，避免误连接到其他实例。
if [[ $# -gt 1 || ( -n "$mode" && "$mode" != mysql && "$mode" != https && "$mode" != gateway && "$mode" != enterprise ) ]]; then
    printf '用法：./start.sh [mysql|https|gateway|enterprise]\n' >&2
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
if [[ "$mode" == https || "$mode" == gateway || "$mode" == enterprise ]]; then tools+=(node npm perl python3); fi
if [[ "$mode" == gateway || "$mode" == enterprise ]]; then tools+=(nginx); fi
for tool in "${tools[@]}"; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        printf '启动失败：请按 README 安装 %s，并确认它可以在当前终端运行。\n' "$tool" >&2
        exit 1
    fi
done

# 内部双向 TLS 需要 OpenSSL 3。macOS 可能优先提供 LibreSSL，只调整当前脚本，不修改系统工具链。
if [[ ( "$mode" == gateway || "$mode" == enterprise ) && "$(openssl version)" != "OpenSSL 3."* ]]; then
    for directory in /opt/homebrew/opt/openssl@3/bin /usr/local/opt/openssl@3/bin; do
        if [[ -x "$directory/openssl" && "$("$directory/openssl" version)" == "OpenSSL 3."* ]]; then
            export PATH="$directory:$PATH"
            break
        fi
    done
    if [[ "$(openssl version)" != "OpenSSL 3."* ]]; then
        echo '请安装 OpenSSL 3，将其可执行目录加入当前终端 PATH 后重新启动网关。' >&2
        exit 1
    fi
fi

# 所有工作台先选择实例、核对可选的对象存储，再准备本机服务，不能从网关分叉建立第二套库。
case "$mode" in
    '') ;;
    enterprise)
        # 提前验证已选实例。前台协调器只看管本轮进程，实际建库、构建与启动仍由原 gateway 路径执行。
        source ./backend/local/mysql/instance.sh
        exec python3 -IB backend/local/enterprise_runtime.py
        ;;
    mysql|https|gateway)
        # 显式选择 MySQL 时才启动项目专用容器。管理员口令只供容器初始化，不传给 Java。
        # 显式调用 Bash，兼容从压缩包解压时未保留可执行位的辅助脚本。
        # 在当前 shell 选择整套配置，mysql/up.sh 子进程的变量不会传回 Java 启动器。
        source ./backend/local/mysql/instance.sh
        if [[ "$mode" != mysql ]]; then
            # 只把路径显式交给核对进程。私有配置有误时在启动数据库或构建之前停止。
            if [[ -n "${MIYU_MINIO_ENV_FILE+x}" ]]; then export MIYU_MINIO_ENV_FILE; fi
            python3 -IB backend/local/launch.py check "$mode"
            if [[ -n "${MIYU_MINIO_ENV_FILE+x}" ]]; then export -n MIYU_MINIO_ENV_FILE; fi
        fi
        /bin/bash ./backend/local/mysql/up.sh
        if [[ "$mode" != mysql ]]; then
            # 文件安全检测独立于应用和业务库。确认是项目专属回环网关后才启动工作台。
            python3 -IB backend/local/antivirus/runtime.py start
            /bin/bash ./backend/local/https/prepare.sh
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

# 准备和构建全部完成后，才在当前进程加载项目自身生成的运行配置。外部 app.env 始终由专用解析器读取。
if [[ -n "$mode" ]]; then
    set -a
    source "${MIYU_LOCAL_STATE_DIRECTORY:-backend/.local}/mysql.env"
    set +a
    unset MIYU_DB_ROOT_PASSWORD
    export SPRING_PROFILES_ACTIVE=mysql
    if [[ "$mode" != mysql ]]; then
        set -a
        source "${MIYU_HTTPS_DIRECTORY:-backend/.local/https}/runtime.env"
        source "${MIYU_HTTPS_DIRECTORY:-backend/.local/https}/demo.env"
        set +a
        export SPRING_PROFILES_ACTIVE=mysql,https MIYU_DEMO_ENABLED=true
        if [[ -n "${MIYU_MINIO_ENV_FILE+x}" ]]; then export MIYU_MINIO_ENV_FILE; fi
        # 直连最终由 Java 接管原进程，网关保持前台运行并在退出时依次回收 Nginx 和 Java。
        exec python3 -IB backend/local/launch.py run "$mode"
    fi
fi

printf '正在启动密屿后端，启动后可检查服务状态。\nhttp://127.0.0.1:8080/actuator/health\n'
exec /bin/bash backend/local/run-jar.sh "$project_dir/backend/target/miyu-backend-0.0.1-SNAPSHOT.jar"
