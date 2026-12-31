# 密屿 · 本机 Dify 问答编排

员工勾选云端辅助时，Spring Boot 先核对阅读权限、文件版本、外发审批和问题。通过后，专用 Dify 工作流才会收到最少量的脱敏材料。工作流按固定步骤选择能回答问题的片段。最终能否展示、引用哪个文件和版本，由 Spring Boot 再次核对。服务不可用时保留本机检索。业务规则见[企业检索规格](business-analysis.md)。

准备好提供商凭据和下文的离线镜像后，使用[企业入口](enterprise-start.md)的 `MIYU_ENTERPRISE_AI=true ./start.sh enterprise` 可一并启动临时编排和工作台。不要同时手动启动另一个编排进程。两家模型各自的凭据与 Dify 应用凭据不能互换，缺少所需配置时使用本机检索。

**架构图中的 Dify Agent 如何落地**　这里用 Dify 的 Workflow 应用编排一次问答。当前演示只让模型从后端已经选定的依据中挑选编号，不开放可自主调用文件工具的 Agent 应用。这样能把每次调用限定在同一份获批材料内。工作流从本机回调 Spring Boot，由 Java 检查本次许可并持有服务商凭据，再代为调用 DeepSeek。结果按原文和出处显示，用户可以核对文件与版本。答辩时可以称为“Dify 工作流编排的带出处检索”。

## 一体启动与手工启动的区别

一体入口只采用本轮启动并报告就绪的 `serve` 进程。工作台启动时会确认网关与该进程由同一个协调器启动，随后保留原进程句柄。配置检查、业务授权复核后准备发送请求时，以及收到响应后，都要确认这轮监护仍在运行。进程编号只用于确认本轮服务，不代替模型开关、私有文件检查、文件审批或单次许可。

若监护在构建期间或工作台运行中退出，即使应用凭据仍留在磁盘，后端也会回到本机检索。已经发出的内容不能追回，迟到的回执不再采用。若提示编排异常结束，按下文的 `clean` 步骤回收原目录中的会话。需要再次使用云端辅助时，请停止本轮工作台并重新运行一体入口。

手工分两个终端启动的 `gateway` 或 `https` 没有上述进程绑定。此时应用凭据残留可能使向量请求继续发出。若编排异常退出，请先停止工作台，再清理本轮会话。仅需本机检索时，不要打开 `MIYU_ENTERPRISE_AI`。

## 演示前先跑隔离检查

在已有离线 Maven 依赖的项目根目录，可以先单独核对异常降级。Python 测试使用临时进程和随机回环端口。Java 测试使用合成凭据、独立 JVM 和不联网的发送替身。两项检查都不启动真实 Dify，不使用外部模型。

```sh
python3 -IB backend/local/test_enterprise_runtime.py
mvn -o -f backend/pom.xml '-Dtest=CloudProvidersTests#managedProviderStopsWhenSupervisorDiesEvenWithKeysPresent+supervisorExitDuringAuthorizationBlocksEveryTransport' test
```

测试核对监护正常时可以启用、监护退出后已运行和新建的客户端都停止使用云端，以及授权检查过程中退出时不再发送任何一类请求。

以下真实编排检查还要求本机 Docker Desktop、Docker Compose V2 或更新版本，以及 Python 3.9 或更新版本。脚本只使用已经下载的 `langgenius/dify-api:1.11.3`、`postgres:15-alpine`、`redis:6-alpine`。缺少镜像时先由部署者按本机镜像管理方式准备，脚本不会自动拉取或更改其他服务。

```sh
python3 -IB backend/local/dify/runtime.py verify
python3 -IB backend/local/dify/verify_lifecycle.py
```

第一条命令在系统临时目录新建独立项目，入口使用随机回环端口。它短时占用 `127.0.0.1:18847` 模拟 Java 出口，必须在启动真实问答回调之前运行。若端口已被占用，检查会退出，不会向占用者发送材料。第二条命令在独立目录连续发布两次，只中断它自己启动的进程，检查正常停机、异常回收及同名文件保护。两者均不打开密屿数据库和原件，不读取已有应用凭据，也不会调用云模型。

## 与密屿联调

企业文件默认只在本机检索。只想演练工作流时运行上面的隔离检查即可。以下步骤会启用真实提供商调用。获批的普通文件可在后台发送脱敏片段用于向量化。用户选择云端辅助、问题和检索范围都通过检查时，才会发送获准的问题和候选片段。

按[本地运行指南](local-development.md)准备工作台。两个终端均从项目根目录运行，凭据放在项目外的专用目录，默认为 `~/.config/miyu/enterprise`。目录仅当前用户可访问，权限为 `0700`。不要将密钥值放进命令行、项目目录、环境变量、截图或日志。

