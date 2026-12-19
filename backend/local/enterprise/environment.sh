# 仅供根目录 start.sh 加载。企业示例与校园资料使用独立的浏览器主机、数据卷和制品。
# 从项目根目录解析固定路径。所有启动器共用相同的凭据生成规则，不把用户目录拼入制品。
enterprise_project="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.." && pwd -P)"
export MIYU_LOCAL_STATE_DIRECTORY="$enterprise_project/backend/.local/enterprise"
export MIYU_COMPOSE_PROJECT=miyu-enterprise
export MIYU_DB_PORT=15406
export MIYU_HTTPS_PORT=9443
export MIYU_HTTPS_ORIGIN=https://127.0.0.1:9443
export MIYU_HTTPS_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/https"
export MIYU_FILE_STORAGE_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/files"
export MIYU_MULTIPART_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/parts"
export MIYU_CLASSIFICATION_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/classification"
export MIYU_EMBEDDING_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/knowledge"
export MIYU_FRONTEND_DIRECTORY="$MIYU_LOCAL_STATE_DIRECTORY/frontend-dist"
export MIYU_CAMPUS_ACCOUNTS=false MIYU_ENTERPRISE_DEMO=true
# 企业演练沿用本机词法检索。不能从调用者终端继承联网生成和校园目录开关。
export MIYU_KNOWLEDGE_DEMO=true MIYU_HUTB_KNOWLEDGE=false MIYU_HUTB_AI=false
export MIYU_KNOWLEDGE_GENERATOR=OFF MIYU_KNOWLEDGE_SEMANTIC=false
export MIYU_LOCAL_CLASSIFIER="${MIYU_LOCAL_CLASSIFIER:-false}"
