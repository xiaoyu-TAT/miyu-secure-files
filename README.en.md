<p align="center"><img src="docs/images/mark.svg" width="72" alt="Miyu logo"></p>

<h1 align="center">Miyu · 密屿</h1>
<p align="center">Secure file sharing for small and medium-sized businesses</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>
<p align="center">
  <a href="#quick-start">Quick start</a> · <a href="#system-architecture">System architecture</a> · <a href="docs/local-development.md">Setup guide</a> · <a href="docs/local-knowledge-retrieval.md">Knowledge base</a> · <a href="docs/openapi.yaml">OpenAPI</a>
</p>

![Miyu file workspace](docs/images/workspace.png)

## Features

- **File management** — Classify and encrypt files, download earlier versions or restore one as a new version.
- **Local scanning** — ClamAV checks each upload, version update and restore before the file is saved.
- **Access requests** — Approve viewing and downloading separately, set expiry dates and revoke grants.
- **Private sharing** — Invite named recipients, set a password or a redemption limit, and revoke individual invitations.
- **Audit trail** — Trace a download to a file version and the grant or invitation that allowed it.
- **Knowledge base** — Search published materials by topic and follow citations to their sources.

## System architecture

Spring Boot serves the workspace and the `/api/v1` endpoints from the same HTTPS origin. The server checks access on every preview and download.

```mermaid
flowchart TD
    web["Vue 3 workspace"] -->|HTTPS| api["Spring Boot<br/>Java 21"]
    api --> files["Files and versions"]
    api --> access["Approvals and sharing"]
    files -->|Scan before saving| scan["ClamAV"]
    files -->|Encrypted originals| store[("Private local directory")]
    files -->|Version metadata| db[("MySQL 8.4")]
    access -->|Grants and invitations| db
```

- **Workspace** — The Vue 3 frontend uses TypeScript and Vue Router. Vite builds the static assets.
- **Backend** — The application uses Spring JDBC to store version metadata, access grants and audit records in MySQL. Flyway manages schema migrations.
- **Local setup** — The Java application runs on the host. MySQL and ClamAV run in separate Docker containers.

## Quick start

Follow the setup guide for your system. Both use the same launch command. The first run downloads the Docker images and ClamAV signatures.

| System | Where to run the commands |
| --- | --- |
| [macOS setup](docs/local-development.md#macos) | Terminal with Docker Desktop running |
| [Windows setup](docs/local-development.md#windows) | Ubuntu 24.04 on WSL 2 with Docker Desktop integration |

```sh
git clone https://github.com/xiaoyu-TAT/miyu-secure-files.git
cd miyu-secure-files
./start.sh https
```

Open [https://localhost:8443](https://localhost:8443/) when the service is ready. See [certificate setup](docs/local-development.md#首次访问) and [sign-in details](docs/local-development.md#账号与权限) for your first visit.

## Development

The interface and project guides are in Simplified Chinese.

[Business rules](docs/business-analysis.md) · [API contract](docs/api-contract.md) · [Development workflow](docs/development-workflow.md) · [Test results](docs/security-acceptance.md)
