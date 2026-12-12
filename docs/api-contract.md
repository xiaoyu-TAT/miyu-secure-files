# 密屿 · 接口文档

版本 0.2.11。业务规则以 [密屿业务规格](./business-analysis.md) 为准。接口前缀为 `/api/v1`，本机业务地址为 `https://localhost:8443`。导入 [openapi.yaml](./openapi.yaml) 可查看 84 项操作的请求、响应、字段与错误结构，含规划操作。应用已接通文件授权、指定收件人分享、本机分级建议、按文件权限的团队知识库和校园公开资料库。

## 页面与接口

下表路径均相对于 `/api/v1`。末列使用 OpenAPI 的 `operationId`，可直接在导入后的接口中搜索。

| Figma / 浏览器入口 | 请求与行为 | 关联操作 |
| --- | --- | --- |
| 08 登录 / `#login` | 账号或邮箱登录，读取当前身份，续期、退出、密码重置 | `login`、`getProfile`、`refreshSession`、`logout`、`requestPasswordReset`、`confirmPasswordReset` |
| 01 工作台、13 侧栏收起 / `#home` | 角色范围统计、最近文件、全局搜索 | `getDashboard`、`listFiles` |
| 02 全部文件、10 移动列表、11 搜索无结果 / `#files` | 文件名或所有者查询，文件范围、目录、类型、密级、排序、分页，创建目录、收藏、重命名和移动 | `listFiles`、`createFolder`、`setFavorite`、`updateFile`、`copyFile`、`trashFile` |
| 09 上传文件 | 获取允许类型和大小，逐件 multipart 提交，独立处理各件成功或失败 | `getFileCapabilities`、`uploadFile` |
| 03 文件预览 / 文件详情 | 读取元数据，再按响应能力请求预览或下载，查询或恢复版本，发起并查询完整性校验 | `getFile`、`previewFile`、`downloadFile`、`listVersions`、`uploadVersion`、`downloadVersion`、`restoreVersion`、`startIntegrityCheck`、`getIntegrityCheck` |
| 06 安全分享、07 分享已创建 / `#shares` | 搜索可邀请成员，创建链接，查看或撤销分享、单独撤销受邀成员 | `listDirectoryUsers`、`createShare`、`listShares`、`getShare`、`revokeShare`、`revokeShareInvitation` |
| 分享接收页 / `#s/{id}` | 查询状态，验证身份或口令，获取短期凭证后读取内容 | `inspectShareLink`、`redeemShareLink`、`previewSharedFile`、`downloadSharedFile` |
| 12 权限不足、04 权限管理 / `#access` | 申请访问、查看状态、批准或驳回、维护直接 ACL | `requestAccess`、`listAccessRequests`、`getAccessRequest`、`decideAccessRequest`、`listAcl`、`createAcl`、`deleteAcl` |
| 04 权限管理的成员、部门、角色选项卡 | 管理组织账号，分配角色，维护部门和功能权限 | `listUsers`、`createUser`、`getUser`、`updateUser`、`resetUserPassword`、`listDepartments`、`createDepartment`、`updateDepartment`、`deleteDepartment`、`listRoles`、`createRole`、`updateRole`、`listPermissionCatalog` |
| 回收站 / `#trash` | 列表、恢复、永久清理 | `listTrash`、`restoreTrash`、`purgeTrash` |
| 05 审计日志与告警 / `#audit`、`#alerts` | 日期和业务条件过滤、查看详情、导出 CSV、处理告警 | `getAuditSummary`、`listAuditEvents`、`getAuditEvent`、`exportAuditEvents`、`listAlerts`、`getAlert`、`updateAlert` |
| 安全策略 / `#policy` | 查询和更新策略 | `getSecurityPolicy`、`saveSecurityPolicy` |
| 个人设置 / `#profile`、`#activity` | 资料、外观、修改密码和个人活动 | `getProfile`、`updateProfile`、`changePassword`、`listMyActivity` |

Figma 中“企业 SSO”是示意入口。MVP 采用账号或邮箱、密码和图片验证码，SSO 集成保留为后续扩展。“搜索文件名称、内容或所有者”在 MVP 收敛为文件名和所有者匹配。分享水印按预览产物渲染，下载能力单独授权。

## 通用约定