| 文件名 | 用途与来源 |
| --- | --- |
| `DEEPSEEK_API_KEY` | DeepSeek 问答服务的私有凭据，单独存放为普通文件，权限 `0600` 或 `0400` |
| `SILICONFLOW_API_KEY` | 向量服务的私有凭据，另存为普通文件，权限 `0600` 或 `0400` |
| `DIFY_APP_KEY` | 本轮工作流自动创建并清理，权限 `0600`。不要预先创建或从其他 Dify 应用复制 |

本轮[出站配置](../backend/src/main/java/com/miyu/backend/search/ProviderExchange.java)和[响应检查](../backend/src/main/java/com/miyu/backend/search/CloudProviders.java)固定使用以下两项。接收方或模型变化时要同步更新[处理策略版本](../backend/src/main/java/com/miyu/backend/search/EnterpriseModels.java)，重新申请许可并重建相关索引。业务工作台不接受浏览器指定第三方地址。

| 任务 | 服务和模型 | 只接收 | 验证重点 |
| --- | --- | --- | --- |
| 生成文档或问题向量 | SiliconFlow · `BAAI/bge-m3` | 检查并脱敏的获批片段，或本次获准的问题 | 向量为 1,024 维，批量结果按编号复位，数目、维度或数值异常时拒用 |
| 从已有依据中选择段落 | DeepSeek · `deepseek-flash` | 经检查的问题和最多 8 个脱敏候选段落 | 仅接受编号，最多选 3 个。越界、重复或附带自由文本时不采纳 |

以上名称说明程序构造的请求。本机隔离检查不验证真实提供商能否开通相应模型、余额或价格。服务不可用时工作台保留本机检索。

在第一个终端启动编排服务。已有同名应用密钥或正在运行的会话会导致启动停止，脚本不会覆盖。

```sh
python3 -IB backend/local/dify/runtime.py serve
```

等出现“Dify 已就绪”后，在第二个终端显式启用企业云端辅助。只运行 `serve` 不会打开后端开关。

```sh
MIYU_ENTERPRISE_AI=true ./start.sh gateway
```

- 若要检索存放在 MinIO 里的原件，须先按[私有存储指南](minio.md)启动原桶，在上述命令中同时指定原来的 `MIYU_MINIO_ENV_FILE` 路径。仅启动 Dify 和网关不能读取尚未接入的存储。日常演示推荐使用一体入口。
- 若使用直连 HTTPS，可将 `gateway` 换成 `https`。两种模式均由[启动脚本](../backend/local/run-jar.sh)设置 `jdk.httpclient.redirects.retrylimit=1`、`jdk.httpclient.disableRetryConnect=true` 并清空 `jdk.httpclient.HttpClient.log`。缺少任一凭据、单次请求设置不符或开启了 HTTP 调试日志时，企业检索继续在本机运行。
- 自定义私有目录时，第一条启动命令在 `serve` 后加 `--home` 和项目外的绝对路径。第二条启动命令用 `MIYU_ENTERPRISE_AI_HOME` 指向同一目录。该变量只传目录路径。三个文件分别存放，不使用符号链接。
- Spring Boot 固定请求 `http://127.0.0.1:18981/v1/workflows/run`，Java 回调固定使用 `127.0.0.1:18847`。联调时须留出这两个端口。`--port` 只用于独立演练，无法改变 Java 请求地址。对本机仅发布工作流的 POST 入口，控制台、历史记录与文件接口保持内部可见。
- 每次启动均在空白实例内创建临时管理员，导入[工作流 DSL](../backend/local/dify/selection.yml)，发布应用并生成新的 `DIFY_APP_KEY`。后端在准备请求时重新检查私有文件。
- 该应用只需自己的 Dify 应用密钥。DeepSeek 和向量服务由 Java 统一管理。不向 Dify 传递提供商密钥、云端地址或真实文件编号。不要将此 DSL 导入共享的 Dify 环境运行，单独导入不会带上此处的网络限制与转发校验。
- 演示结束先停止工作台，再在编排窗口按 Control-C。脚本回收本轮容器、网络和临时凭据，保留两份提供商凭据和后来替换的同名文件。演示默认最长三小时，独立容器另有四小时的运行时限。系统休眠会影响计时，退出演示后应主动关闭。
- 若启动进程意外中断，恢复本机 Docker 服务后用下列命令回收，再运行 `serve`。自定义了目录时，`clean` 应带相同的 `--home`。尚有前台进程看管时它拒绝清理。脚本只识别本轮私有状态、随机项目名及标签，不执行全局清理。

```sh
python3 -IB backend/local/dify/runtime.py clean
```

如果提示专用会话目录内有额外文件，脚本会保留它们和恢复记录。请只移开自己确认的额外文件，保留 `.miyu-dify-session/state`，再对同一私有目录执行 `clean`。若清理在最后一步中断，重试可移除空的会话目录。没有有效状态时，脚本不会猜测应删除的 Docker 项目或凭据。

## 一次请求经过哪些检查

