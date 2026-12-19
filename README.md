<p align="center"><img src="docs/images/mark.svg" width="68" alt="密屿"></p>

<h1 align="center">密屿 · Miyu</h1>
<p align="center"><strong>面向中小企业的文件共享系统</strong></p>
<p align="center">让同事按需查看或下载，到期收回权限，查清谁在何时取过哪一版。</p>

<p align="center">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
  <br>
  <a href="#快速开始">快速开始</a> · <a href="#试一次跨部门交付">操作示例</a> · <a href="docs/openapi.yaml">OpenAPI</a> · <a href="docs/security-acceptance.md">验收记录</a>
</p>

![密屿企业工作台中的文件、密级与分享操作](docs/images/workspace.png)

销售把报价单交给财务核对，先开放预览，确认后再允许下载。报价有变，销售上传修订稿，旧邀请随即失效。财务仍能在原授权期限内取到新版，审计员也能查到每次交付的版本。

## 可以做什么

| 工作场景 | 操作与结果 |
|---|---|
| 整理文件 | 创建私人目录，多选文件逐份定级，单项失败可重试。支持移动、收藏和最近使用。历史版本与回收文件仍计入容量。 |
| 跨部门协作 | 指定成员提出申请，主管按成员、动作和等待时长查找申请，逐笔核对权限和期限。所有者也可直接限时授权。侧栏提醒展示审批结果和 72 小时内到期的文件。仅有查看权时，下载需要单独批准。 |
| 定向交付 | 向指定的内部账号发出预览或下载邀请。可添加预览水印、设置截止时间、领取上限和口令，也可单独撤销一位收件人的邀请。 |
| 管理版本 | 下载指定历史版本，或用旧内容生成新版。换版终止旧分享，文件授权按原期限延续。从回收站恢复文件时，原授权不会恢复。 |
| 追查异常 | 按文件、申请或事件查找允许与拒绝记录。获准人员可导出脱敏 CSV。原件损坏时暂停交付，管理员可处理告警并复检。 |
| 查找依据 | 团队问答只使用已登记且当前有权查看的版本。打开引用时重新核对权限。 |

## 快速开始

本机启动器支持 **macOS**。准备 JDK 21、Maven、Node.js（20.x 需 20.19 以上，或使用 22.12 及以上版本）、npm、OpenSSL 和带 Compose 的 Docker Desktop。在 Finder 双击 **`启动企业版.command`**，或在仓库根目录运行以下命令。

```sh
./启动企业版.command
```

启动器准备 MySQL、证书和前后端，健康检查通过后打开 [企业工作台](https://127.0.0.1:9443/)。首启创建五个合成账号和 **24 份企业示例文件**。不同岗位会看到不同的资料。无需配置外部模型密钥。系统尚未信任本机证书时，启动器会尝试用独立的 Firefox 配置打开。详见[启动说明](docs/local-development.md#启动前)。

- 本机口令见 `backend/.local/enterprise/https/demo.env`。登录名与变量对照见[本地运行指南](docs/local-development.md#账号与权限)。
- 只启动服务可用 `./start.sh enterprise`。保留终端窗口，按 Control+C 停止。数据卷与私有原件会保留。
- 已有校园演示继续使用 `./启动密屿.command` 和 [localhost:8443](https://localhost:8443/)。两个实例的数据库、凭据和文件目录相互独立。

## 试一次跨部门交付

用不同浏览器配置分别登录，或退出后切换身份。以下流程使用内置资料，无需准备附件。

1. **资料专员 `owner`** 搜索并打开“销售与合同 · 客户报价版本确认.txt”，核对指定申请人的姓名和成员号，点击“复制申请入口”。展开版本与加密信息，可复制文件编号供审计检索。
2. **协作成员 `applicant`** 打开该入口，选择“查看及下载”，填写用途并提交。批准前无法读取正文。
3. **授权主管 `admin`** 点击侧栏铃铛，从“待我审批”进入，选择“其他期限”并批准 3 天。协作成员打开“协作提醒”，在“近 7 天的结果”中打开文件，预览后下载。
4. **资料专员** 在文件授权中撤销这条授权。协作成员重新请求下载，核对拒绝结果。
5. **审计分析员 `auditor`** 按文件编号回查这次申请、批准、下载和撤权，选择“导出 CSV”保存核对结果。**平台管理员 `superadmin`** 可在角色与权限中核对各岗位的功能边界。

> 申请入口只负责定位文件。指定收件人的分享和直接授权各自生效。如果同一人还持有独立邀请，需另行撤销。撤权无法收回已经保存到对方设备上的副本。

[跟着七分钟演练试一份双页 PDF](docs/enterprise-walkthrough.md)，还可以验证单独撤销邀请、换版后翻页被拒绝、恢复旧版和核对交付记录。

## 技术结构

```mermaid
flowchart LR
    A["Vue 3 · TypeScript"] -->|同源 HTTPS| B["Spring Boot · Java 21"]
    B --> C["身份、授权与版本校验"]
    C --> D[("MySQL 8.4<br/>文件元数据、授权、审计")]
    C --> E["私有文件存储<br/>AES-GCM 加密原件"]
    F["后台完整性校验"] --> D
    F --> E
```

[Vue 工作台](frontend/src/components/LiveWorkspace.vue)负责展示可执行操作。[服务端](backend/src/main/java/com/miyu/backend)逐次检查访问依据。[数据库迁移](backend/src/main/resources/db/migration/)由专用账号执行。分享凭证与文件授权独立判断，私有原件不放在静态站点中。

## 构建与测试

```sh
mvn -B -ntp -f backend/pom.xml package
npm --prefix frontend ci
npm --prefix frontend run build
python3 -B backend/local/security_check.py --json
```

最后一条命令需要 Python 3.12、本地 Maven 缓存及项目 MySQL 镜像。它使用一次性数据库和随机 HTTPS 端口。跨账号浏览器验收与恢复演练见[复验指南](docs/local-development.md#隔离验证)。

**验证范围**　[本地记录](docs/security-acceptance.md)涵盖五个正文入口的允许与拒绝、文件恢复，以及 Firefox、Chromium 和 WebKit 上的跨岗位协作。测试数据均为合成样本。

**使用边界**　当前工作台为简体中文，面向单个组织的内部账号。分享仅限指定成员。互联网部署、企业身份系统接入和合规评估需要按实际环境另行验证。

[业务规则](docs/business-analysis.md) · [接口契约](docs/api-contract.md) · [开发流程](docs/development-workflow.md) · [知识库](docs/local-knowledge-retrieval.md) · [恢复演练](docs/recovery-drill.md) · [隐私与留存](docs/privacy-operations.md)