| 项目 | 约定 |
| --- | --- |
| 身份 | 登录、刷新返回短期 JWT。受保护接口使用 `Authorization: Bearer <accessToken>`。刷新凭证通过同源 HttpOnly Cookie 轮换。浏览器端合并并发刷新，续期失败返回登录页。 |
| 浏览器边界 | 取验证码、刷新、退出要求同源 Origin，登录在提供 Origin 时校验。来源不符合返回 403 FORBIDDEN。刷新 Cookie 限定 Secure、HttpOnly、SameSite=Lax 和 /api/v1/auth。工作台限制向其他来源提交表单，关闭相机、麦克风及定位，API 响应禁止缓存。 |
| 会话变更 | 退出、禁用、强制改密和权限收回时，由服务端重新校验当前会话与授权。改密成功后清除旧会话。 |
| 结构 | 字段使用 camelCase，枚举使用大写。ID 为字符串，时间为带时区的 ISO 8601，接口以 UTC 输出，界面按 Asia/Shanghai 显示。大小以字节计。 |
| 分页 | `page` 从 1 起，`size` 默认 20，最大 100。响应为 `{items,page,size,total}`。空结果是 HTTP 200 且 `items: []`、`total: 0`。 |
| 空值 | 如文件夹的 `sizeBytes`、`mediaType`，明确标注可空。PATCH 字段缺省表示保留原值。明确传入 `parentId: null` 表示根目录。 |
| 成功响应 | 读取为 200，创建为 201，异步受理为 202，无响应体为 204。预览、下载和导出返回其二进制表示及 `Content-Disposition`，失败返回 JSON 错误。 |
| 错误响应 | `{code,message,requestId,details}`。前端按 `code` 展示对应状态，`requestId` 用于日志关联。 |
| 多文件和批量 | 每个文件独立调用上传、删除或恢复接口。页面应逐项呈现结果及失败重试。上传进度来自客户端传输，只有收到 201 后才显示入库成功。 |

## 关键业务示例

### 文件上传与列表

`GET /files?scope=ALL&q=方案&page=1&size=20` 仅返回当前调用者可查看的文件。指定 `parentId` 限定直接子项。传 `scope=FAVORITES` 或 `RECENT` 读取个人视图。保留页面筛选条件后可使用当前查询重新读取。

`POST /files` 使用 `multipart/form-data`，字段为 `file`、`securityLevel` 以及可选的 `parentId`、`requestApplicantId`。首版验收落在个人根目录。允许内容与后缀均匹配的 PDF、TXT、PNG、JPEG、DOCX、XLSX、PPTX 和常规 ZIP。默认单文件 20,000,000 字节，每账号 200,000,000 字节，包括回收站和历史版本的原文长度。超出单件大小返回 `413 FILE_TOO_LARGE`，类型不符合返回 `415 FILE_TYPE_BLOCKED`，账号超配额返回 `422 QUOTA_EXCEEDED`。前端通过 `GET /file-capabilities` 读取 `maxUploadBytes`、`quotaBytes`、`allowedExtensions` 和仅能附件下载的 `attachmentOnlyExtensions`。

DOCX、XLSX、PPTX 和 ZIP 的文件详情标记为 `previewAvailable=false`。有查看权时请求预览返回 `415 PREVIEW_UNSUPPORTED`。下载始终同时验证 `VIEW` 和 `DOWNLOAD`，获准后返回原始字节及 `Content-Disposition: attachment`，并记录 `FILE_DOWNLOAD`。服务端对 ZIP 仅检查有界目录，对 Office 额外匹配包声明、内部主文档关系和根元素。

文件及邀请分享的预览、下载在授权通过后读取原件。找不到原件返回 `503 FILE_CONTENT_MISSING`，存储读取出错返回 `503 FILE_CONTENT_UNREADABLE`，原件与登记长度不一致、未通过认证或摘要校验返回 `503 FILE_INTEGRITY_FAILED`。用户可将响应中的 `requestId` 提供给平台管理员，管理员可据此核对日志和本次操作的 `FAILURE` 审计。授权未通过的请求沿用原访问拒绝规则。

### 上传分级建议

具备个人根目录上传资格的账号可调用 `POST /file-classification-suggestions`。请求体只包含以下其中一个字段：

