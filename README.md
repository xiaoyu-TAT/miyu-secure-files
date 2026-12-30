<p align="center"><img src="docs/images/mark.svg" width="72" alt="密屿标志"></p>

<h1 align="center">密屿 · Miyu</h1>
<p align="center">面向中小企业的安全文件共享系统</p>

<p align="center">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>
<p align="center">
  <a href="#快速开始">快速开始</a> · <a href="#系统架构">系统架构</a> · <a href="docs/local-development.md">配置指南</a> · <a href="docs/local-knowledge-retrieval.md">知识库</a> · <a href="docs/openapi.yaml">OpenAPI</a>
</p>

![密屿文件工作台](docs/images/workspace.png)

## 功能

- **文件管理**　上传时确认密级，原件加密保存。可下载历史版本，也可将旧版恢复为新版。
- **本机检测**　首次上传、换版和从历史版本恢复时，先由 ClamAV 检测文件内容。
- **权限审批**　分别申请和审批查看权、下载权，设置授权期限，随时撤销。
- **定向分享**　指定收件人、设置口令和领取次数，也可单独撤销某位收件人的邀请。
- **审计追溯**　按成员或文件查询谁下载了哪个版本，以及当时使用的授权或邀请。
- **知识库**　按主题查阅已发布的资料，提问后可打开引用，核对来源。

## 系统架构

Spring Boot 通过同一个 HTTPS 地址提供工作台和 `/api/v1` 接口。每次预览或下载文件时，服务端都会重新校验访问权限。

```mermaid
flowchart TD
    web["Vue 3 工作台"] -->|HTTPS| api["Spring Boot<br/>Java 21"]
    api --> files["文件与版本管理"]
    api --> access["审批与定向分享"]
    files -->|写入前检测| scan["ClamAV"]
    files -->|加密原件| store[("本机私有目录")]
    files -->|版本信息| db[("MySQL 8.4")]
    access -->|授权与邀请| db
```

- **工作台**使用 Vue 3 和 TypeScript 编写，由 Vue Router 管理页面路由，Vite 负责构建。
- **后端**通过 Spring JDBC 将版本信息、授权和审计记录保存在 MySQL 中。Flyway 负责数据库迁移。
- **本机部署**时，Java 应用直接在主机上运行。Docker 分别为 MySQL 和 ClamAV 启动容器。

## 快速开始

先按系统完成配置，再运行下方命令。首次启动需要联网下载 Docker 镜像和 ClamAV 签名库。

| 系统 | 运行环境 |
| --- | --- |
| [macOS 配置](docs/local-development.md#macos) | 终端与 Docker Desktop |
| [Windows 配置](docs/local-development.md#windows) | WSL 2 的 Ubuntu 24.04 终端，启用 Docker Desktop 集成 |

```sh
git clone https://github.com/xiaoyu-TAT/miyu-secure-files.git
cd miyu-secure-files
./start.sh https
```

启动完成后，打开 [https://localhost:8443](https://localhost:8443/)。首次使用请查看[证书配置](docs/local-development.md#首次访问)和[登录账号](docs/local-development.md#账号与权限)。

## 开发

[业务规则](docs/business-analysis.md) · [接口契约](docs/api-contract.md) · [开发流程](docs/development-workflow.md) · [测试与验收](docs/security-acceptance.md)
