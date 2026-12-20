<p align="center"><img src="docs/images/mark.svg" width="72" alt="密屿标志"></p>

<h1 align="center">密屿 · Miyu</h1>
<p align="center">面向中小企业的安全文件共享系统</p>

<p align="center">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>
<p align="center">
  <a href="#快速开始">快速开始</a> · <a href="docs/local-development.md">配置指南</a> · <a href="docs/local-knowledge-retrieval.md">知识库</a> · <a href="docs/openapi.yaml">OpenAPI</a>
</p>

![密屿文件工作台](docs/images/workspace.png)

## 功能

- **文件管理**　分级存储文件，预览、下载或恢复历史版本。
- **访问控制**　分别审批查看和下载权限，设置有效期，随时撤回授权。
- **定向分享**　指定收件人，设置预览水印、口令和领取次数，单独撤销邀请。
- **审计追溯**　按成员或文件查询操作记录，核对谁在何时下载了哪个版本。
- **湖南工商大学知识库**　按主题查阅已发布的校方资料，提问后查看答案和出处。

## 快速开始

按系统完成环境配置。两种环境共用同一条启动命令。

| 系统 | 运行环境 |
| --- | --- |
| [macOS](docs/local-development.md#macos) | 终端与 Docker Desktop |
| [Windows](docs/local-development.md#windows) | WSL 2 中的 Ubuntu 24.04 与 Docker Desktop |

在 macOS 终端或 Windows 的 Ubuntu 终端中执行以下命令。

```sh
git clone https://github.com/xiaoyu-TAT/miyu-secure-files.git
cd miyu-secure-files
./start.sh https
```

启动完成后，打开 [https://localhost:8443](https://localhost:8443/)。首次使用请查看[证书配置](docs/local-development.md#首次访问)和[登录账号](docs/local-development.md#账号与权限)。

## 开发

前端使用 Vue 3、TypeScript 和 Vite，后端使用 Java 21、Spring Boot 和 MySQL 8.4。

[业务规则](docs/business-analysis.md) · [接口契约](docs/api-contract.md) · [开发流程](docs/development-workflow.md) · [测试与验收](docs/security-acceptance.md)