- `sample` 选择固定模拟场景，例如 `{"sample":"CONFIDENTIAL_RECORD"}`。来源是 `LOCAL_MOCK`。能力字段为 `classificationDemoAvailable`。
- `fixtureId` 选择本机模型的内置 TXT，例如 `{"fixtureId":"PUBLIC_NOTICE"}`。来源是 `LOCAL_MODEL`，返回 `modelVersion` 与 `expiresAt`。能力字段为 `localClassificationEnabled`。`GET /file-classification-fixtures/{fixtureId}` 只载入该合成文件，分析需要用户另行点击。

两条路径的 `status` 均为 `AVAILABLE` 或 `UNAVAILABLE`，同时返回建议密级、固定说明和请求号。不可用时建议密级为 `null`，本机模型不切换到模拟或远端。推理输入仅来自应用内置合成 TXT，最多 2,048 字节，单次模型执行限时 8 秒。普通文件不进入建议请求。

上传继续显式提交确认后的 `securityLevel`。同一账号的一次建议最多关联一次成功上传。本机模型建议的 `classificationRequestId` 还需在 120 秒内且与相同合成 TXT 字节匹配。不可关联时返回 422 `CLASSIFICATION_REFERENCE_INVALID`，可重新分析或手动确认后上传。最终密级由上传接口独立校验，随后按原有分享策略判定。

审计员可用建议请求号联查 `CLASSIFICATION_SUGGESTION` 与 `FILE_UPLOAD`。建议事件记录状态、固定原因代码和有效期，内部使用合成枚举复核上传关联。成功上传记录确认密级。审计与日志均不保存推理输入或原始输出。

### 合成知识库摘取式问答

显式启用演示后，`GET /knowledge-bases` 只返回当前登录账号可进入的预设知识库。无范围资格或未启用时返回空数组。列表不含文件或版本信息。

日常工作台的团队资料范围为 `campus-team`。已发布校园公开资料使用 `hutb-public`，旧版独立报销小样仍使用 `reimbursement-demo`。

`GET /knowledge-bases/{scopeId}/topics` 在日常团队与校园范围返回当前可查资料的数组，每项包含 `topic`、`title`、`question`、`fileId`、`versionId`。团队目录需通过现行文件查看权及版本校验，校园目录只包含目前已发布的版本。已获范围资格但没有可查资料时返回空数组，无阅读资格返回 404。前端按此数组计算主题和数量，选择示例可填入提问框。

`POST /knowledge-bases/{scopeId}/questions` 只接收 `{"question":"报销需要哪些材料？"}`。未登录返回 401，未获得范围资格或范围不存在返回 404，权限或数据源不可用返回 503。有效请求同步返回一份 JSON。现行权限及来源版本经复核后，`ANSWERED` 返回至多三条短答复与一份文件／版本引用。无依据或处理中来源失权时，`INSUFFICIENT_EVIDENCE` 返回空的 `answer` 和 `citations`，同时将 `retrieval` 与 `generation` 置为 `NONE` 和 `NOT_RUN`。

| 字段 | 有答复时的取值 |
| --- | --- |
| `retrieval` | `SEMANTIC` 表示本机句向量实际召回，`LEXICAL` 表示使用词法匹配 |
| `mode` | `EXTRACTIVE` 表示摘取，`GENERATED` 表示通过生成适配器返回了符合结构的答复 |
| `generation` | `DISABLED` 表示关闭生成，`FALLBACK` 表示未取得可用生成答复并已摘取回退，`LOOPBACK_STUB` 表示本机替身，`DEEPSEEK` 表示真实接口 |

生成层只接收已复核的一份内置合成资料的短条目、一个本轮编号和允许的合成问题。真实模式还须命中显式获准的问句及条目。输入超限、额度用完或配置无效时沿用 `FALLBACK`，由本机摘取已授权的条目。引用文件名和版本号由应用在发布事务中查询并填入。范围列表的 `mode` 保留默认的 `EXTRACTIVE`，页面按每轮字段显示实际模式。

引用通过现有文件入口打开，仍按打开时的文件权限判断。只有审计员可按 `requestId` 查询 `KNOWLEDGE_QUESTION`。审计保留状态、范围及实际发布时复核通过的文件与版本编号。没有发布答复时 `knowledgeSources` 为空。

### 校园公开资料知识库

本机演示还可开放独立的 `hutb-public` 范围。`GET /knowledge-bases` 返回当前身份能读取或管理的范围，`canRead` 与 `manage` 独立。校园问答沿用单轮 `questions` 契约。条目引用中的 `fileId` 为校园资料编号。打开 `GET /knowledge-bases/hutb-public/sources/{documentId}/versions/{versionId}` 时重新核对查看权与当前发布版本，失权、移出或旧版本统一返回 404。

