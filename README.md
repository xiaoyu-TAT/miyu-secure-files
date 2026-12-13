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

### 在 IDEA 中阅读后端

展开 [`backend/src/main/java/com/miyu/backend`](backend/src/main/java/com/miyu/backend/)。以员工提交文件访问申请为例，沿下面四个位置阅读。在服务接口的方法上使用 IDEA 的「转到实现」，即可进入实际执行规则的类。

| 阅读顺序 | 代码入口 | 要找的内容 |
| --- | --- | --- |
| 1. 控制器 | [AccessRequestController.submit](backend/src/main/java/com/miyu/backend/controller/AccessRequestController.java) | 前端传来哪些动作和用途，服务端从哪里取得身份 |
| 2. 业务接口 | [AccessRequestService.request](backend/src/main/java/com/miyu/backend/service/AccessRequestService.java) | 提交需要什么参数，成功返回什么编号 |
| 3. 业务实现 | [AccessRequestServiceImpl.request](backend/src/main/java/com/miyu/backend/service/impl/AccessRequestServiceImpl.java) | 谁能申请，怎样判断已有权限、重复申请和拒绝原因 |
| 4. 数据访问 | [AccessRequestRepository](backend/src/main/java/com/miyu/backend/repository/AccessRequestRepository.java) | `pending` 查待审记录，`insert` 写入新申请，`request` 按可见范围回读 |

提交后申请仍处于待审状态。继续读 [ApprovalServiceImpl.decide](backend/src/main/java/com/miyu/backend/service/impl/ApprovalServiceImpl.java) 可以看到授权何时生效。实际下载时，[FileAccessPolicy.checkRead](backend/src/main/java/com/miyu/backend/security/FileAccessPolicy.java) 会重新核验权限。

请求参数、数据库记录和返回对象分别放在 `pojo/dto`、`pojo/entity` 和 `pojo/vo`。文件存储与预览在 `storage`，分级、团队知识库及校园知识库分别在 `ai/classification`、`ai/knowledge` 和 `ai/campus`。完整索引见[后端类与方法速查](learning/05-后端基础与源码精读/类与方法速查.md)。

## 本机 HTTPS 工作台

**在 Mac 上双击项目根目录的 [启动密屿.command](./启动密屿.command)。** 脚本会在需要时打开 Docker Desktop，启动数据库与应用，等工作台就绪后打开登录页。工作台已经运行时，双击会直接打开页面。冷启动时请保留显示启动日志的终端窗口，按 `Control+C` 可停止本次启动的应用。

