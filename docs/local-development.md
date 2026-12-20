# 本地运行与复验

[macOS](#macos) · [Windows](#windows) · [启动工作台](#启动工作台) · [账号与权限](#账号与权限) · [隔离验证](#隔离验证)

## 启动前

准备 JDK 21、[Maven](https://maven.apache.org/install.html)、[Node.js](https://nodejs.org/en/download) 和 npm、OpenSSL、Perl、Docker Desktop 及其自带的 Compose。[前端](../frontend/package.json)要求 Node.js 20.19 以上的 20.x 或 22.12 及以上版本，建议使用 LTS。启动脚本会拉取 MySQL 8.4 镜像并安装项目依赖，无需单独安装数据库。

### macOS

安装并打开 [Docker Desktop for Mac](https://docs.docker.com/desktop/setup/install/mac-install/)。使用 [Homebrew](https://brew.sh/) 时，可在终端安装缺少的工具。[Temurin 21](https://formulae.brew.sh/cask/temurin@21) 提供 JDK，macOS 已提供 Perl。

```sh
brew install --cask temurin@21
brew install maven node openssl@3
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export PATH="$JAVA_HOME/bin:$(brew --prefix openssl@3)/bin:$PATH"
```

### Windows

1. 在管理员 PowerShell 运行 `wsl --install -d Ubuntu-24.04`，按提示重启并创建 Ubuntu 用户。在 PowerShell 用 `wsl --list --verbose` 确认 Ubuntu-24.04 的 `VERSION` 列为 2。参见[安装 WSL](https://learn.microsoft.com/zh-cn/windows/wsl/install) 和 [Ubuntu 发行版选择](https://ubuntu.com/wsl/docs/latest/howto/install-ubuntu-wsl2/)。
2. 安装并启动 [Docker Desktop for Windows](https://docs.docker.com/desktop/setup/install/windows-install/)，使用 WSL 2 引擎和 Linux 容器。在 **Settings → Resources → WSL Integration** 启用 Ubuntu-24.04 并应用设置。项目需要[完整的 WSL 集成](https://docs.docker.com/desktop/features/wsl/)提供本机 Docker 套接字。
3. 在 **Ubuntu 终端** 将项目放到 [Linux 主目录](https://learn.microsoft.com/zh-cn/windows/wsl/filesystems)下，例如 `~/miyu`。避免在 `/mnt/c` 下运行，以便保留文件权限。请在此终端安装 [OpenJDK 21](https://packages.ubuntu.com/noble/openjdk-21-jdk) 和其余 Linux 依赖。字体用于验证码与中文预览。

```sh
sudo apt update
sudo apt install -y openjdk-21-jdk maven openssl perl curl ca-certificates git fontconfig fonts-dejavu-core fonts-noto-cjk
```

按[微软的 WSL 指南](https://learn.microsoft.com/zh-cn/windows/dev-environment/javascript/nodejs-on-wsl)安装 [nvm](https://github.com/nvm-sh/nvm#installing-and-updating)。重新打开 Ubuntu 终端，安装 Node.js 和随附的 npm。后续命令均在 Ubuntu 中运行。

```sh
nvm install 24
nvm use 24
export JAVA_HOME="/usr/lib/jvm/java-21-openjdk-$(dpkg --print-architecture)"
export PATH="$JAVA_HOME/bin:$PATH"
```

## 启动工作台

进入包含 `start.sh` 的项目根目录。使用当前普通用户执行以下命令。确认 Maven 显示 Java 21，Docker 能连接本机引擎。压缩包解压后如缺少执行权限，先运行 `chmod +x start.sh backend/local/mysql/*.sh backend/local/https/prepare.sh`，并保留脚本的 LF 换行。

```sh
mvn -version
node -v
npm -v
docker compose version
docker info
./start.sh https
```

启动时会初始化或升级本机数据库、生成证书、构建前后端并运行测试。保留此终端窗口。工作台默认使用 8443，MySQL 使用 13306。源码更新后，先停止旧进程再重新启动。

macOS 也可在 Finder 双击 `启动密屿.command`。若缺少执行权限，先运行 `chmod +x 启动密屿.command`。双击入口会复用已就绪的服务，必要时尝试用独立的 Firefox 配置打开页面。

### 首次访问

在另一个终端进入项目根目录，执行以下命令。返回 `{"status":"UP"}` 后打开[密屿工作台](https://localhost:8443/)。[Windows 浏览器也可以通过 localhost 访问 WSL 服务](https://learn.microsoft.com/zh-cn/windows/wsl/networking)。

```sh
curl --fail --cacert backend/.local/https/ca.pem https://localhost:8443/actuator/health
```

如果浏览器提示证书不受信任，建议在 Firefox 的 `about:profiles` 中创建并打开[独立配置](https://support.mozilla.org/en-US/kb/profile-manager-create-remove-switch-firefox-profiles)。在「设置 → 隐私与安全 → 查看证书 → 证书颁发机构」导入本机本次生成的 `backend/.local/https/ca.pem`，选择信任该机构标识网站。Windows 可在 Ubuntu 的项目根目录执行 `explorer.exe .` 查找此文件。只导入公开证书，不复制私钥或关闭证书校验。

### 账号与权限

首次启动生成五个合成账号。用本机文本编辑器打开 `backend/.local/https/demo.env`，按下表查找对应变量等号后的初始口令。口令请勿截图或分享。重启后已设密码与权限保持不变。切换身份前先退出当前账号。

| 登录名 | 岗位 | 初始口令变量 |
|---|---|---|
| `jw` | 教务资料员 | `MIYU_DEMO_OWNER` |
| `js` | 商科任课教师 | `MIYU_DEMO_APPLICANT` |
| `sp` | 学院审批员 | `MIYU_DEMO_ADMIN` |
| `sj` | 校务审计员 | `MIYU_DEMO_AUDITOR` |
| `gl` | 校园平台管理员 | `MIYU_DEMO_SUPERADMIN` |

[湖南工商大学知识库](local-knowledge-retrieval.md#同步与发布)同步时默认从 `~/Desktop/hutb` 读取校方资料。使用其他目录时，在启动前设置 `MIYU_HUTB_CORPUS_ROOT`。WSL 下使用 Linux 路径。首次使用时，`sp` 或 `gl` 在库内同步、发布并添加阅读成员。普通上传文件不会进入知识库。没有联网密钥也可查询本地已发布的资料。

### 停止服务

在运行工作台的终端按 **Ctrl+C**。如需一并停止数据库，在项目根目录执行以下命令。数据卷会保留，下一次启动时复用。

```sh
docker compose --project-name miyu-local --env-file backend/.local/mysql.env -f backend/local/mysql/compose.yaml stop
```

保留 `backend/.local/` 内的数据库凭据、服务密钥与加密原件。升级前将它们与数据库一起备份，避免丢失密钥后无法读取已有文件。私有目录不要提交到仓库。

## 隔离验证

以下为可选的本机开发检查。先完成一次 HTTPS 构建，准备 Python 3.12、Maven 本地缓存和项目 MySQL 镜像。数据库测试使用一次性数据和随机端口。各环境验证范围见[本地验收](security-acceptance.md)。

```sh
python3 -B backend/local/security_check.py --json
python3 -B backend/local/recovery/drill.py
python3 -I -B backend/local/privacy/drill.py
python3 -B -m unittest discover -s backend/local/assessment -v
python3 -B backend/local/assessment/remediation.py --check
```

### 浏览器验收

在已配置 JDK 21 的终端准备临时 Playwright 目录和 Firefox。以下命令用于 macOS 本机复验。

```sh
export MIYU_PLAYWRIGHT_DIR="$(mktemp -d)"
npm --prefix "$MIYU_PLAYWRIGHT_DIR" install --no-save --no-package-lock --no-audit --no-fund playwright@1.65.2
"$MIYU_PLAYWRIGHT_DIR/node_modules/.bin/playwright" install firefox
npm --prefix frontend run build
python3 -B backend/local/workspace_check.py
python3 -B backend/local/workspace_check.py --catalog
for check in file-workspace sharing-knowledge workspace-boundaries role-workspaces homepage; do
  node "frontend/local/verify-$check.mjs" || break
done
```

`--catalog` 使用合成资料验证知识库目录、五个岗位的管理和阅读权限、本地问答与引用，并核对撤销成员资格后旧引用返回 404。该检查不会调用外部搜索。安装对应浏览器后，工作台脚本还支持 `--browser chromium` 和 `--browser webkit`。