校园本机检索匹配当前已发布版本的标题、示例问法和事实，支持已收录事项的常见同义表达。显式年份或具体办理细节缺少证据时返回 `INSUFFICIENT_EVIDENCE`，`answer` 与 `citations` 均为空。开启本机句向量时，只对已通过证据筛选的候选辅助排序。

启用校园本机语言模型后，先复核选出的资料版本，模型只接收问题及该份资料的标题和编号事实。成功时 `generation=LOCAL_MODEL`、`mode=EXTRACTIVE`，`answer` 是按模型选择排序的已发布原句。模型超时、不可用或未能选出有效条目时，返回已有依据的摘取内容并标记 `FALLBACK`。应用负责组装引用，并在返回前再次复核成员权限和资料版本。

校园页面每次提问都提交本地检索和公开网页搜索，即使知识库已经匹配。提交前提示用户仅询问公开信息，服务端会将清洗后的搜索词发给 DeepSeek。网页找到后再请求联网摘要。各步骤均使用本地 HTTPS 和同一个 `{"question":"校园网"}` 结构。

| 路径（均为 `POST`） | 行为 |
| --- | --- |
| `/knowledge-bases/hutb-public/questions?localOnly=true` | 只查本地。引用可带来源日期 `publishedAt`。已有同步调用省略此参数并接收可选 `web` |
| `/knowledge-bases/hutb-public/web-results` | 执行或复用公开网页搜索。`FOUND` 返回可立即展示的 `citations`，每条含 `title`、`url`、可用时的 `publishedAt` 和 `snippet`。`answer` 为空字符串 |
| `/knowledge-bases/hutb-public/web-summary` | 使用服务端已校验链接格式的短期网页缓存。`ANSWERED` 返回摘要和摘要引用的网页。模型失败或无法基于摘要答复时仍返回 `FOUND` 和网页。整理接口不会自动执行新的搜索 |

`SKIPPED` 表示清洗后缺少可搜索文字，`NO_OFFICIAL_SOURCE` 表示没有可展示的公开网页，`UNAVAILABLE` 表示该步骤不可用。这三种状态的答复及引用为空。各步骤都复核成员权限和可能关联的本地版本。对外搜索从用户输入移除链接、凭据、联系信息和内部标识，其他可搜索内容均可进入公开搜索。摘要请求另外使用短网页摘要及临时序号。知识库正文、引用和账号信息留在本机。工作台分开标注知识库来源与联网来源，引用使用新标签页打开。

管理员在 `/knowledge-bases/hutb-public/management` 查看资料状态及合成成员。其下的 `POST /import` 同步已配置的本机清单，`PUT /sources/{documentId}/versions/{versionId}` 接收 `published`，`PUT /members/{accountId}` 接收 `enabled`。普通上传与分享不会进入此范围。请求结构及响应见 [OpenAPI](openapi.yaml)。

### 分享链接和接收页

`POST /shares` 的请求示例。示例以 2026-12-04 为发起日。实际请求按发起时间计算有效期。

```json
{
  "fileId": "3101",
  "audience": "INVITED",
  "inviteeIds": ["2002"],
  "permission": "PREVIEW",
  "expiresAt": "2026-12-08T06:30:00Z",
  "maxAccessCount": 2,
  "watermark": true
}
```

本机仅启用 `INVITED`，必须指定企业内有效员工。有效期须晚于当前时间且在 7 天内。省略 `maxAccessCount` 表示次数不限。所有分享接口都要求企业登录，包括路径带 `/public/shares` 的接收端点。创建返回 201 和 `url`，完整链接只显示一次。浏览器入口采用 `/s#<linkToken>`，登录后检查状态，再提交 `POST /public/shares/{linkToken}/sessions`。配置口令时校验 `password`，身份或口令失败不扣次数。成功兑换计一次，返回的凭证最长 5 分钟，并绑定当前企业登录会话。

创建者在 `GET /shares` 和 `GET /shares/{shareId}` 查看有效期、兑换次数、邀请状态和终止原因。创建者可以撤销整条分享或单个邀请。应用内手动交付链接，分享功能没有邮件发送入口。

