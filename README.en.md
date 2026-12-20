<p align="center"><img src="docs/images/mark.svg" width="72" alt="Miyu logo"></p>

<h1 align="center">Miyu · 密屿</h1>
<p align="center">Secure file sharing for small and medium-sized businesses</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>
<p align="center">
  <a href="#quick-start">Quick start</a> · <a href="docs/local-development.md">Setup guide</a> · <a href="docs/local-knowledge-retrieval.md">Knowledge base</a> · <a href="docs/openapi.yaml">OpenAPI</a>
</p>

![Miyu file workspace](docs/images/workspace.png)

## Features

- **File management** — Classify files and preview, download or restore previous versions.
- **Access control** — Approve viewing and downloading separately, set expiration dates and revoke access.
- **Private sharing** — Invite specific recipients, watermark previews, set passwords and access limits, and revoke individual invitations.
- **Audit history** — Search by member or file to see who downloaded which version and when.
- **Hunan University of Technology and Business knowledge base** — Browse published university materials by topic and get answers with sources.

## Quick start

Follow the setup guide for your system. Both environments use the same launch command.

| System | Environment |
| --- | --- |
| [macOS](docs/local-development.md#macos) | Terminal and Docker Desktop |
| [Windows](docs/local-development.md#windows) | Ubuntu 24.04 on WSL 2 and Docker Desktop |

Run these commands in Terminal on macOS or in the Ubuntu shell on Windows.

```sh
git clone https://github.com/xiaoyu-TAT/miyu-secure-files.git
cd miyu-secure-files
./start.sh https
```

Open [https://localhost:8443](https://localhost:8443/) when the service is ready. See [certificate setup](docs/local-development.md#首次访问) and [sign-in details](docs/local-development.md#账号与权限) for your first visit.

## Development

Miyu uses Vue 3, TypeScript and Vite on the frontend, with Java 21, Spring Boot and MySQL 8.4 on the backend. The interface and project guides are in Simplified Chinese.

[Business rules](docs/business-analysis.md) · [API contract](docs/api-contract.md) · [Development workflow](docs/development-workflow.md) · [Test results](docs/security-acceptance.md)
