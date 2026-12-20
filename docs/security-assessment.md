# 密屿本地安全专项测评报告

## 当前版本的验证范围

2026 年 12 月 20 日，Java 21、Spring Boot 4.1.4、MySQL 8.4.13、迁移 V19。使用独立库、合成账号与临时证书。具体构建、测试计数与重跑步骤见[验收记录](security-acceptance.md)。

| 验证对象 | 观察结果 | 如何复核 |
| --- | --- | --- |
| 读取和审计 | 五个正文入口均验证证书和主机名，42 次请求中 14 次交付，28 次拒绝且未返回正文。68 条预定事件逐一匹配 | [同文件双版本](../backend/local/recovery/journey.py) |
| 写入准入 | 正常首版、换版、从旧版恢复均成功。测试标记分别置于文本、压缩包和新版中，三次返回 422 | [真实 HTTPS 和本机引擎](../backend/local/assessment/scan_transport.py) |
| 故障处理 | 对三个写入入口分别模拟策略拒绝与引擎不可用，六次均未改变文件状态，审计区分拒绝和故障 | [受控判定](../backend/local/assessment/scan_examples.py) |
| 备份和恢复 | 损坏快照被拒，完整恢复保留所有历史事件和原有失效状态 | [两次独立演练](recovery-drill.md) |
| 接口及页面 | 预设控制复核覆盖 66 项已接入操作、13 个 HTTPS 页面与 5 个静态资源。534 条响应中 522 条来自 MockMvc，12 条来自 HTTPS | [接口契约](api-contract.md) |

以上为本机抽样结果。不同批次的请求、断言和测试方法各有计数单位。独立整站漏洞扫描和人工渗透测试未执行，整站高危、中危修复率均为未测。依赖整改另见[分类台账](remediation-register.md)。

## 历史批次