| 场景 | 响应与页面反馈 |
| --- | --- |
| 身份或口令未通过 | 403 `SHARE_AUDIENCE_DENIED` 或 `SHARE_PASSWORD_INVALID`，提示重新验证 |
| 额度已经用尽 | 新兑换返回 410 `SHARE_UNAVAILABLE`，`details.status=EXHAUSTED`。未失效的既有凭证仍可访问 |
| 已兑换后预览或下载 | 企业登录凭证和 `X-Share-Ticket` 同时必需。每次核验凭证及其接收人、分享状态、文件和策略。凭证失效时 401 `INVALID_SHARE_TICKET`，仅预览的分享请求下载时 403 `DOWNLOAD_NOT_GRANTED` |
| 链接已到期、被撤销、文件回收或策略拦截 | 拒绝新兑换和内容读取，返回 410 `SHARE_UNAVAILABLE`。`details.status` 依次区分 `EXPIRED`、`REVOKED`、`UNAVAILABLE` |
| 格式不支持预览 | DOCX、XLSX、PPTX、ZIP 的仅预览创建或预览请求返回 415 `PREVIEW_UNSUPPORTED`。配置下载时可交付原件附件。其他格式的分享预览只返回生成的 PNG |

分享的创建、兑换结果、预览、下载和主动撤销分别写审计。用 `shareId`、`targetId` 与 `requestId` 联查，`actorId` 对应当前会话的接收人或操作人。原始链接令牌、完整 URL、访问凭证、口令和口令哈希不入审计。本机审计列表仅向具备审计读取权限的账号开放。创建者失权和受邀人撤销分别按业务规格第 7 节判定。

创建或维持仅预览分享需要创建者的 `VIEW` 与 `SHARE`；含下载时另需 `DOWNLOAD`。每项权限按所有有效来源合并判断。到期或撤销导致任何一项失效时，服务端持久保存终止状态，拒绝新兑换和旧凭证。响应为 410 `SHARE_UNAVAILABLE`、`details.status=REVOKED`、`details.reasonCode=CREATOR_PERMISSION_LOST`。恢复权限后需创建新分享。创建者管理接口可读 `revocationReason`，系统记录 `SHARE_AUTHORITY_LOST` 并关联文件、分享及可归因的 ACL。终止须在权限恢复前确定，不能等到有人打开旧链接才首次计算缺口。

接收者的直接 ACL 和受邀分享分别管理。文件授权撤销保留独立的有效邀请。分享创建者通过 `DELETE /shares/{shareId}/invitees/{inviteeId}` 撤销特定邀请，204 且重复调用幂等。仅影响该成员的新兑换及已发凭证，其他受邀成员保持原判定。已撤邀请的凭证读取返回 403 `SHARE_INVITATION_REVOKED`；新兑换也拒绝，分享整体已失效时由 410 表示。创建者可查 `invitations[].revokedAt`，审计使用 `SHARE_INVITATION_REVOKED` 并关联接收人。撤销邀请不删除接收者的文件 ACL。


### 访问申请、审批与授权状态

授权闭环使用文件申请入口和企业账号身份。上传时可发送可选的 `requestApplicantId`，首版只允许上传者指定一名符合资格的在职企业员工。使用后，通过该成员的身份校验只获得申请资格。所有者凭响应中的文件 ID 生成申请入口，正式页面可以是 `/files/{fileId}`，浏览器原型使用 `#file/{fileId}`。无需为此增加接口。受控文件的读写仍按业务规格判定。该字段只向所有者回显，其他账号读取文件详情时为 `null`。

`GET /access-requests?scope=MINE` 可传 `fileId`（UUID）与 `status`，在当前登录人的申请中筛选并分页。不存在的文件与没有本人记录的文件均返回成功空页；省略 `fileId` 沿用原列表。`scope=REVIEW` 仍需审批权限，该范围不接受 `fileId`（400）。

`GET /file-capabilities` 返回可选只读字段 `approvalDefaultDays`。省略批准截止时间时，服务端从决定时刻起按此天数计算授权截止。现行值为 7 天。兼容旧服务时，页面提示“按服务端默认期限”。

