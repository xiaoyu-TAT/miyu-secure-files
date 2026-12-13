#!/bin/bash
set -euo pipefail

# 由 MySQL 官方入口在首次初始化时运行。项目专属管理员仅通过容器内 socket 完成初始化。
# 只接受启动脚本生成的十六进制口令，使环境值能安全作为下面的 SQL 字符串字面量。
if [[ ! "$MIYU_DB_MIGRATION_PASSWORD" =~ ^[0-9a-f]{64}$ || ! "$MIYU_DB_APP_PASSWORD" =~ ^[0-9a-f]{64}$ ]]; then
    printf '密屿数据库口令格式无效，请使用项目启动脚本生成本机环境文件。\n' >&2
    exit 1
fi

# 先建两个职责独立的账号。业务表建成后，迁移回调再按表授予应用所需权限。
MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket --user=root <<SQL
CREATE USER IF NOT EXISTS 'miyu_migration'@'%' IDENTIFIED BY '${MIYU_DB_MIGRATION_PASSWORD}' REQUIRE SSL;
CREATE USER IF NOT EXISTS 'miyu_app'@'%' IDENTIFIED BY '${MIYU_DB_APP_PASSWORD}' REQUIRE SSL;

-- 迁移账号的权限限于密屿库，GRANT OPTION 供 Flyway 在表建立后授予应用账号表级权限。
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES ON miyu.* TO 'miyu_migration'@'%' WITH GRANT OPTION;
SQL