> 这份记录针对 2026 年 12 月上旬的构建。企业工作台、历史版本、回收与告警等变更见[本轮规则](business-analysis.md#11-企业文件协作增量规则2026-12-20)和[最新验收记录](security-acceptance.md)。

**在限定的本机合成样本内，四个正文入口的传输、逐次授权和业务审计均通过。** 24 个拒绝响应未交付正文。恢复演练证实撤权在恢复后仍然生效。另对 144 个第三方依赖版本做了离线公告核对，匹配 0 条。整站尚无独立漏洞测评和人工渗透测试结果，高危和中危修复率均未测。

| 项目 | 范围 |
| --- | --- |
| 时间与版本 | 2026-12-12，接口 0.2.11，数据库 V1–V11。源码 SHA-256 和分组计数见[补测结果](security-evidence/backend-extended-2026-12-12.json)及[首轮记录](security-evidence/backend-2026-12-12.json) |
| 环境 | Mac，JDK 21，Spring Boot 4.1.3，MySQL 8.4.13，独立 Docker 卷、随机本机端口、临时 CA 和私有文件目录 |
| 方法 | 业务规则和源码对照、JUnit、MockMvc、真实 HTTPS 客户端、合成响应 Firefox 回归、独立库恢复。本机自动化复验，未进行独立签验 |
| 样本 | 权限矩阵用 1 个 TXT 版本及所有者、申请人、审批人、审计员。真实 HTTPS 另建合成账号和文件。恢复另用 1 个版本和 2 笔申请 |
| 计数 | 补测启用 MySQL，后端回归 221 项、真实 HTTPS 专项 4 项全部通过，失败、错误、跳过均为 0。首轮为 191 项和 2 项，按批次分列。一次测试中的 30 次读取不另计入方法数 |

## 1. 四个正文入口

[业务验收口径](business-analysis.md#61-安全需求与验收口径2026-12-12)约定预览与下载分别统计。检查已实现的当前版本交付接口，排除规划的历史版本下载、普通文件详情、知识库问答和静态资源。下表来自 [ContentSecurityTests](../backend/src/test/java/com/miyu/backend/security/ContentSecurityTests.java)。测试使用真实拦截器、会话、业务服务与数据库，用受控时钟推进授权时间。该组的 HTTPS 标志由 MockMvc 设置。

| 入口 | 允许 | 已登录拒绝 | 匿名拒绝 | 读取合计 | 业务审计匹配 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 文件预览 | 2 | 4 | 1 | 7 | 6/6 |
| 文件下载 | 1 | 5 | 1 | 7 | 6/6 |
| 受邀分享预览 | 2 | 5 | 1 | 8 | 7/7 |
| 受邀分享下载 | 1 | 6 | 1 | 8 | 7/7 |
| **合计** | **6** | **20** | **4** | **30** | **26/26** |

**允许判定**　直接 TXT 预览和两条下载路径返回与原件一致的字节。分享预览为可解码的 PNG。检查响应类型、附件方式和禁止缓存策略。

**拒绝判定**　逐次比对 HTTP 状态、结构化错误、字段范围和请求编号。错误响应不带附件头，不含原件标记或其 Base64 表示。4 次匿名请求在拦截器终止，其余每次读取均按请求编号只匹配一个事件。核对动作、结果、操作者、对象、原因、权限、时间、来源、申请、授权及分享编号。

| 编号 | 预期 | 实测与边界 |
| --- | --- | --- |
| SEC-01 | 文件正文加密，受损时不交付 | 1/1 份矩阵样本通过独立 AES-256-GCM 认证解密、关联数据、长度、摘要和原件比对。另测密文损坏 1 次、登记长度错误 2 次，均为 503 完整性失败 |
| SEC-02 | 四入口可信 HTTPS，明文不交付 | 4/4 经临时 CA 和主机名验证，实际协商 TLS 1.3。另用无效占位符发送 4 次无凭据明文请求到 HTTPS 端口，均返回 400，无文件或会话凭据。未关闭 TLS 1.2 |
| SEC-03 | 每条路径有服务端判定和正反用例 | 4/4，通过。审计员无额外正文权限，只获预览的分享不能用直接下载权限替代 |
| SEC-04 | 拒绝时交付正文为零 | 0/24。包含 4 次匿名拦截和 20 次已登录拒绝 |
| SEC-05 | 预定读取审计字段完整 | 26/26，包含 6 次成功和 20 次拒绝。本项不代表所有业务事件的覆盖率 |
| SEC-06 | 到期边界拒绝 | 4/4。直接入口返回 403，分享入口返回 410。独立服务用例还核实同一下载在截止前 1 微秒成功、到点拒绝 |
| SEC-07 | 撤销对应授权后拒绝 | 6/6。撤销单人邀请、直接查看权、整条分享各测预览和下载。另一条独立有效路径仍能读取 |
| SEC-08 | 高危修复率 100% | **整站未测**。依赖版本未匹配到高危公告，依赖范围修复率不适用 |
| SEC-09 | 中危修复率 ≥95% | **整站未测**。依赖版本未匹配到中危公告，依赖范围修复率不适用 |
| SEC-10 | 新库保留正文、授权和历史审计 | 1/1 个恢复场景通过。损坏快照认证失败、未输出 SQL，目标库 0 张表。完整快照恢复后保留 10 条审计，再追加 3 条。[演练步骤和边界](recovery-drill.md) |

[真实传输测试](../backend/src/test/java/com/miyu/backend/security/SecurityTransportDrill.java)通过真实会话服务建立合成身份。四入口传输场景使用所有者和受邀人，补测另加审批人。验证码和登录控制分别由 MVC 测试覆盖。本轮没有操作日常账号，也没有把明文占位请求当作已登录传输测试。

### 1.1 从授权到撤销的真实 HTTPS 补测

在同一份合成 TXT 上，创建账号会话、上传、申请、审批和撤权调用业务服务。四次下载经真实 HTTPS 访问同一个资源，均验证 TLS 1.3。表中每次请求有不同的服务端请求编号。匿名请求在身份检查处结束，未出现虚构的业务主体。

| 访问时机 | 实际 HTTP 结果 | 正文 | 精简请求记录 | 文件下载审计 |
| --- | --- | --- | --- | --- |
| 未登录 | 401，UNAUTHENTICATED | 无 | 匹配 | 无 |
| 指定申请人尚未获批 | 403，ACCESS_REQUESTABLE | 无 | 匹配 | 拒绝 |
| 审批人批准查看及下载 | 200 | 与原件逐字节一致 | 匹配 | 成功 |
| 所有者收回该唯一授权 | 403，ACL_REVOKED | 无 | 匹配 | 拒绝 |

这组与 30 次权限矩阵分别计数。四项 HTTPS 测试合计有 14 次请求进入应用，其中 8 次 200、3 次 400、1 次 401、2 次 403。运行器校验归档日期、字段数、固定分组、方法、请求编号的格式与唯一性、状态分布。另四次明文占位请求由容器拒绝，不进入应用。跨日切换、目录与文件权限、错误分支见[请求事件测试](../backend/src/test/java/com/miyu/backend/filter/ApiEventFilterTests.java)。

### 1.2 正文、隐私与恢复补测

| 验收对象 | 实际结果 | 证据边界 |
| --- | --- | --- |
| [存储组件与上传策略](../backend/src/test/java/com/miyu/backend/storage/EncryptedStorageCoverageTests.java) | 9 个允许扩展名各写入同一内容两次，9 组随机数与密文分别不同。另测 1、15、16、17、65,535、65,536、65,537、20,000,000 字节。26/26 个正常对象通过独立认证解密、长度、摘要、关联数据及应用读回检查 | JPG 和 JPEG 为同一媒体类型。26 份对象属于存储层，数据库登记仍按 SEC-01 的 1 个版本另计 |
| 受损对象和尺寸限制 | 7 个异常夹具均报完整性失败。空文件和超限文件均被上传策略拒绝 | 分别检查密文、标签、登记长度、摘要、随机数、存储标识、密钥。拒绝结果来自服务组件 |
| 人员选择与登录前说明 | 真实 HTTPS 下申请人、收件人两类选择器均只返回 id 和 name，未返回自己。桌面与移动端可在提交前阅读隐私说明，键盘或按钮关闭后焦点恢复，无额外提交 | [受控页面测试](../frontend/local/verify-homepage.mjs)使用合成接口。知情提示不能代替处理依据或真实行权渠道 |
| [权利、留存、恢复](privacy-operations.md) | [12 项通过](security-evidence/privacy-drill-2026-12-12.json)，每组各 4 项。校验身份和主体、期限及冻结、旧副本恢复前重放处置决定 | 仅内存合成数据，未删除业务库记录。真实数据库的恢复演练另见 SEC-10 |

### 1.3 运行制品核对

[打包复验](security-evidence/package-2026-12-12.json)使用补测同一后端源码的临时副本、独立 MySQL 和临时 CA。以本机启动器运行新 JAR，健康状态 UP。HTTPS 返回的首页及五个静态资源与构建逐字节一致。匿名查询本人信息得到 401，请求编号与当天唯一的精简事件一致，归档权限为 0600。对照当日 OSV 输入，包内 65 个库的摘要集合一致，前端锁文件摘要一致。没有将这次一致性核对计为再次扫描。

## 2. 安全编码对照和复查

按 [OWASP ASVS 5.0.0](https://asvs.owasp.org/) 的[控制条目](https://github.com/OWASP/ASVS/blob/master/5.0/docs_en/OWASP_Application_Security_Verification_Standard_5.0.0_en.json)选取与本轮功能有关的检查点。表中的编号用于定位，不表示整个条款、章节或等级全部通过。

| 风险与参考 | 代码复核 | 验证结果 |
| --- | --- | --- |
| 数据库查询，V1.2.4 | [FileRepository](../backend/src/main/java/com/miyu/backend/repository/FileRepository.java) 绑定输入，排序和范围由固定分支选择 | [真实 MySQL](../backend/src/test/java/com/miyu/backend/repository/WorkflowQueriesTests.java) 验证含单引号、下划线、百分号的名称按字面筛选。同名他人文件不返回，两个未知结构选项均为 400 |
| 页面输出，V1.2.1 | [KnowledgeWorkspace](../frontend/src/components/KnowledgeWorkspace.vue) 使用文本插值，文件响应使用 sandbox | [Firefox 合成响应](../frontend/local/verify-sharing-knowledge.mjs) 验证本地答复、网页标题、摘录及摘要四类文本均原样显示，无额外标记节点 |
| CSRF 与会话，V3.3、V7 | [来源检查](../backend/src/main/java/com/miyu/backend/config/LocalWebConfiguration.java) 与 [Cookie 属性](../backend/src/main/java/com/miyu/backend/controller/SessionController.java) | [会话回归](../backend/src/test/java/com/miyu/backend/security/RolePolicyHttpTests.java) 验证刷新和退出各两种来源拒绝，共 4 次 403，均未设置新 Cookie。同源刷新成功，旧凭据失效，退出后访问和续期返回 401 |
| 本机进程，V1.2.5 | [本地分类器](../backend/src/main/java/com/miyu/backend/ai/classification/LocalTextClassification.java) 固定程序及独立参数，清空继承环境，样例通过标准输入传入 | 真实 HTTPS 载入内置样例成功，未登记样本名、未知枚举和多余字段共 3 次返回 400。本轮不启动外部模型 |
| 文件校验，V5、V11 | [文件存储](../backend/src/main/java/com/miyu/backend/storage/PrivateFileStorage.java) 和 [格式校验](../backend/src/test/java/com/miyu/backend/storage/ArchiveUploadFormatTests.java) | 受损文件与长度错配拒绝，旧版附件和配额回归通过。未做恶意文件检测 |
| 权限与日志，V8、V16 | [文件授权](../backend/src/main/java/com/miyu/backend/security/FileAccessPolicy.java)、[分享](../backend/src/main/java/com/miyu/backend/service/impl/ShareServiceImpl.java)、[审计授权](../backend/src/main/resources/db/migration/afterMigrate.sql) | 四入口结果见第 1 节。[数据库验证](../backend/src/test/java/com/miyu/backend/MySqlFoundationTests.java) 确认应用账号不能修改或删除审计 |
| 数据最小化 | [搜索词处理](../backend/src/main/java/com/miyu/backend/ai/campus/CampusSearchTerms.java)、[外发说明](security-design.md) | 11 项搜索词测试通过。Firefox 验证校园提问前说明外发与风险、输入时无查询，清洗无结果时不请求摘要。团队分支单列。未调用真实外部模型 |

## 3. 工程整改与漏洞修复率

本轮记录了下列工程问题。没有独立严重度认定，不能将它们直接计为高危或中危漏洞。

| 编号 | 修改前的可观察结果 | 修改内容 | 本轮复测 |
| --- | --- | --- | --- |
| FIX-01 | 元数据长度与正文不符时，原服务未按完整性错误拒绝，新增断言失败 | 正文读取核对版本字节数与密文长度，原有 GCM 和摘要校验保留 | 直接下载、分享下载均返回 503 并写失败审计。无权者仍只得到权限提示，校正长度后原件可读 |
| FIX-02 | 响应策略缺同源表单限制和设备权限声明，新增断言失败 | 增加同源表单策略，关闭摄像头、麦克风和定位 | 登录前拒绝响应的策略断言通过。四类真实交付的文件沙箱策略仍生效 |
| FIX-03 | 原校园问答缺少接收方与清洗局限的提交前说明，旧构建未通过新断言 | 针对校园和团队分支提供不同说明，关联输入框的可访问描述 | 隔离 Firefox 在 320 像素下检查告知位置、输入及提交，复验通过 |

FIX-01、02 的定向复测包括 8 项文件流程、5 项会话与角色及 4 项查询测试，共 17 项，均通过。这些用例已计入后端回归。FIX-03 使用新构建复验。问题与修复位置见上表对应的源文件及自动用例。

### 第三方依赖公告核对

2026-12-12 20:28（北京时间），使用 OSV-Scanner 2.7.1 的[离线模式](https://google.github.io/osv-scanner/usage/offline-mode/)读取本地 Maven 和 npm 公告库。输入仅为两份组件清单。核对工具输出中的包名和版本，逐项匹配输入，JSON 与表格两次运行均正常退出。[脱敏统计](security-evidence/dependencies-2026-12-12.json)保留运行包、清单和两份公告库的 SHA-256、数据时间及退出码。

| 范围 | 输入及一致性检查 | 版本数 | 公告匹配 |
| --- | --- | ---: | ---: |
| 后端 | 从 Spring Boot 制品的 `BOOT-INF/lib` 生成 CycloneDX 清单。每个库的 SHA-256 与本机实际运行包内的对应库一致 | 65 | 0 |
| 前端 | 与本次构建使用的 `frontend/package-lock.json` 逐字节相同，包含开发依赖，排除根项目 | 79 | 0 |

此结果仅适用于表中版本和当时的公告库，不覆盖自有业务代码、运行配置或独立人工测评。

### 修复率判定

同一严重度内先去重，再用已修复、复测通过且已关闭的数量除以确认问题总数。仅提交修复、接受风险、待复核或复测失败均不计入分子。依赖核对无匹配项，分母为零，修复率记为“不适用”。整站主动扫描、人工渗透和独立签验尚未开展，整站分子、分母和修复率均记为“未测”。后续记录至少包含问题号、严重度依据、影响、版本、修复措施、证据位置、复测人和关闭日期。

[复算台账](remediation-register.md)保留测评与复测证据的关联要求。[当前结果](security-evidence/remediation-2026-12-12.json)与复算一致。15 项统计规则测试通过，要求实际达到两档修复目标时检查返回 1，表示现有证据不能确认达标。模拟台账不作为应用测评证据。

## 4. 复现与剩余范围

从项目根目录执行。需要 Docker Desktop、JDK 21、Python 3.12、OpenSSL、本机已有 Maven 依赖、项目 MySQL 镜像及前端依赖。Firefox 依赖目录准备方式见 [本地运行指南](local-development.md#浏览器验收)。

```sh
python3 backend/local/security_check.py --json
python3 backend/local/recovery/drill.py
python3 -I -B backend/local/privacy/drill.py
python3 -B -m unittest discover -s backend/local/assessment -v
python3 -B backend/local/assessment/remediation.py --check
npm --prefix frontend run build
node frontend/local/verify-sharing-knowledge.mjs
node frontend/local/verify-file-workspace.mjs
node frontend/local/verify-homepage.mjs
node frontend/local/verify-role-workspaces.mjs
```

执行四个页面脚本前为当前终端设置 `MIYU_PLAYWRIGHT_DIR`。本轮使用 Playwright 1.65.2 和隔离 Firefox，四份脚本都通过，使用受控接口响应。前端构建通过类型检查，产物为 `index-BTkVN3On.js` 和 `index-3c82oaWC.css`。OpenAPI 解析得到 84 个唯一操作，99 个不同的本地引用均可解析，未按 84 项计算实现覆盖率。

[本地运行器](../backend/local/security_check.py) 只复制后端源码和构建文件。使用随机数据库项目、端口及临时证书，必需测试类缺失、失败或跳过均返回非零状态。JSON 仅包含时间、版本、源码摘要、测试计数和请求状态分布。摘要覆盖后端 pom.xml 和 src，不能代表前端或运行器版本。原始输出、临时密钥和应用数据不进入报告。

剩余工作包括独立人工核验、实际漏洞分级与复测、正式部署的日志保留、数据库介质与密钥托管验证。上传暂存区、数据库字段和服务器备份均不能由合成文件加密率推断。对真实企业数据的适用性、应急和保留决策见[安全设计](security-design.md)。本报告不构成生产上线批准或法律合规认证。
