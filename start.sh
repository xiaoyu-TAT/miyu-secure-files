#!/bin/bash
set -euo pipefail

# 以脚本所在的目录作为项目根目录，确保从其他目录调用时也能找到后端和配置。
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
cd "$project_dir"

mode="${1:-}"
if [[ "$mode" == enterprise ]]; then
    source backend/local/enterprise/environment.sh
    # 独立工作台仅使用本实例的抢占检查、配置和原件，不跟随指向旧环境的链接。
    umask 077
    if /usr/sbin/lsof -nP -iTCP:"$MIYU_HTTPS_PORT" -sTCP:LISTEN >/dev/null 2>&1; then
        printf '企业工作台端口 %s 已被占用，未修改当前实例。\n' "$MIYU_HTTPS_PORT" >&2
        exit 1
    fi
    for path in "$project_dir/backend/.local" "$MIYU_LOCAL_STATE_DIRECTORY" "$MIYU_LOCAL_STATE_DIRECTORY/mysql.env" \
        "$MIYU_HTTPS_DIRECTORY" "$MIYU_HTTPS_DIRECTORY/runtime.env" "$MIYU_HTTPS_DIRECTORY/demo.env" \
        "$MIYU_MULTIPART_DIRECTORY" "$MIYU_FILE_STORAGE_DIRECTORY" \
        "$MIYU_CLASSIFICATION_DIRECTORY" "$MIYU_EMBEDDING_DIRECTORY" "$MIYU_FRONTEND_DIRECTORY"; do
        if [[ -L "$path" ]]; then
            printf '企业示例目录或状态文件不能通过符号链接复用，请检查 %s。\n' "$path" >&2
            exit 1
        fi
    done
else
    export MIYU_ENTERPRISE_DEMO=false
fi

# Mac 上的 java 和 Maven 可能分别使用不同版本。统一选用 JDK 21 构建和运行。
if ! jdk_home="$(/usr/libexec/java_home -F -v 21 2>/dev/null)"; then
    printf '启动失败：请先安装 JDK 21，并确认 /usr/libexec/java_home -v 21 可以找到它。\n' >&2
    exit 1
fi
export JAVA_HOME="$jdk_home"
export PATH="$JAVA_HOME/bin:$PATH"

if ! command -v mvn >/dev/null 2>&1; then
    printf '启动失败：请先安装 Maven，并确认 mvn 可以在当前终端运行。\n' >&2
    exit 1
fi

# 先按模式准备依赖和运行配置，再执行构建，最后把本轮生成的 JAR 交给 run-jar.sh。
case "$mode" in
    '') ;;
    mysql|https|enterprise)
        # 显式选择 MySQL 时才启动项目专用容器。管理员口令只供容器初始化，不传给 Java。
        ./backend/local/mysql/up.sh
        set -a
        source "${MIYU_LOCAL_STATE_DIRECTORY:-backend/.local}/mysql.env"
        set +a
        unset MIYU_DB_ROOT_PASSWORD
        export SPRING_PROFILES_ACTIVE=mysql
        if [[ "$mode" == enterprise ]]; then
            # 防止调用者终端继承的 Spring 连接配置覆盖企业示例数据库。
            unset SPRING_APPLICATION_JSON SPRING_CONFIG_LOCATION SPRING_CONFIG_ADDITIONAL_LOCATION
            export SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:$MIYU_DB_PORT/miyu?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
            export SPRING_DATASOURCE_USERNAME=miyu_app SPRING_DATASOURCE_PASSWORD="$MIYU_DB_APP_PASSWORD"
            export SPRING_FLYWAY_URL="$SPRING_DATASOURCE_URL" SPRING_FLYWAY_USER=miyu_migration
            export SPRING_FLYWAY_PASSWORD="$MIYU_DB_MIGRATION_PASSWORD"
            export MIYU_STORAGE_DIRECTORY="$MIYU_FILE_STORAGE_DIRECTORY"
            export MIYU_HTTPS_PARTS="$MIYU_MULTIPART_DIRECTORY"
            export MIYU_HTTPS_FRONTEND="$MIYU_FRONTEND_DIRECTORY"
        fi
        if [[ "$mode" != mysql ]]; then
            ./backend/local/https/prepare.sh
            set -a
            source "${MIYU_HTTPS_DIRECTORY:-backend/.local/https}/runtime.env"
            source "${MIYU_HTTPS_DIRECTORY:-backend/.local/https}/demo.env"
            set +a
            export SPRING_PROFILES_ACTIVE=mysql,https MIYU_DEMO_ENABLED=true
            # 显式启用时才准备本机模型；缺少已有 SDK 或编译失败仍可使用手动分级。
            if [[ "${MIYU_LOCAL_CLASSIFIER:-false}" == true ]] && ! /bin/bash ./backend/local/classification/prepare.sh; then
                printf '本地分类器暂不可用，可继续使用手动分级。\n' >&2
            fi
            if [[ "${MIYU_KNOWLEDGE_DEMO:-false}" == true && "${MIYU_KNOWLEDGE_SEMANTIC:-false}" == true ]] &&
                    ! /bin/bash ./backend/local/knowledge/prepare.sh; then
                export MIYU_KNOWLEDGE_SEMANTIC=false
                printf '本机句向量暂不可用，继续使用词法检索。\n' >&2
            fi
            npm --prefix frontend ci
            if [[ "$mode" == enterprise ]]; then
                npm --prefix frontend run build -- --outDir "$MIYU_FRONTEND_DIRECTORY" --emptyOutDir
            else
                npm --prefix frontend run build
            fi
        fi
        ;;
    *)
        printf '用法：./start.sh [mysql|https|enterprise]\n' >&2
        exit 2
        ;;
esac

# package 会先执行启动测试。构建失败时立即退出，避免启动上次留下的 JAR。
printf '正在构建密屿后端并执行测试…\n'
MIYU_ENTERPRISE_DEMO=false mvn -B -ntp -f backend/pom.xml package

if [[ "$mode" == enterprise ]]; then
    # 真正的 HTTPS 监听配置只给运行进程。Maven 框架测试仍使用自己的临时 HTTP 端口。
    export MIYU_ENTERPRISE_DEMO=true
    export SERVER_ADDRESS=127.0.0.1 SERVER_PORT="$MIYU_HTTPS_PORT"
    export SERVER_SSL_CERTIFICATE="file:$MIYU_HTTPS_DIRECTORY/server.pem"
    export SERVER_SSL_CERTIFICATE_PRIVATE_KEY="file:$MIYU_HTTPS_DIRECTORY/server.key"
fi

# 用 Java 进程接替脚本并保持前台运行，让 Ctrl+C 直接停止服务。
# 地址独占一行，方便直接点击或复制，避免把中文标点带进请求路径。
if [[ "$mode" == enterprise ]]; then
    printf '正在启动密屿企业工作台，启动后打开以下地址\n%s/\n' "$MIYU_HTTPS_ORIGIN"
elif [[ "$mode" == https ]]; then
    printf '正在启动密屿本机验收，启动后打开工作台：\nhttps://localhost:%s/\n' "${MIYU_HTTPS_PORT:-8443}"
else
    printf '正在启动密屿后端，启动后可检查服务状态：\nhttp://127.0.0.1:8080/actuator/health\n'
fi
# 交给独立启动器固定本进程的 JAR，第二次打包不会影响已启动实例。
exec /bin/bash backend/local/run-jar.sh "$project_dir/backend/target/miyu-backend-0.0.1-SNAPSHOT.jar"
