# 密屿 · 企业安全文件管理系统

毕业设计《基于 Spring Boot 的企业安全文件管理系统的设计与实现》。专业为网络空间安全。

| 内容 | 入口 |
| --- | --- |
| 系统业务规则、学校方向二对照、Figma 待对齐项 | [密屿业务规格](docs/business-analysis.md) |
| 项目开发约定、阶段验收与当前进度 | [AGENTS.md](AGENTS.md) · [开发流程](docs/development-workflow.md) |
| Spring Boot 后端入口和构建配置 | [后端入口](backend/src/main/java/com/miyu/backend/MiyuApplication.java) · [Maven 配置](backend/pom.xml) |
| Vue 前端入口与角色路由 | [前端入口](frontend/src/main.ts) · [角色路由](frontend/src/router.ts) |
| 可交互浏览器原型 | [当前原型](prototype/index.html) |
| 接口操作、字段和状态约定 | [接口文档](docs/api-contract.md) · [OpenAPI](docs/openapi.yaml) |
| 合成数据用例、记录方法和安全测评模板 | [本地验收](docs/security-acceptance.md) |
| 答辩版独立启动、角色演示、复验与清理 | [答辩演示](docs/defense-demo.md) |
| 第一版工作区快照 | [v0.1.0 的文档与原型](versions/v0.1.0/README.md) |
| Figma 源设计 | 密屿设计稿（私人链接不随源码提供） |

## 在 Mac 上启动后端

安装 JDK 21 和 Maven 后，从项目根目录执行 [一键启动脚本](start.sh)。脚本选择 JDK 21，运行 Maven 测试和打包，成功后在当前终端启动后端。首次构建可能需要下载依赖。

```sh
./start.sh
```

在另一个终端检查启动结果。服务默认只监听 `127.0.0.1:8080`，健康端点返回 HTTP `200` 和 `{"status":"UP"}`。在启动终端按 `Ctrl+C` 停止服务。

```sh
curl --fail --include http://127.0.0.1:8080/actuator/health
```

本机 HTTP 模式用于健康检查。业务 API 和正式工作台通过下方的 HTTPS 模式运行。

## 本机 HTTPS 业务验收

在项目根目录运行 `./start.sh https`。脚本准备独立 MySQL、项目 CA、合成账号和本地存储密钥，构建前端及后端，最后只在 `127.0.0.1:8443` 提供同源页面与 API。

```sh
./start.sh https
```

后端启动后，从另一终端执行本机验收命令。

```sh
curl --cacert backend/.local/https/ca.pem https://localhost:8443/actuator/health
python3 backend/local/https/verify.py
python3 backend/local/https/verify-share.py
python3 backend/local/https/verify-classification.py
./frontend/local/check-browser.sh
```

