# Finder、命令行及 MySQL 准备脚本共用同一选择。此文件只供 source，
# 私有目录下的标记只判断是否存在，不加载任何自定义脚本或凭据。
miyu_select_instance() {
    local root marker state item
    root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.." && pwd -P)"
    marker="$root/backend/.local/enterprise.primary"
    state="$root/backend/.local/enterprise"

    # 测试会在退出时删除自己的卷。独立项目和独立状态目录必须成对传入，
    # 绝不能把临时项目名与保留库的凭据、挂载点组合起来。
    if [[ -n "${MIYU_COMPOSE_PROJECT:-}" && "$MIYU_COMPOSE_PROJECT" != miyu-enterprise &&
          -n "${MIYU_LOCAL_STATE_DIRECTORY:-}" && "$MIYU_LOCAL_STATE_DIRECTORY" != "$state" ]]; then
        return 0
    fi
    if [[ ! -e "$marker" && ! -L "$marker" ]]; then return 0; fi
    if [[ ! -f "$marker" || -L "$marker" || -L "$root/backend/.local" ||
          ! -d "$state" || -L "$state" || -L "$state/https" ||
          "${MIYU_COMPOSE_PROJECT:-miyu-enterprise}" != miyu-enterprise ||
          "${MIYU_LOCAL_STATE_DIRECTORY:-$state}" != "$state" ||
          "${MIYU_DB_PORT:-15406}" != 15406 ]]; then
        echo '已选企业库与本次配置冲突，请核对本机实例。' >&2
        return 1
    fi
    # 既有实例缺文件时必须停止，不能由首次启动逻辑另配密钥或创建空目录。
    for item in mysql.env https/runtime.env https/demo.env https/ca.pem https/server.pem https/server.key; do
        if [[ ! -f "$state/$item" || ! -s "$state/$item" || -L "$state/$item" ]]; then
            echo '原企业库的证书或凭据不完整，请从同一批备份恢复。' >&2
            return 1
        fi
    done
    if [[ ! -d "$state/files" || -L "$state/files" || -L "$state/parts" || -L "$state/runtime" ]]; then
        echo '原企业库的文件目录不完整，请核对私有存储。' >&2
        return 1
    fi

    # 所有业务路径均由同一个根目录派生。沿用新版前端和检测服务，保留企业角色名。
    export MIYU_COMPOSE_PROJECT=miyu-enterprise MIYU_DB_PORT=15406
    export MIYU_LOCAL_STATE_DIRECTORY="$state" MIYU_HTTPS_DIRECTORY="$state/https"
    export MIYU_FILE_STORAGE_DIRECTORY="$state/files" MIYU_MULTIPART_DIRECTORY="$state/parts"
    export MIYU_SEED_DEMO_ACCOUNTS=false MIYU_HUTB_KNOWLEDGE=false MIYU_HUTB_AI=false
    unset SPRING_APPLICATION_JSON SPRING_CONFIG_LOCATION SPRING_CONFIG_ADDITIONAL_LOCATION
    unset SPRING_DATASOURCE_URL SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD
    unset SPRING_FLYWAY_URL SPRING_FLYWAY_USER SPRING_FLYWAY_PASSWORD MIYU_TEST_MYSQL
}
miyu_select_instance
