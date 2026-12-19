# 本地运行与复验

[中文介绍](../README.md) · [English](../README.en.md) · [企业协作演练](enterprise-walkthrough.md) · [开发约定](development-workflow.md)

## 启动前

项目启动器按 macOS 编写。准备 JDK 21、Maven、Node.js 20.19 以上的 20.x 或 22.12 以上版本、npm、OpenSSL、Docker Desktop 和 Docker Compose。首次构建会下载依赖、MySQL 镜像和所需的浏览器工具。自动验收还需要 Python 3.12 和本机 Firefox 测试环境。

在 Finder 双击对应入口。两个服务只在本机回环地址监听，使用独立配置和数据库。

| 场景 | 打开工作台 | 只启动服务 | 地址 | 私有目录 |
|---|---|---|---|---|
| 企业示例 | 双击 `启动企业版.command` | `./start.sh enterprise` | [127.0.0.1:9443](https://127.0.0.1:9443/) | `backend/.local/enterprise/` |
| 校园工作台 | 双击 `启动密屿.command` | `./start.sh https` | [localhost:8443](https://localhost:8443/) | `backend/.local/` |

在终端可用 `./启动企业版.command` 或等价的 `./启动密屿.command --enterprise`。校园入口仍是 `./启动密屿.command`。要检查服务且不打开浏览器，在任一命令末尾追加 `--no-open`。启动器等待服务通过健康检查后再开页面。系统未信任本机项目 CA 时，启动器为本实例准备仅导入该 CA 的独立 Firefox 配置。不要关闭证书校验。保留启动终端，用 Control+C 停止对应应用。

```sh
curl --fail --cacert backend/.local/enterprise/https/ca.pem https://127.0.0.1:9443/actuator/health
curl --fail --cacert backend/.local/https/ca.pem https://localhost:8443/actuator/health
```

### 账号与权限

首次启动后在相应私有目录下的 `https/demo.env` 查看本机生成的演示口令。每个账号使用不同浏览器配置或独立会话，避免同一工作台共享登录状态。验证码有效期为两分钟，登录会话默认八小时。账号标识可以是用户名或合成邮箱。

| 演示口令的变量名 | 企业登录名 | 校园登录名 | 主要任务 |
|---|---|---|---|
| `MIYU_DEMO_OWNER` | `owner` | `jw` | 上传、管理版本、分享、直接授权 |
| `MIYU_DEMO_APPLICANT` | `applicant` | `js` | 发起申请、查进度、核对取件 |
| `MIYU_DEMO_ADMIN` | `admin` | `sp` | 查看待审队列并处理申请 |
| `MIYU_DEMO_AUDITOR` | `auditor` | `sj` | 查看操作记录和告警、按条件导出 CSV |
| `MIYU_DEMO_SUPERADMIN` | `superadmin` | `gl` | 配置角色和菜单、处理告警、导出审计记录 |

角色可合并，业务权限以当前配置为准。审批和审计身份不会自动获得文件正文。企业示例首启生成 24 份 TXT，分配给不同所有者，实际可见数随账号和有效授权而异。校园新库只创建账号，已有库继续使用原资料。资料准备见[本地知识库说明](local-knowledge-retrieval.md)。

### 持久化与故障处理

- 企业服务使用 9443，MySQL 使用 15406。校园服务默认使用 8443 和 13306。遇到端口冲突先检查原服务，不要直接清除容器或数据卷。
- 数据库连接配置在对应私有目录的 `mysql.env`，运行参数在 `https/runtime.env`，私有原件在 `files/`。文件与密钥及其版本登记必须配套。缺少原配置时应恢复原始配置。不要用新生成的文件密钥覆盖已有实例。
- 默认单文件上限为 20,000,000 字节，账号配额为 200,000,000 字节。`MIYU_MAX_FILE_BYTES` 与 `MIYU_ACCOUNT_QUOTA_BYTES` 可调整限制。旧版与回收文件均占容量。
- 升级前暂停写入，保存成套恢复点，核对恢复流程后再启动迁移。自动验收使用临时库，不为常用实例创建备份。见[恢复演练](recovery-drill.md)。
- 若只需暂停数据库并保留数据卷，先停止相应应用，再选择对应命令。

```sh
docker compose --project-name miyu-enterprise --env-file backend/.local/enterprise/mysql.env -f backend/local/mysql/compose.yaml stop
docker compose --project-name miyu-local --env-file backend/.local/mysql.env -f backend/local/mysql/compose.yaml stop
```

## 开发入口

`./start.sh` 单独运行后端构建与 HTTP 健康检查。`./start.sh mysql` 另启日常 MySQL 和迁移。前端开发服务使用校园角色样例和合成响应，真实业务登录使用上面的 HTTPS 入口。

```sh
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
mvn -B -ntp -f backend/pom.xml package
npm --prefix frontend ci
npm --prefix frontend run build
npm --prefix frontend run dev
```

## 隔离验证

先完成一次普通构建，准备 Maven 本地缓存和项目 MySQL 镜像。脚本只在本机随机端口准备临时数据库。不要把生产连接或真实企业数据用于测试。

```sh
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
python3 -B backend/local/security_check.py --json
python3 -B backend/local/recovery/drill.py
python3 -I -B backend/local/privacy/drill.py
python3 -B -m unittest discover -s backend/local/assessment -v
python3 -B backend/local/assessment/remediation.py --check
```

第一项分别统计数据库回归与真实 HTTPS 请求。第二项检查加密快照及恢复，后面三项检查隐私流程与台账规则。[脱敏记录](security-acceptance.md)按执行版本区分测试结果。

### 浏览器验收

```sh
export MIYU_PLAYWRIGHT_DIR="$(mktemp -d)"
npm --prefix "$MIYU_PLAYWRIGHT_DIR" install --no-save --no-package-lock --no-audit --no-fund playwright@1.65.2
"$MIYU_PLAYWRIGHT_DIR/node_modules/.bin/playwright" install firefox
npm --prefix frontend run build
python3 -B backend/local/workspace_check.py
for check in file-workspace sharing-knowledge workspace-boundaries role-workspaces homepage; do
  node "frontend/local/verify-$check.mjs" || break
done
```

如需复核其他浏览器引擎，可在同一个临时 Playwright 目录安装后分开运行。每次使用全新的数据目录，WebKit 的结果只代表测试引擎，不能替代 Safari 或手机实机。

```sh
"$MIYU_PLAYWRIGHT_DIR/node_modules/.bin/playwright" install chromium webkit
python3 -B backend/local/workspace_check.py --browser chromium
python3 -B backend/local/workspace_check.py --browser webkit
```

工作台脚本先留下一条排队任务，重启服务再验证调度及企业岗位操作。隔离测试会在内存中生成两版双页 PDF，核对翻页、缩放、旧分享失效和拒绝后的画面清除，不读本机文件作为样本。测试进程直接建立合成会话，前端走正常 Cookie 轮换和同源 HTTPS 接口。浏览器上下文仅对本次临时服务接受测试证书，证书链由独立传输测试核对。后面的五组脚本使用受控响应，覆盖回退、窄屏、键盘和异常状态。

要核对校园成员能看到的目录，可运行 `python3 -B backend/local/workspace_check.py --catalog`。它创建单独的临时库，放入合成个人条目和通用资料，检查目录响应、三页列表、主题数及示例问题。无需导入本机学校资料，不调用外部检索。可另选 `--browser chromium` 或 `--browser webkit`。

同一环境运行 `python3 -B backend/local/workspace_check.py --measure` 可单独复测分享列表，依次生成 100、1,000、10,000 条临时记录。只输出数量与毫秒数，不使用工作台的日常数据。标准测试不执行这个可选分支。