四个合成邮箱为 `owner@miyu.example`、`applicant@miyu.example`、`admin@miyu.example`、`auditor@miyu.example`。对应的随机密码保存在 `backend/.local/https/demo.env`。启动程序把口令哈希入库。请保留 `runtime.env`，其中的正文加密密钥用于读取已有文件。如需手动操作，运行 `./frontend/local/check-browser.sh --manual`，用仅导入项目 CA 的隔离 Firefox 打开 [密屿 HTTPS 工作台](https://localhost:8443/)。[浏览器验收复现命令](docs/security-acceptance.md#复现浏览器验收)

分享可从文件列表或详情发起。选择企业内具名收件人、动作和截止时间后，复制创建时一次显示的链接。收件人打开链接并登录，再领取访问权限。创建者在「我的分享」中可撤销单人邀请或整条分享。[指定收件人本机验收](docs/security-acceptance.md#指定企业收件人分享验收)

默认 HTTPS 模式保留固定场景模拟。若本机已装 Xcode，可以启用真实本机模型：

```sh
MIYU_LOCAL_CLASSIFIER=true ./start.sh https
```

首次启动使用现有 Create ML 和项目合成语料训练 `miyu-zh-v1`，产物位于 `backend/.local/classification/miyu-zh-v1/`。工作台中载入内置合成 TXT 后，点击「用本机模型分析」。普通文件继续手动定级。两种方式都要确认最终密级再上传。停止服务后可以删除这一版本目录，下一次启用时会重新训练。[本机模型与验收](docs/security-acceptance.md#上传分级本机模型验收)

## 在 Mac 上启用合成知识库

```sh
MIYU_KNOWLEDGE_DEMO=true ./start.sh https
```

用合成上传员工或申请员工登录，在「团队知识库」提问「报销需要哪些材料？」。示例只登记两份合成制度 TXT 的首版。能进入知识库仍需按每份文件当前的查看权取证。默认使用词法检索与短条目摘取。重启保留此前的权限与撤销记录。

启用本机简体中文语义检索时，可用现有的一键启动脚本运行隔离答辩实例。需要已有的 Mac Xcode SDK 和 Apple Natural Language 简体中文句向量。准备失败会回到词法检索。

```sh
MIYU_KNOWLEDGE_SEMANTIC=true ./start.sh defense
```

用合成上传员工提问「垫付费用后要准备什么凭证？」。句向量模型正常时，此问显示「本机语义检索 · 摘取式答复」。生成默认关闭。DeepSeek 已对获准的固定合成案例完成一次真实联调。复验命令和配置见 [本机语义检索与生成适配](docs/local-knowledge-retrieval.md)。

答辩入口也支持独立的「湖南工商大学知识库」。语料默认来自桌面 `hutb`，`MIYU_HUTB_CORPUS_ROOT` 可覆盖目录，`MIYU_HUTB_KNOWLEDGE=false` 可关闭此范围。校园问答仅在本机检索和摘取。参见 [桌面语料及交接](../hutb/README.md)。

| 后端配置 | 默认值 | 生效方式 |
| --- | --- | --- |
| `MIYU_MAX_FILE_BYTES` | `20000000` 字节（20 MB） | 设为整数字节数并重启。表单传输另预留 65,536 字节用于字段和边界 |
| `MIYU_ACCOUNT_QUOTA_BYTES` | `200000000` 字节（200 MB） | 设为整数字节数并重启。计入回收站和历史版本的保留正文长度 |

例如 `MIYU_MAX_FILE_BYTES=4096 MIYU_ACCOUNT_QUOTA_BYTES=7000 ./start.sh https` 可用小文件检查限制行为。前端从服务器读取这些值。PDF、TXT、PNG、JPEG 支持预览，PDF 逐页转换为 PNG。DOCX、XLSX、PPTX 和常规 ZIP 支持加密上传及获准后附件下载。容器检查用于识别格式，范围见验收说明。[后续文件类型待办](docs/business-analysis.md#72-后续文件类型待办)

## 在 Mac 上启动 MySQL 模式

需要运行中的本机 Docker Desktop 和 Compose。从项目根目录执行以下命令。脚本在 `backend/.local/mysql.env` 生成项目专用本机凭据，并在 `127.0.0.1:13306` 启动隔离的 MySQL 8.4 实例。数据库存放在项目的 `miyu-local_mysql-data` 数据卷。

```sh
./start.sh mysql
```

启动时 Flyway 用迁移账号应用版本化 SQL，Spring JDBC 用应用账号访问项目表。文件私有目录为 `backend/.local/files/`，位于公开静态目录之外。准备阶段也可以直接用 `./start.sh` 以默认模式单独验证健康端点。

DataGrip 可在密屿的 `127.0.0.1:13306/miyu` 数据源查看表和字段的中文备注。如果数据库资源管理器仍显示旧的表结构，右键这个数据源选择「诊断 → 强制刷新」。需要在名称旁常驻显示时，在资源管理器的眼睛图标下启用「节点详细信息 → 注释」。[DataGrip 数据库资源管理器](https://www.jetbrains.com/help/datagrip/database-explorer.html)

数据库运行时可以在另一个终端执行验收。测试使用合成夹具并清理测试记录与临时文件。

```sh
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
set -a
. ./backend/.local/mysql.env
set +a
unset MIYU_DB_ROOT_PASSWORD
MIYU_TEST_MYSQL=true mvn -B -ntp -f backend/pom.xml test
```

后端按 `Ctrl+C` 停止。停止隔离数据库并保留数据卷可执行：

```sh
docker compose --env-file backend/.local/mysql.env -f backend/local/mysql/compose.yaml stop
```

## 在 Mac 上启动前端

先用 `./start.sh` 启动后端，在另一个终端从项目根目录执行以下命令。Vite 所需 Node.js 版本见 [前端配置](frontend/package.json)。

```sh
npm --prefix frontend ci
npm --prefix frontend run dev
```

打开 [本机工作台](http://127.0.0.1:5173/)，可切换员工、审批、审计三个页面预览。页面上的「后端连通检查」通过同源代理请求 Spring Boot 的 `/actuator/health`，后端可用后可点「重新检查」。页面预览始终处于未登录状态。

```sh
npm --prefix frontend run typecheck
npm --prefix frontend run build
npm --prefix frontend run preview
```

构建预览地址为 [127.0.0.1:4173](http://127.0.0.1:4173/)。开发和预览服务均绑定本机回环，在相应终端按 `Ctrl+C` 停止。

## 打开原型

可直接打开 `prototype/index.html`。为使演示申请入口、剪贴板和本地记录使用一致的浏览器来源，推荐通过本地 HTTP 打开。

```sh
python3 -m http.server 8943 --bind 127.0.0.1 --directory prototype
```

访问 [http://127.0.0.1:8943/](http://127.0.0.1:8943/)。默认进入演示管理员的管理员工作台，点击侧栏底部账号可切换陈默、林悦、演示管理员和周宁。登录页演示密码为 `demo`。文件上传只登记模拟元数据，下载生成合成文本副本。

## 演示授权闭环

1. 陈默上传演示文件，指定林悦可申请。打开新文件详情，从「查看申请入口」复制地址。
2. 切换为林悦，在「权限管理 → 打开申请入口」粘贴地址。申请「查看及下载」，待审时再次点击申请可看到已有记录。
3. 演示管理员在「权限管理」审批。再切回林悦，在「我的申请」打开获批文件并下载。
4. 陈默从文件详情的「文件授权」撤销。林悦重新打开入口，看到撤销后的拒绝，历史审批仍显示已批准。也可以再次申请并由演示管理员选择 30 秒授权，验证到期后的拒绝。
5. 周宁从「审计日志」查看任一相关事件详情，点「查看该文件的事件」联查并导出。

原型使用浏览器内数据演示。真实登录、授权、文件传输与审计证据见 [本机 HTTPS 验收](docs/security-acceptance.md#首条-https-业务闭环验证)。