| 场景／责任角色 | 服务端判定和 API 响应 | 页面反馈 | 审计动作及关联 |
| --- | --- | --- | --- |
| 所有者上传并指定申请人 | `POST /files` 通过校验返回 201。保存文件、所有者和指定账号，不附带 ACL | 展示文件与申请入口 | `FILE_UPLOAD` 携带文件 ID 和指定账号 |
| 可申请的员工尚无授权 | `GET /files/{fileId}` 返回 403 `ACCESS_REQUESTABLE`，`details.reasonCode=NO_GRANT`，给出 `requestablePermissions`。未认证为 401 | 受限提示与申请入口，列表不显示该文件 | `FILE_VIEW`、`DENIED`、`NO_GRANT` |
| 非指定或目标不可发现 | 文件、版本及申请入口统一返回 404。响应省略文件名、权限和存在性细节 | 文件不可见，无申请按钮 | 仅在获授权审计域记录判定及必要关联 |
| 员工提交、重复提交 | `POST /files/{fileId}/access-requests` 首次 201。同一账号、文件和动作已有待审时返回 409 `REQUEST_PENDING`，带 `details.accessRequestId`。仅有查看权可按 `permissions=["DOWNLOAD"]` 申请升级 | 创建后查看申请状态，重复定位原申请。获批前下载仍被服务端拒绝 | `ACCESS_REQUEST_SUBMITTED` 或 `ACCESS_REQUEST_DUPLICATE`，带申请和目标关联 |
| 管理员批准 | `POST /access-requests/{requestId}/decisions` 仅申请人以外的有权管理员可对待审执行，200。事务中写入 ACL 及审批结论。保留原申请权限 | 显示已批准和授权生效 | `ACCESS_REQUEST_APPROVED`，关联文件、申请、ACL、审批人和员工 |
| 管理员驳回或重复处理 | 驳回 200 `REJECTED`，理由必填，无新增 ACL。重复 409 `REQUEST_DECIDED`，保留首次结果。文件或账号变化导致无法审批时 409 `STATE_CONFLICT` | 驳回时可读理由，重复时提示已处理 | `ACCESS_REQUEST_REJECTED` 或 `ACCESS_DECISION_DUPLICATE`，审核理由仅保存在申请 |
| 管理员试图批准或驳回本人申请 | 403 `SELF_APPROVAL_FORBIDDEN`，不改变申请与 ACL | 本人申请不显示审批表单，提示由其他有权管理员处理 | `ACCESS_SELF_APPROVAL_DENIED`，关联申请及操作人 |
| 获批读取与下载 | 具有 `VIEW` 返回 200。下载还需 `DOWNLOAD`，仅查看时下载返回 403 `DOWNLOAD_NOT_GRANTED` | 显示有效操作，仅查看时隐藏下载。旧入口发起下载时仍重新检查 | `FILE_VIEW`、`FILE_DOWNLOAD` 或 `FILE_VERSION_DOWNLOAD`，通过时记录授权来源 |
| 授权到期 | 服务端当前时间达到 `expiresAt` 时该 ACL 无效。若仍可披露且缺少其他有效授权，返回 403 `ACL_EXPIRED` | 历史审批仍为已批准，授权已到期。具资格者可重新申请 | 新的拒绝事件使用 `DENIED`、`ACL_EXPIRED`，保留 ACL 和申请关联 |
| 所有者或显式获授本文件 `MANAGE_ACL` 者撤销直接 ACL | `DELETE /files/{fileId}/acl/{aclId}` 返回 204。对同一条已撤销授权重复操作仍为 204，保留首次审计。重新读取时如缺少其他有效来源且目标可披露，返回 403 `ACL_REVOKED` | 授权详情及申请历史显示已撤销。独立分享邀请需另行管理，已下载副本无法远程收回 | `ACL_REVOKED` 成功，之后读取 `DENIED`、`ACL_REVOKED` |

调试请求可用 `{"permissions":["VIEW","DOWNLOAD"],"reason":"查阅合成项目材料"}`。查看与下载一起申请时必须包含 `VIEW`。批准可发送 `decision=APPROVE` 和一个未来的 `expiresAt`，驳回用 `REJECT` 并填写 `reason`。直接授权与批准统一采用服务端授权时刻起算。省略截止时间为 7 天，最长 30 天，显式空值或不合范围返回错误。超出期限或截止时间已过返回 422 `ACL_EXPIRY_INVALID`。30 秒仅为本地原型演示。

