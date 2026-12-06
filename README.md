# 密屿 · 企业安全文件管理系统

密屿帮助企业员工在受控范围内共享文件。员工可以上传文件、申请查看或下载权限，也可以把文件分享给指定同事。审批人决定授予哪些权限、授予多久，审计员可以从一次下载或拒绝事件追溯到对应文件、申请和授权记录。

## 业务流程

1. **上传与分级。** 所有者选择文件并确认密级，可以指定一名员工通过文件入口申请权限。服务端校验文件格式、单件大小和账号配额，将正文加密保存到私有目录。
2. **申请与审批。** 指定员工填写用途，申请查看或查看及下载。已有查看权的员工也可单独申请下载。审批人逐笔批准或填写驳回理由，由其他审批人处理其本人的申请。申请人可在“我的申请”查看进度、批复和授权截止时间。
3. **访问与撤权。** 预览和下载各自校验当前权限。批准时未指定期限的授权默认有效 7 天。某项授权到期或被撤销后，服务端根据剩余有效授权重新判断能否交付正文。
4. **审计追溯。** 审计员可按文件名、业务编号、日期和处理结果查找事件，再沿文件、申请或分享编号查看关联记录。

## 文件与协作功能

| 功能 | 可用操作 |
| --- | --- |
| 文件工作台 | 搜索和分页浏览当前账号可访问的文件。PDF 支持逐页预览，TXT、PNG、JPEG 支持在线查看。DOCX、XLSX、PPTX 和 ZIP 可在获得下载权限后获取原件。 |
| 指定收件人分享 | 选择企业内收件人、允许的动作和截止时间，可加口令和领取次数限制。创建者手动交付链接，收件人登录后领取。创建者可撤销一人的邀请或整条分享。文件直接授权单独管理。 |
| 文件密级建议 | 支持手动分级，也可用内置合成样例体验分级建议。采用建议后仍需上传者确认最终密级。 |
| 团队知识库 | 启用后，员工可就团队资料提问。检索按当前查看权筛选资料，答复附来源引用。可用资料不足时会提示更换关键词。 |

## 技术栈与架构

| 层次 | 实现 |
| --- | --- |
| Web 工作台 | Vue 3、TypeScript、Vue Router 和 Vite。HTTPS 工作台通过同源 `/api/v1` 访问业务接口。 |
| 业务服务 | Java 21、Spring Boot 4、Spring MVC 和 Spring JDBC。服务端校验登录会话、角色、文件授权与分享条件，Actuator 提供健康检查。 |
| 数据与存储 | MySQL 8.4 LTS / InnoDB 保存文件元数据、审批、授权和审计记录。Flyway 管理数据库迁移。文件正文使用 AES-GCM 加密，并在读取时校验完整性。 |
| 构建与验证 | Maven 构建后端，npm 构建前端，Docker Compose 启动本地数据库。接口测试和 Playwright / Firefox 流程覆盖成功、拒绝、到期和撤权场景。 |

[后端入口](backend/src/main/java/com/miyu/backend/MiyuApplication.java) · [前端入口](frontend/src/main.ts) · [数据库迁移](backend/src/main/resources/db/migration/) · [接口契约](docs/api-contract.md) · [OpenAPI](docs/openapi.yaml)

## 本机 HTTPS 工作台

macOS 启动环境需要 JDK 21、Maven、Node.js 20.19+（20.x）或 22.12+、npm、OpenSSL，以及已运行的 Docker Desktop 和 Docker Compose。从仓库根目录启动工作台。

```sh
./start.sh https
```

脚本启动 MySQL，准备本地证书和测试账号，构建前后端并监听回环地址。默认单个文件上限为 20 MB，账号配额为 200 MB，可通过 `MIYU_MAX_FILE_BYTES` 和 `MIYU_ACCOUNT_QUOTA_BYTES` 按字节调整。服务就绪后，另开终端检查健康状态并打开独立的 Firefox 验证窗口。

```sh
curl --fail --cacert backend/.local/https/ca.pem https://localhost:8443/actuator/health
./frontend/local/check-browser.sh --manual
```

工作台地址为 [https://localhost:8443/](https://localhost:8443/)。本地测试账号分别为 `owner@miyu.example`、`applicant@miyu.example`、`admin@miyu.example` 和 `auditor@miyu.example`，对应上传、申请、审批和审计。随机密码保存在本机生成的 `backend/.local/https/demo.env`。`backend/.local/` 存放运行凭据、证书和私有文件。保留其中的运行密钥才能继续读取已有文件。

如需体验团队资料问答，在启动前设置 `MIYU_KNOWLEDGE_DEMO=true`。接口与浏览器的复验步骤见[本地验收记录](docs/security-acceptance.md)。

## 开发与测试

### 在 Mac 上启动后端

`./start.sh` 运行后端测试、打包并在 `127.0.0.1:8080` 提供 HTTP 健康端点 `/actuator/health`。带登录的业务工作台使用上面的 HTTPS 启动方式。

### 在 Mac 上启动前端

先启动 HTTP 后端，再运行以下命令。Vite 开发服务在 `127.0.0.1:5173` 提供未登录的角色页面预览和后端连通检查。

```sh
npm --prefix frontend ci
npm --prefix frontend run dev
```

使用 `npm --prefix frontend run build` 执行类型检查并构建前端资源。

### 在 Mac 上启动 MySQL 模式

`./start.sh mysql` 启动本地 MySQL 容器并应用迁移。数据库运行后，在另一个终端加载本地连接配置，可以显式执行数据库集成测试。

```sh
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
set -a
. ./backend/.local/mysql.env
set +a
unset MIYU_DB_ROOT_PASSWORD
MIYU_TEST_MYSQL=true mvn -B -ntp -f backend/pom.xml test
```

在启动终端按 `Ctrl+C` 停止应用。需要同时停止本地数据库并保留数据卷时，使用以下命令。

```sh
docker compose --project-name miyu-local --env-file backend/.local/mysql.env -f backend/local/mysql/compose.yaml stop
```