浏览器使用本机项目证书校验 HTTPS。系统信任项目 CA 时打开默认浏览器，其他情况使用只导入该 CA 的独立 Firefox 配置。首次准备可能需要联网下载 Firefox 或证书工具，后续双击会复用本机缓存。工作台地址为 [https://localhost:8443/](https://localhost:8443/)。

Mac 需要 JDK 21、Maven、Node.js 20.19+（20.x）或 22.12+、npm、OpenSSL，以及带 Compose 的 Docker Desktop。需要只启动服务时，在项目目录运行 `./启动密屿.command --no-open`。开发时也可以从项目根目录沿用原来的前台命令。

```sh
./start.sh https
```

脚本启动 MySQL，准备本地证书和测试账号，构建前后端并监听回环地址。默认单个文件上限为 20 MB，账号配额为 200 MB，可通过 `MIYU_MAX_FILE_BYTES` 和 `MIYU_ACCOUNT_QUOTA_BYTES` 按字节调整。服务就绪后，另开终端检查健康状态并打开独立的 Firefox 验证窗口。

```sh
curl --fail --cacert backend/.local/https/ca.pem https://localhost:8443/actuator/health
./frontend/local/check-browser.sh --manual
```

工作台地址为 [https://localhost:8443/](https://localhost:8443/)。密码登录时填写图中的四位字母和数字，点击图片可换一张，验证码有效期为两分钟。真实接口验收脚本和浏览器跨账号验收也需人工读图。当前演示账号凭据保存在本机生成的 `backend/.local/https/demo.env`。升级已有环境时，启动脚本会单独补齐平台管理员的凭据。

### 合成演示账号

| 登录账号 | 岗位 | 默认首页 | 常用操作 |
| --- | --- | --- | --- |
| `jw` | 教务资料员 | 文件工作台 | 按密级查找资料，区分本人上传和他人授权，管理分享 |
| `js` | 商科任课教师 | 我的申请 | 按状态跟进申请，核对驳回理由或授权有效期 |
| `sp` | 学院审批员 | 审批工作台 | 处理待审申请，查阅已批准和已驳回的记录 |
| `sj` | 校务审计员 | 审计概览 | 按日期和结果查看近七天趋势，追溯失败、拒绝和权限变更 |
| `gl` | 校园平台管理员 | 角色与权限 | 在权限矩阵对照各角色已保存的配置，编辑业务权限和菜单 |

直接输入两位账号即可登录，也可使用对应的合成邮箱，例如 `jw@hutb.example`。

上表以默认配置从工作台首页登录为例。侧栏按任务分组，超过 10 个入口时可以搜索菜单。快捷入口随所属主菜单一起启用和关闭。例如只启用审批菜单，仍可直接进入待审、已批准和已驳回列表。点击文件或申请分布图的图例可筛选下方列表，再点一次取消筛选。

演示脚本可以生成 12 个校园主题、36 个场景、144 份合成资料。可从「跨班选课容量核对」或「零售订单对账」开始，每个场景都配有 TXT 操作指引、PDF 研判案例、DOCX 交接底稿和带公式的 XLSX 核对台账。各账号可在自己的工作范围内查看、申请或处理资料。场景、数字及编号均为练习设定。

[场景原稿](backend/local/campus/scenarios.tsv)与[资料生成脚本](backend/local/campus/generate_materials.py)可用于复建。安装脚本列出的三个 Python 库后，运行 `python3 backend/local/campus/generate_materials.py 输出目录` 可生成全部材料和 SHA-256 清单。

`backend/.local/` 存放运行凭据、证书和私有文件。保留其中的运行密钥才能继续读取已有文件。日常工作台与 Maven 导入程序默认都使用项目下的 `backend/.local/files`。自定义存储目录时，在启动和导入环境中将 `MIYU_FILE_STORAGE_DIRECTORY` 指向同一个绝对路径。团队资料导入会从该目录逐份解密校验，重复导入也会检查已登记的原件。

团队知识库支持导入 144 份校园演练文件和 24 份企业协作资料。目录、示例问题和答案均使用当前账号有查看权的原件。校园公开知识库需另行准备已核验的资料清单。角色的可见菜单决定侧栏入口。校园阅读成员、管理权限和文件查看权分别控制进入后可做的操作。

重建知识库时，先准备原校园文件及生成清单。用 `python3 backend/local/knowledge/enterprise/generate.py 输出目录` 生成企业原件。加载目标校园工作台的本机数据库和存储配置后，将两份清单完整路径分别设为 `MIYU_CAMPUS_MANIFEST`、`MIYU_ENTERPRISE_MANIFEST`，执行 `mvn -f backend/pom.xml -Dtest=TeamKnowledgeImport test`。校园公开资料使用已核验清单及 `HutbCampusImport`。启用两类知识库时使用本机配置 `MIYU_KNOWLEDGE_DEMO=true` 和 `MIYU_HUTB_KNOWLEDGE=true`。复验记录见[本地验收](docs/security-acceptance.md)。

## 开发与测试

### 隔离安全验收与恢复演练

在项目根目录执行。需本机 Docker Desktop、Compose、JDK 21、Maven、Python 3.12 与 OpenSSL。先使用常规构建准备 Maven 本地依赖和项目 MySQL 8.4 镜像。验收在临时源码副本中离线运行 Maven，自行创建随机数据库项目、临时证书及合成数据，无须载入日常库凭据。结束后回收本轮资源。

```sh
python3 backend/local/security_check.py --json
python3 backend/local/recovery/drill.py
```

第一条执行数据库回归和真实 HTTPS 交付测试，标准输出为脱敏计数和后端源码指纹。第二条用两套一次性实例验证加密快照、恢复、历史权限和审计。它不为日常工作台创建持久备份。前端复验沿用下方的 Playwright 依赖目录。

[安全需求](docs/business-analysis.md#6-安全需求与验收) · [安全设计与合规对照](docs/security-design.md) · [专项测评报告](docs/security-assessment.md) · [恢复演练](docs/recovery-drill.md)

### 隐私说明、精简请求记录与验收台账

HTTPS 登录页下方可打开「隐私说明」。日常启动器将同步 API 结果追加到 `backend/.local/api-events/`，答辩启动器使用对应隔离目录。日期按 UTC，目录 0700、文件 0600。原始请求路径、查询和凭据不入档。目录权限异常时启动失败，运行期出现 `API_EVENT_WRITE_FAILED` 时检查权限、磁盘和记录连续性。没有自动清理任务，实际保留期限、归档与销毁须单独批准。

```sh
python3 -I -B backend/local/privacy/drill.py
python3 -B -m unittest discover -s backend/local/assessment -v
python3 -B backend/local/assessment/remediation.py --check
```

上述三项分别验证合成隐私流程、统计规则和台账一致性。要求实测修复率达标时另加 `--require-targets`，当前整站未测，退出 1。详见[隐私与留存](docs/privacy-operations.md)、[修复率判定](docs/remediation-register.md)及[人工复核表](docs/security-signoff.html)。

### 在 Mac 上启动后端

`./start.sh` 运行后端测试、打包并在 `127.0.0.1:8080` 提供 HTTP 健康端点 `/actuator/health`。带登录的业务工作台使用上面的 HTTPS 启动方式。

### 在 Mac 上启动前端

先启动 HTTP 后端，再运行以下命令。Vite 开发服务在 `127.0.0.1:5173` 首页提供 HTTPS 登录入口、五个岗位的未登录预览和后端连通检查。预览的图表和明细只使用合成示例。

```sh
npm --prefix frontend ci
npm --prefix frontend run dev
```

使用 `npm --prefix frontend run build` 执行类型检查并构建前端资源。

构建后可在隔离的 Firefox 中复验各岗位的首页、侧栏、权限收窄及窄屏布局。下列命令把测试依赖放在临时目录，浏览器只读取本机构建和合成接口响应。设置 `MIYU_BROWSER_EVIDENCE_DIRECTORY` 到项目的 `.local/` 子目录可以另存布局截图。

```sh
test_dir="$(mktemp -d)"
npm --prefix "$test_dir" install --no-save --no-package-lock --no-audit --no-fund playwright@1.65.2
"$test_dir/node_modules/.bin/playwright" install firefox
export MIYU_PLAYWRIGHT_DIR="$test_dir"
node frontend/local/verify-role-workspaces.mjs
node frontend/local/verify-sharing-knowledge.mjs
node frontend/local/verify-file-workspace.mjs
node frontend/local/verify-homepage.mjs
```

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
