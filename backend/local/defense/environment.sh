# 供启动和验收脚本 source。这里只声明答辩实例的路径和回环端口，不读取口令。
defense_project="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.." && pwd -P)"
export MIYU_LOCAL_STATE_DIRECTORY="$defense_project/backend/.local/defense"
export MIYU_COMPOSE_PROJECT=miyu-defense
# 此独立实例保留合成邮箱登录，以兼容原有验收脚本。
export MIYU_CAMPUS_ACCOUNTS=false
# 数据库与 HTTPS 分用两个本机端口。检查脚本和服务端共用以下位置，避免混用日常实例的证书和文件。
export MIYU_DB_PORT=13406
export MIYU_HTTPS_PORT=18443
export MIYU_HTTPS_ORIGIN=https://localhost:18443
export MIYU_HTTPS_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/https"
export MIYU_MULTIPART_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/parts"
export MIYU_FILE_STORAGE_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/files"
export MIYU_CLASSIFICATION_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/classification"
export MIYU_FRONTEND_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/frontend-dist"
export MIYU_LOCAL_CLASSIFIER=true
export MIYU_KNOWLEDGE_DEMO=true
export MIYU_HUTB_KNOWLEDGE="${MIYU_HUTB_KNOWLEDGE:-true}"