`AccessRequest.status` 保存历史结论。`decidedBy`、`decidedAt`、`aclId`、`grantStatus` 和 `expiresAt` 用于呈现后续状态。`grantStatus` 对待审或驳回为空，对批准为 `ACTIVE / EXPIRED / REVOKED`，只描述本申请创建的授权。直接 ACL 用同一状态枚举。所有者或显式持有目标文件 `MANAGE_ACL` 者才可查看及维护该文件的直接 ACL，管理权不附带内容权限。其他有效来源仍参与判断，审批历史保留。

驳回、撤权或到期后的新申请不设冷却期。撤权后的批准生成独立的新 ACL。下载升级批准前仍需具备当前查看权，批准仅授予 `DOWNLOAD`。下载时重新判断两项权限，撤掉查看权后仅有下载 ACL 无法读取。

预览、下载及版本下载须提供 `Cache-Control: private, no-store` 并重新判定服务端角色、文件及动作。拒绝返回结构化 JSON，目标可披露时选择上述具体状态，否则统一 404。错误体的 `requestId` 对应单次调用，`details.accessRequestId` 对应业务申请。只有具备申请资格时才返回 `requestablePermissions`。

审计列表和导出都可通过 `q` 查文件、申请、授权、分享编号或请求追踪号。闭环事件记录 `actorId`、`targetId`、`subjectId`、`accessRequestId`、`aclId`、`requestId`、动作、结果、判定原因、权限、截止时间、事件时间及来源。与事件无关的字段可按契约置空，权限置空数组。日志和 CSV 不包含申请自由文本、文件正文、口令和令牌。

### 版本、回收与告警

- 新版本上传和历史恢复携带 `expectedCurrentVersionId`。服务端在同一事务中检查文件当前指针并更新，旧版本继续保留。版本号按整数递增。Figma 上的 v1.2、v1.3 是示意排版。
- `POST /files/{fileId}/integrity-checks` 返回 202 和任务 ID。前端按该 ID 查询至 `VERIFIED` 或 `FAILED`。失败生成完整性审计与告警。
- `POST /trash/{fileId}/restorations` 请求 `{}` 恢复原目录。原目录不可用时显示冲突并允许选择新目录。回收恢复不重新激活该文件被删除前创建的分享。
- `PATCH /security-alerts/{alertId}` 携带 `status` 和 `resolution`，只能由具备处置权限的管理员调用。审计员可查看告警及对应审计记录。审计导出复用列表筛选，最多同步导出 10,000 条。

## 业务错误与联调检查

| HTTP | 业务码示例 | 前端反馈 |
| --- | --- | --- |
| 400 | `INVALID_INPUT` | 标记字段，展示 `details.fields` |
| 401 | `UNAUTHENTICATED`、`INVALID_CREDENTIALS`、`INVALID_SHARE_TICKET` | 根据路由续期、登录、提示凭据错误或重新验证分享 |
| 403 | `FORBIDDEN`、`ACCESS_REQUESTABLE`、`DOWNLOAD_NOT_GRANTED`、`ACL_EXPIRED`、`ACL_REVOKED`、`SELF_APPROVAL_FORBIDDEN`、`SHARE_INVITATION_REVOKED`、`SHARE_AUDIENCE_DENIED`、`SHARE_PASSWORD_INVALID` | 显示禁止访问。仅可申请情形提供申请入口 |
| 404 | `NOT_FOUND` | 显示资源不可用 |
| 409 | `NAME_CONFLICT`、`VERSION_CHANGED`、`ALREADY_AUTHORIZED`、`REQUEST_PENDING`、`REQUEST_DECIDED`、`RESTORE_LOCATION_UNAVAILABLE` | 保留输入并刷新相关页面状态 |
| 410 | `SHARE_UNAVAILABLE` | 读取 `details.status` 显示过期、撤销、额度用尽或文件不可用 |
| 413 / 415 | `FILE_TOO_LARGE`、`FILE_TYPE_BLOCKED`、`PREVIEW_UNSUPPORTED` | 显示上传约束或替代下载入口 |
| 422 | `POLICY_BLOCKED`、`ACL_EXPIRY_INVALID`、`SHARE_EXPIRY_INVALID`、`CLASSIFICATION_REFERENCE_INVALID`、`EXPORT_LIMIT_EXCEEDED` | 按业务码提示策略限制、重新确认上传或调整导出范围 |
| 423 / 429 | `ACCOUNT_LOCKED`、`RATE_LIMITED` | 显示锁定状态或按 `Retry-After` 提示 |
| 500 | `INTERNAL_ERROR` | 说明出错的操作，给出管理员可查的请求编号 |
| 503 | `FILE_CONTENT_MISSING`、`FILE_CONTENT_UNREADABLE`、`FILE_INTEGRITY_FAILED` | 按原因提示联系平台管理员恢复原件、检查存储或核对完整性 |

