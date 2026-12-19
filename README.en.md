<p align="center"><img src="docs/images/mark.svg" width="68" alt="Miyu"></p>

<h1 align="center">Miyu · 密屿</h1>
<p align="center"><strong>File sharing for small and medium-sized businesses</strong></p>
<p align="center">Choose who can open a file, set an expiry, and trace each download to the version delivered.</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong>
  <br>
  <a href="#quick-start">Quick start</a> · <a href="#try-a-handoff">Walkthrough</a> · <a href="docs/openapi.yaml">OpenAPI</a> · <a href="docs/security-acceptance.md">Test results</a>
</p>

![Miyu workspace showing file classifications and recipient sharing](docs/images/workspace.png)

Sales sends a quote to finance for review, first granting a preview and later allowing a download. When sales revises the quote, the original invitation stops working. Finance can still open the new revision under an active file grant, and an auditor can trace exactly which version was delivered.

## What you can do

| Task | How Miyu handles it |
|---|---|
| Organize files | Use private folders and upload several files with individual classifications. Retry failed items separately, move files and return to favorites or recent work. Retained versions and trashed files still count toward quota. |
| Grant access | Designate an applicant or grant time-limited access directly. Reviewers can filter by member, action and waiting time. The sidebar shows decisions and access ending in the next 72 hours. Downloading requires both view and download rights. |
| Share with recipients | Invite individual employees to preview or download. Set an expiry and add a preview watermark, a claim limit or a passphrase. Revoke one invitation at a time. |
| Recover a revision | Inspect history, download an authorized version or restore old content as a new revision. Updating a file ends existing shares. File grants keep their original expiry. Restoring a file from trash leaves old grants inactive. |
| Investigate incidents | Look up successful and denied requests. Authorized reviewers can export a CSV of event IDs and outcomes. Confirmed damage blocks delivery of that version. Administrators can investigate alerts and run a fresh check. |
| Find an answer | Team search uses registered versions the signed-in user can currently read. Opening a citation rechecks access. |

## Quick start

The local launcher supports **macOS**. Install JDK 21, Maven, Node.js (20.19 or later in the 20.x line, or 22.12+), npm, OpenSSL and Docker Desktop with Compose. Double-click **`启动企业版.command`** in Finder or run this command from the repository root.

```sh
./启动企业版.command
```

The launcher prepares MySQL and the local certificate, builds both applications and opens the [enterprise workspace](https://127.0.0.1:9443/) once healthy. On first launch, it creates **five synthetic accounts and 24 sample files**. Each role sees its own subset. No external model key is required. If macOS does not trust the local certificate, the launcher tries to open a dedicated Firefox profile that trusts the project’s local CA.

- Get the generated passwords from `backend/.local/enterprise/https/demo.env`. The variable for `owner` is `MIYU_DEMO_OWNER`. The same pattern applies to the other four usernames.
- Run `./start.sh enterprise` for a terminal-only start. Keep the terminal open. Control+C stops the application and leaves the database volume and stored files in place.
- The optional campus demo uses `./启动密屿.command` and [localhost:8443](https://localhost:8443/). It has its own credentials, file store and database.

## Try a handoff

Use separate browser profiles or sign out between roles. This example uses a built-in file. The interface is in Simplified Chinese, so the steps include the labels you will see.

1. **File owner `owner`** searches for and opens `销售与合同 · 客户报价版本确认.txt` in `文件工作台` and checks the applicant’s name and member ID. Select `复制申请入口` to copy the request URL. Expand the version and encryption details to copy the file ID for the auditor.
2. **Collaborator `applicant`** follows the URL, selects `查看及下载` (view and download), explains the purpose and submits. File content stays unavailable until access is granted.
3. **Approver `admin`** clicks the sidebar bell, opens `待我审批`, chooses `其他期限` and grants access for three days. The collaborator opens `协作提醒`, selects the file under `近 7 天的结果`, previews it and downloads a copy.
4. **File owner** revokes the grant under `文件授权`. The collaborator retries the download and checks the denial.
5. **Auditor `auditor`** looks up the file ID under `事件检索` to review the request, approval, download and revocation. Select `导出 CSV` to export the matching records. **Platform administrator `superadmin`** can inspect role capabilities under `角色与权限`.

> The request URL locates a file. Direct grants and recipient invitations remain independent. Revoke both if the recipient holds both. Revocation cannot recall copies already saved on a recipient’s device.

The [seven-minute PDF walkthrough in Chinese](docs/enterprise-walkthrough.md) also covers individual invitations, a page turn denied after a revision, and restoring an earlier version.

## Architecture

```mermaid
flowchart LR
    A["Vue 3 · TypeScript"] -->|Same-origin HTTPS| B["Spring Boot · Java 21"]
    B --> C["Session, access and version checks"]
    C --> D[("MySQL 8.4<br/>Metadata, grants and audit events")]
    C --> E["Private file storage<br/>AES-GCM encrypted objects"]
    F["Background integrity checks"] --> D
    F --> E
```

The [Vue workspace](frontend/src/components/LiveWorkspace.vue) presents available actions. The [backend](backend/src/main/java/com/miyu/backend) checks access at delivery time. A separate account runs [database migrations](backend/src/main/resources/db/migration/). File contents live outside the static web directory.

## Build and verify

```sh
mvn -B -ntp -f backend/pom.xml package
npm --prefix frontend ci
npm --prefix frontend run build
python3 -B backend/local/security_check.py --json
```

The last command requires Python 3.12, a warm Maven cache and the project’s MySQL image. It runs on a disposable database and a random HTTPS port. For a five-role browser check and a restore drill, use the following commands after the build.

```sh
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export MIYU_PLAYWRIGHT_DIR="$(mktemp -d)"
npm --prefix "$MIYU_PLAYWRIGHT_DIR" install --no-save --no-package-lock --no-audit --no-fund playwright@1.65.2
"$MIYU_PLAYWRIGHT_DIR/node_modules/.bin/playwright" install firefox
python3 -B backend/local/workspace_check.py
python3 -B backend/local/recovery/drill.py
```

**Test coverage** · The [local verification report](docs/security-acceptance.md) covers successful and denied reads across five content endpoints, recovery and multi-role workflows in Firefox, Chromium and WebKit. All tests use synthetic data.

**Scope** · Miyu targets a single organization on a local HTTPS installation. Invitations are limited to named internal accounts. Internet-facing deployment, identity integration and compliance need environment-specific review.

**Technical documentation in Chinese** · [Running locally](docs/local-development.md) · [Business rules](docs/business-analysis.md) · [API contract](docs/api-contract.md) · [Team search](docs/local-knowledge-retrieval.md) · [Restore drill](docs/recovery-drill.md) · [Privacy](docs/privacy-operations.md)
