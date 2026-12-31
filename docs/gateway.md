# 密屿本机 HTTPS 网关

`./start.sh gateway` 启动一个面向浏览器的 Nginx 入口。默认地址为 [https://localhost:8443/](https://localhost:8443/)。首页与 Vue 资源由 Nginx 交付，工作台深链接、健康检查和业务 API 转给同一进程内的 Spring Boot 模块。用户始终在同一来源登录、操作和领取指定邀请。

| 目的 | 入口 | 数据范围 |
| --- | --- | --- |
| 使用网关演示 | `./start.sh gateway` | 复用本机已选的单一演示库和配套证书、账号、正文目录 |
| 核对直连行为 | `./start.sh https` | 复用同一套实例，浏览器直连 Spring Boot 的 HTTPS 端口 |
| 健康联调 | `./start.sh` 或 `./start.sh mysql` | 只提供本机整体健康状态，不开放业务或登录入口 |
| 验收网关与存储 | `check_gateway.py` 或另加 `--minio` | 每次新建隔离库、端口、证书和合成文件，结束时回收 |

## 启动和停止

按[本地运行指南](local-development.md#启动前)准备 JDK 21、Maven、Python 3.12、Node.js、npm、OpenSSL 3、Perl、Docker 与 Compose。确认本机 MySQL 镜像和项目专用 ClamAV 可用。另需带 HTTP SSL 和反向代理模块的 Nginx，确保当前终端能运行 `nginx`。以普通用户在项目根目录操作。

```sh
nginx -v
openssl version
./start.sh gateway
```

macOS 若默认提供 LibreSSL，启动脚本会检查 Homebrew 默认目录中的 OpenSSL 3，只在本轮启动进程中选择它。Finder 双击 `启动密屿.command` 时，已保留企业实例的电脑按[企业模式](enterprise-start.md)启动，普通新安装使用直连 HTTPS。各入口都由 `backend/local/mysql/instance.sh` 选择同一个实例。不要并行启动它们。

等待终端显示网关就绪和工作台地址。HTTPS 的总健康状态同时检查[应用就绪状态](https://docs.spring.io/spring-boot/reference/features/spring-application.html#features.spring-application.application-availability.readiness-state)。演示账号等启动任务尚未完成时，健康检查会暂时返回 503。此时继续等待，避免刚打开页面就因账号尚未写入而登录失败。切换网关与直连前先用 Ctrl+C 停止当前工作台，避免同时占用默认端口。需要其他用户端口时，可以运行 `MIYU_HTTPS_PORT=18443 ./start.sh gateway`。允许的端口范围为 1024 到 65535。启动器只管理本轮的 Java 和 Nginx 进程，不修改系统 Nginx 配置或系统证书信任。停止数据库和检测引擎的方式见[停止服务](local-development.md#停止服务)。

在第二个终端按当前实例选择公开 CA。下面的命令以默认端口为例。应同时看到整体健康状态 `UP` 和响应头 `X-Miyu-Gateway: nginx`。使用其他端口时同步修改地址。

```sh
state=backend/.local
if [ -f "$state/enterprise.primary" ]; then state="$state/enterprise"; fi
curl --disable --noproxy '*' --fail --include --cacert "$state/https/ca.pem" https://localhost:8443/actuator/health
```

浏览器需要信任本项目的公开 CA 时，按[首次访问](local-development.md#首次访问)导入独立浏览器配置。保持证书与主机名校验启用，不复制服务端私钥或临时网关证书。已有企业演示库缺少证书或配套资料时，先从对应备份恢复，勿在原目录重新初始化。

### 可选的私有 MinIO

默认把新原件加密后写入当前实例的私有目录。需要演示对象存储时，先准备 MinIO 服务端和 `mc` 工具。可让终端直接找到这两个程序，或用 `MIYU_MINIO_BINARY`、`MIYU_MC_BINARY` 指定它们的绝对路径。下例使用项目以外的全新专用目录。首次初始化只运行一次，之后沿用同一目录与私有桶。

```sh
python3.12 -IB backend/local/minio_runtime.py init "$HOME/miyu-minio-demo"
python3.12 -IB backend/local/minio_runtime.py serve "$HOME/miyu-minio-demo"
```

保留该终端，另开终端在项目根目录仅指定本轮生成的受限应用配置路径。

```sh
MIYU_MINIO_ENV_FILE="$HOME/miyu-minio-demo/app.env" ./start.sh gateway
```

启动器会在准备数据库之前和交接到网关之前分别检查该文件及对象服务。目录、端口、工具和重启方式见[本机对象存储](minio.md#启动和重启)。出错时工作台不改用其他存储。只使用自己初始化的受信配置。不要把配置复制到仓库、日志、截图或命令行输出。已有文件按各版登记的来源读取。启用 MinIO 不会搬迁旧的本地密文。以后读取已登记在 MinIO 的版本仍需相同存储和配套密钥。请先停工作台，再停对象服务。验收脚本的 `--minio` 会自行创建全新实例，无需运行以上演示命令。

## 一次请求经过哪些检查

1. **浏览器到网关。** Nginx 仅监听 IPv4 回环，接受当前端口的 `localhost` 或 `127.0.0.1`，支持 TLS 1.2 和 1.3。保留核对后的外部主机与端口，清除客户端转发头和自填请求号。浏览器的 Origin 与分享链接使用同一入口地址。
2. **网关到应用。** [启动器](../backend/local/nginx/gateway.py)为本轮生成临时客户端证书，并把 Spring Boot 绑定到随机回环端口。按[项目内 Nginx 配置](../backend/local/nginx/nginx.conf.template)，网关检查上游证书链和 `localhost` 主机名，应用要求出示本轮客户端证书。启动时先验证双向 TLS，再确认没有该证书的客户端无法直接取得 HTTP 响应，最后验证外部健康探针。浏览器无需持有内部证书。
3. **统一认证。** [Spring Security 过滤链](../backend/src/main/java/com/miyu/backend/config/LocalSecurityConfiguration.java)为四个会话 POST 保留原入口。获取验证码、续期和退出必须同源，密码登录提供 Origin 时也必须匹配。其余业务请求由[会话过滤器](../backend/src/main/java/com/miyu/backend/filter/SessionAuthenticationFilter.java)验证 Bearer 并复查数据库会话、账号状态和强制改密标志。指定邀请的接收 API 也要求登录。每次请求结束就释放身份，业务服务在实际操作时再核对岗位、文件、权限、版本和邀请。
4. **交付与追溯。** 网关禁用原始请求日志和代理缓存，关闭上传与响应缓冲。表单和单件大小由应用统一限制。应用的同步请求记录覆盖进入应用的身份拒绝。业务审计按操作记录已进入业务判定的允许、拒绝或失败。两者可用服务器生成的请求号关联。TLS 握手拒绝和网关直接拒绝未进入应用，不能计作业务审计。

## 在干净副本复验

按[验证说明](verification.md#从干净副本开始)完成前端构建及 Maven 依赖准备，确认本机检测引擎已就绪。下列三项应分别保留结果。网关脚本读取该副本的 `frontend/dist`，在临时目录重新打包后端，启动实际 Nginx 和 Java。它不会调用外部模型或连接已保留的业务库。

```sh
./verify.sh backend
python3.12 -IB backend/local/nginx/check_gateway.py
python3.12 -IB backend/local/nginx/check_gateway.py --minio
```

- 网关验收用可信 HTTPS 客户端核对真实首页和 JS、同源取图、无凭据拒绝、刷新轮换与退出。以四个合成账号的临时刷新会话为起点，上传大于 1 MiB 的合成文本，先验证无权拒绝，再提交申请、批准、逐字节取件、撤销直接授权、独立邀请取件、撤销分享和短期授权自然到期。按请求号逐笔核对同步应用记录，并以审计身份查询四次直接下载的结果。
- `--minio` 另查数据库版本来源和桶内唯一对象的编号、密文长度，验证本地没有副本、匿名读取对象返回 403。对象服务与应用之间使用本机回环连接并传输应用加密后的正文。浏览器和网关之间、网关和 Java 之间的 TLS 证据不延伸到该存储连接。
- 两种模式都只输出脱敏 JSON。比较时核对 `backendSha256`、`frontendSha256`、`gatewaySha256` 和 `storage.provider`。联合演练的脚本摘要额外包含 MinIO 启动辅助脚本。只有验证条件全部满足且本轮临时资源已回收，才会输出 `status=passed` 和 `cleanupVerified=true`。
- 这里的客户端会实际读回文件字节，不代替浏览器执行 Vue、人工识别验证码、终端保存文件、网关压力测试或生产环境的合规评估。密码登录、强制改密和禁用已有会话另由 `RolePolicyHttpTests` 与 `ContentSecurityTests` 通过真实过滤链和隔离 MySQL 核对。