联调验收可在 Apifox 或 Swagger UI 导入契约，按普通员工、管理员、审计员顺序验证。先用员工身份上传并搜索，确认无结果响应。再以同一员工申请访问受限文件，检查 403、审批前后和重复审批结果。然后创建仅预览分享，检查不在受邀范围、下载被拒和撤销后 410。最后校验并恢复旧版本，执行软删除和恢复，使用审计员身份查询导出并验证处置权限边界。实际 HTTP 响应、HTTPS、账号鉴权及专项测评依赖 Spring Boot 和测试环境实现。使用 [本地用例与测评骨架](./security-acceptance.md) 留存证据。

格式参考 [OpenAPI 3.0.3 规范](https://spec.openapis.org/oas/v3.0.3)。

## 本机角色策略、登录与审计概览

| 方法与路径（相对 `/api/v1`） | 输入、输出与权限 |
| --- | --- |
| `POST /auth/captcha` | 公开的同源取图接口。返回 `challengeId`、PNG 数据 URI `image` 和秒数 `expiresIn`（120）。图形包含四位混合字母与数字。 |
| `POST /auth/login` | 同时提交 `captchaId` 与 `captchaAnswer`。验证码大小写不敏感，缺失、错误、到期或已使用均返回 `400 INVALID_CAPTCHA`。登录尝试后需获取新图。取图与登录超出频率限制均返回 429。新客户端提交 `loginName`，可填短账号或邮箱；旧客户端仍可用 `email` 提交完整邮箱。两个字段恰选一个。去除首尾空白后，账号以英文字母或数字开头，最多 100 个字符，可包含点、下划线和连字符；邮箱最长 254 个字符。密码必填且 UTF-8 编码最多 72 字节。格式错误返回 400，无效凭据返回 401。首页可通过刷新 Cookie 恢复会话，需改密的会话进入改密页。 |
| `GET /me` | 当前账号的 `roleCodes`、同序 `roleNames`、有效 `permissions` 和 `menus`。实际知识库入口另与可访问范围取交集。 |
| `GET /role-policies` | 仅平台管理员。返回 `roles`、`permissions` 和 `menus`。菜单的 `permission` 字段指明依赖，角色条目含 `code/name/permissions/menus/version/editable`。 |
| `PUT /role-policies/{code}` | 提交完整的 `permissions`、`menus` 和已读取的 `version`。成功返回保存后的角色。未知项、重复项或依赖缺失返回 400，普通账号或编辑固定角色返回 403，角色不存在返回 404，过时版本返回 409。变更产生 `ROLE_POLICY_UPDATED` 事件，明细的 `policyRoleId/policyVersion/policyMenus` 及 `permissions` 记录当次配置。 |
| `GET /audit-summary` | 需 `VIEW_AUDIT`。返回上海当日的事件数 `todayOperations`、去重账号数 `activeActors`、拒绝数 `blockedOperations`，以及 `timeZone/from/through/days`。首末日期均包含，按上海自然日从早到晚返回七行，每行含 `date/success/denied/failure`，无事件的日期补零。点击图表后通过已有的 `GET /audit-events` 日期和处理结果条件查明细。 |

`GET /directory/users?purpose=REQUEST_APPLICANT` 供上传表单选择指定申请人，需要上传权限，仅返回本人以外有文件协作及申请能力的在职账号。省略 purpose 时沿用分享及文件协作目录。

`UPLOAD_FILES`（上传、分级建议与样例）及 `REQUEST_ACCESS`（新建访问申请）依赖 `MANAGE_FILES`。已有申请可继续查看及处理。

`MANAGE_FILES`、`APPROVE_ACCESS`、`VIEW_AUDIT`、`USE_KNOWLEDGE`、`MANAGE_KNOWLEDGE` 分别控制文件协作、审批、审计、知识库访问与校园资料维护。`MANAGE_ROLES` 和角色配置入口为平台管理员保留。文件级授权、分享受邀资格、知识库范围及审批禁止自审在对应操作继续生效。