1. 后端向本机入口提交 Dify 应用身份，`user` 固定为 `miyu-retrieval`，`response_mode` 只允许 `blocking`。输入只有脱敏问题 `question`、按顺序排列的片段 `evidence` 和当前请求的一次性许可 `permit`。问题最多 512 字，证据是最多 8192 字的 JSON 数组字符串，含 1 至 8 项非空字符串。许可为 43 位 URL 安全字符。文件、其他字段、空值和非法长度在入口拒绝。
2. Dify 在独立应用内验证应用密钥，运行开始、条件、HTTP、条件和结束节点。空证据不进入 HTTP 节点。此流程没有通用工具、代码执行、检索插件或模型自行决定地址的能力。
3. Dify HTTP 节点只能经内部代理向 `http://host.docker.internal:18847/choose` 发送一次纯文本许可。代理仅接受在途请求的许可，重新构造请求，不转发调用者身份、问题、片段、Cookie 或其他请求头。Java 在本机回环接收，复核该许可与原批准材料后决定是否调用模型。连接及发送各限 2 秒，节点读取限 15 秒。超时后不能重试消费同一许可。
4. 回调只接受成功状态和一个 `matches` 字段。编号从 1 开始，不得超过本次证据范围，最多 3 个且不能重复。按模型顺序返回。空数组表示没有找到依据。转发器核对实际回调与 Dify 输出完全相符后，在 `data.outputs.selection` 返回 JSON 字符串，如 `{"matches":[1,3]}`。失败时不透传错误正文。模型不能补充来源、自由撰写答案或返回下载地址。
5. 后端还要核对编号、来源、当前版本和阅读资格，复用本次已批准的片段展示证据。前端无权直接访问 Dify 或代替服务器决定某个编号对应哪份资料。

## 数据和留存边界

[专用 Compose](../backend/local/dify/compose.yaml) 的 Dify API、PostgreSQL 和 Redis 只连接私有网络。PostgreSQL 与 Redis 是 Dify 的短时运行组件，企业账号、文件权限和审计仍由密屿的 MySQL 承载。Dify 不挂载原件、应用配置、模型密钥或其他应用的存储。只有[转发器](../backend/local/dify/relay.py)同时连接内部网络和用于本机回调的桥接网络。固定目的地由代码限制，桥接网络本身没有提供面向任意程序的出站防火墙。

Dify 的流程记录可能包含问题、脱敏片段、一次性许可、节点输入输出和候选编号。它们独立于密屿的操作审计。在会话存续期间，能管理本机 Docker 的人员可能读取这些记录。容器关闭 Docker 日志驱动，数据库、缓存和 Dify 文件目录均使用内存盘。正常结束或执行本次清理会释放这些存储。内存盘可能受系统交换区、虚拟机快照和管理员操作影响，不能据此承诺物理擦除。

本方案用于单机演示。内部 HTTP 限于同机回环、Docker Desktop 与私有网络，员工使用的工作台仍通过 HTTPS 连接 Spring Boot。生产部署还需独立运维权限、经过验证的传输保护与出站网络策略、运行记录留存治理及主机交换区管理。

## 隔离验收范围

| 检查 | 可复验结果 |
| --- | --- |
| 部署 | 新建 Dify 1.11.3 实例，自动导入 DSL、发布工作流和生成临时应用密钥。验证密钥权限、日志驱动、内存盘、网络和唯一回环端口 |
| Dify 分支 | 容器内直连工作流，空证据数组只执行开始、条件和结束三个节点，不进入 HTTP 节点 |
| 正常响应 | 升序和逆序编号、无匹配、输入长度边界、故障后再次请求共 5 组，各回调一次并返回 200 |
| 入站拒绝 | 空问题、空数组、空许可、超长问题、过多片段、混合类型、附带文件、错误调用方、错误密钥和控制台访问共 10 组，回调均为零次 |
| 回调拒绝 | 许可失效、越界、重复、布尔值和额外字段共 5 组。各回调一次，返回 502，无候选数据 |
| 生命周期 | 正常退出回收、重启轮换密钥、拒绝重叠启动和运行中清理、意外中断后回收、保留后来替换的同名文件、保留额外文件并在移开后继续清理 |

以上是本机真实 Dify 的编排与受限转发检查。回调由合成服务应答，不代表真实模型效果、供应商可用性或企业权限判断已通过这组检查。

部署方式参照 [Dify 1.11.3 部署定义](https://github.com/langgenius/dify/blob/1.11.3/docker/docker-compose.yaml)、[服务 API](https://docs.dify.ai/en/api-reference/guides/get-started)和 [HTTP 请求节点](https://docs.dify.ai/en/use-dify/nodes/http-request)。隔离边界参照 [Compose 网络](https://docs.docker.com/reference/compose-file/networks/)和 [Docker 内存盘](https://docs.docker.com/engine/storage/tmpfs/)。
