<p align="center"><img src="docs/images/mark.svg" width="72" alt="Miyu logo"></p>

<h1 align="center">Miyu · 密屿</h1>
<p align="center">Enterprise file security and management with Spring Boot</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>
<p align="center">
  <a href="#quick-start">Quick start</a> · <a href="#system-architecture">System architecture</a> · <a href="docs/local-development.md">Setup guide</a> · <a href="docs/enterprise-demo.md">Demo</a> · <a href="docs/enterprise-retrieval.md">File search</a> · <a href="docs/openapi.yaml">OpenAPI</a>
</p>

A finance colleague can search and download a reconciliation note after approval. Procurement adds contact details to the next version and marks it confidential. Earlier grants and invitations expire immediately. A reviewer can approve a new time-limited preview, and an auditor can trace both decisions.

<details>
<summary>View an earlier campus demo screenshot</summary>

![Synthetic teaching files in the earlier campus demo](docs/images/workspace.png)

The [campus knowledge base](docs/local-knowledge-retrieval.md) runs separately from enterprise file search. See the [five-role demo](docs/enterprise-demo.md) for the current workflow.

</details>

## Features

- **Upload and classification** — Check format, size, quota and malware. Local rules and a lightweight classifier suggest a level for supported Chinese text files. The employee confirms the level.
- **Files and versions** — Store encrypted originals. Raising a file’s level ends existing grants, invitations, redeemed tickets and pending applications. Lowering it requires a separate reviewer.
- **Requests and invitations** — Colleagues can request view and download rights separately. Public and internal files support direct invitations. Confidential shares need approval. The highest level blocks sharing.
- **Search file contents** — Search a folder or a single file without remembering its name. Opening a source checks access and its version again.
- **Cloud assistance** — Local search is the default. Only approved ordinary documents qualify for cloud embeddings. Each assisted question requires a separate choice and a fresh check of its entire scope.
- **Retention and disposal** — At expiry, sharing ends. An eligible owner can retrieve the archived version. Clearing all versions requires an independent decision. Failed cleanup can resume.
- **Audit trail** — Follow actions and decisions by file, grant or review ID. Repeated downloads can trigger alerts. Business audit entries omit original text, questions and model answers.
- **Public knowledge** — Published campus material has a separate collection and access rules.

See the [five-role demo](docs/enterprise-demo.md), [architecture notes](docs/enterprise-architecture.md), [hybrid search design](docs/hybrid-search-plan.md) and [local model evaluation plan](docs/local-classification-plan.md) in Chinese.

The [local Qwen guide](training/README.md) covers Chinese public notices, MLX fine-tuning, evaluation by document group and Spring Boot integration. Qwen is off by default. On a Mac with the second experiment installed, [试用千问.command](试用千问.command) displays its prediction alongside the standard upload advice. This preview cannot select a level or affect file access. The production model endpoint still rejects pilot and research adapters.

## System architecture

The workspace and `/api/v1` share one HTTPS origin. Spring Security checks sessions. Spring Boot checks current access on previews, downloads, searches and source lookups.

```mermaid
flowchart TD
    client["Vue 3 · Files, approvals, administration and audit"] -->|HTTPS| gateway["Nginx"]
    gateway -->|Local mutual TLS| app["Spring Boot · Java 21"]
    app --> auth["Spring Security · Identity and sessions"]
    auth --> work["Files and versions · Grants and reviews · Audit and disposal"]
    auth --> find["Local classification · Search scope · Source checks"]
    work -->|Before saving| scan["ClamAV"]
    work --> data["Spring JDBC and private storage adapters"]
    find --> data
    data --> mysql[("MySQL 8.4 · Business data and encrypted vectors")]
    data --> object[("Private MinIO · Encrypted originals")]
    data --> local[("Private directory · Existing local versions")]
    find --> idx[("Local Lucene · Rebuilt in memory")]
    find --> policy{"Approved for transfer and safe to send?"}
    policy -->|No| idx
    policy -->|Yes| redaction["Select and redact locally"]
    redaction -->|Approved snippets or question| vector["Cloud embeddings"]
    redaction -->|User opts in for this question| dify["Local Dify workflow"]
    dify --> relay["Java rechecks the one-time permit"]
    relay --> ds["DeepSeek · Select source numbers"]
    ds -->|Candidate numbers| find
```

- One Spring Boot application manages files and authorization. A single business database holds the metadata and encrypted vectors. The optional Dify runtime uses a separate temporary database and cache for orchestration.
- The server encrypts originals locally and reads each version only from its registered location. Storage credentials stay out of the browser and Dify.
- [Enterprise search](docs/enterprise-retrieval.md) works offline. Only approved and screened text can reach [Dify](docs/dify.md) or a cloud model. Spring Boot checks the returned source numbers and renders excerpts from authorized files.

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

### Run the enterprise demo

Prepare Nginx and the [MinIO tools](docs/minio.md) as described in the [enterprise guide](docs/enterprise-start.md). Stop the direct HTTPS workspace. Run the first command only once to initialize the private bucket. Use the second command on subsequent launches.

```sh
python3.12 -IB backend/local/minio_runtime.py init "$HOME/miyu-minio-demo"
./start.sh enterprise
```

Use this entry on the first launch of an empty database to create the five enterprise demo accounts. Switching entries preserves existing accounts. Existing versions keep their storage location. Review [what can leave the machine](docs/dify.md) before enabling optional cloud processing. You can also [start the gateway separately](docs/gateway.md).

On a Mac already configured for the enterprise demo, open `启动密屿.command` after the initial setup. Follow the [purchase handoff walkthrough](docs/enterprise-demo.md) to compare access before and after a sensitive revision.

[Verification](docs/verification.md) uses temporary databases and synthetic files. Server download success means a response was prepared. It cannot confirm the recipient saved a copy. See [archiving and disposal](docs/enterprise-disposal.md) for the cleanup scope.

## Development

The interface and project guides are in Simplified Chinese.

[Business rules](docs/business-analysis.md) · [API contract](docs/api-contract.md) · [Development workflow](docs/development-workflow.md) · [Test results](docs/security-acceptance.md)
