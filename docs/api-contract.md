# 密屿 · 接口文档

版本 0.4.0。业务规则以 [密屿业务规格](./business-analysis.md) 为准。接口前缀为 `/api/v1`，本机工作台地址为 `https://localhost:8443`。导入 [openapi.yaml](./openapi.yaml) 可查看 117 项操作的请求、响应、字段与错误结构，含规划操作。应用已接通文件授权、指定收件人分享、本机分级建议和湖南工商大学知识库。

## 页面与接口

下表列出本机 HTTPS 工作台已接入的 91 项契约操作（2026-12-31）。另有 26 项标记为 `planned`，其中包括暂停开发的四个问答轮次操作。首列是浏览器页面，后文 API 路径均相对于 `/api/v1`。可按 `operationId` 检索 OpenAPI，再到[控制器目录](../backend/src/main/java/com/miyu/backend/controller/)核对方法。企业文件按当前文件权限检索，与「湖南工商大学知识库」分开处理。

| 工作台入口 | 请求与行为 | 已接入的 operationId |
| --- | --- | --- |
| 搜文件内容、核对来源及处理状态 | 遵守读取权限，云端需要另外批准 | `queryEnterpriseFiles`、`resolveEnterpriseSource`、`getIndexStatus`、`rebuildIndex` |
| 云端处理 | 申请、查询、审核与停止 | `requestAiProcessing`、`listAiReviews`、`decideAiReview`、`withdrawAiReview` |
| 本人归档与销毁审批 | 核对版本、取回或申请销毁，个别清除失败可以重试 | `downloadArchive`、`requestDestruction`、`listDestructionReviews`、`decideDestruction`、`retryDestruction` |
| 登录、个人资料与改密 | 取验证码、登录、读取身份、续期、退出、修改密码 | `createLoginCaptcha`、`login`、`getProfile`、`refreshSession`、`logout`、`changePassword` |
| 协作提醒 | 查询本人可申请的交接、待审、近期授权变化和将到期的文件 | `getDashboard`、`listRequestNotices` |
| 文件工作台 `/employee` | 获取上传限制、选择人员、上传至本人目录、检索与汇总可查看的文件 | `getFileCapabilities`、`listDirectoryUsers`、`uploadFile`、`listFiles`、`getWorkspaceSummary` |
| 个人空间与快捷入口 | 创建目录、查询路径、重命名与移动、收藏 | `createFolder`、`folderPath`、`updateFile`、`setFavorite` |
| 版本与回收站 | 添加、下载与恢复版本，核对两版 XLSX，回收、查询与恢复文件 | `listVersions`、`uploadVersion`、`downloadVersion`、`restoreVersion`、`trashFile`、`listTrash`、`restoreTrash` |
| 文件校验与告警 | 提交与跟踪校验，查询及处置告警 | `startIntegrityCheck`、`getIntegrityCheck`、`listAlerts`、`getAlert`、`updateAlert` |
| 上传时的分级建议 | 载入内置样例、对实际上传内容作本机判断 | `loadLocalClassificationFixture`、`suggestFileClassification`、`assessFileLevel` |
| 文件详情 `/files/{fileId}` | 读取详情、预览或下载当前版本，按人复核授权与本人发出的邀请，新增及撤销个人授权 | `getFile`、`previewFile`、`downloadFile`、`listAcl`、`getFileAccessSummary`、`createAcl`、`deleteAcl` |
| 我的申请 `/employee?tab=requests`、审批工作台 `/admin` | 从文件入口申请或撤回，查本人记录或审批队列，批准或驳回 | `requestAccess`、`withdrawAccessRequest`、`listAccessRequests`、`getAccessRequest`、`decideAccessRequest` |
| 文件审批 | 申请分享或降低密级，查看本人记录或待审批队列，决定或撤回 | `requestShareReview`、`requestLevelReview`、`listFileReviews`、`decideFileReview`、`withdrawFileReview` |
| 保留与归档 | 读取及设置本人文件的保留期限、查本人归档 | `getFileRetention`、`setFileRetention`、`listArchives` |
| 收到的邀请 | 只取本人仍可领取的分享，依照原领取流程使用 | `listReceivedInvitations` |
| 我的分享 `/shares` | 创建、查询、撤销整条分享或单人邀请 | `createShare`、`listShares`、`getShare`、`revokeShare`、`revokeShareInvitation` |
| 分享接收页 `/s` | 登录后检查邀请、领取凭证并使用分享 | `inspectShareLink`、`redeemShareLink`、`previewSharedFile`、`downloadSharedFile` |
| 角色与权限 `/settings/roles` | 对照并维护已有角色的功能权限与菜单 | `listWorkspaceRolePolicies`、`previewWorkspaceRolePolicy`、`saveWorkspaceRolePolicy` |
| 审计概览与事件检索 | 查七日统计、按条件分页查事件或导出脱敏 CSV | `getAuditSummary`、`listAuditEvents`、`exportAuditEvents` |
| 湖南工商大学知识库 `/knowledge/hutb-public` | 查询授权范围、可读目录，提交单轮问题 | `listKnowledgeBases`、`listReadableKnowledgeTopics`、`askKnowledgeQuestion` |
| 库内问答来源 | 查看来源版本、查询公开网页、整理摘要 | `getHutbKnowledgeSource`、`searchCampusWebPages`、`summarizeCampusWebPages` |
| 库内资料与成员管理 | 查看状态、同步资料、管理发布版本及阅读成员 | `listHutbManagement`、`syncHutbCorpus`、`publishHutbSourceVersion`、`changeHutbReadMembership` |

### 企业文件流程（0.3.0）

本节适用于新建与换版操作，覆盖下文早期演示规则。用户身份只从登录会话取得。网关以同源 HTTPS 暴露下列路径，Nginx 和 Spring Security 均不提供绕过服务端文件复核的下载路径。

- `POST /file-level-advice` 接收 multipart 的 `file`，按实际类型、大小、配额和本机扫描结果判断，不保存原文。支持的 UTF-8 文本最多 64 KiB。返回建议、依据类别、模型标识和可为空的相似度得分。未能分析时返回 `UNAVAILABLE` 和原因，允许人工确认。写入独立复核，首传过低返回 422 `CLASSIFICATION_REVIEW_REQUIRED`。换版和历史恢复遇到升密须重新提交 `confirmedSecurityLevel`，未确认返回 409 `LEVEL_CONFIRMATION_REQUIRED` 和 `details.suggestedSecurityLevel`。提交新密级时同时带上表单打开时的原密级 `expectedSecurityLevel`，缺少原密级返回 400 `INVALID_INPUT`。即使版本号未变，原密级不再匹配也返回 409 `VERSION_CHANGED`，刷新后须重新确认。密级升高会同步撤销旧协作。存储写入失败返回 503 `FILE_STORAGE_UNAVAILABLE`。
- 公开、内部分享仍用 `POST /shares`，误将机密文件直发返回 422 `SHARE_REVIEW_REQUIRED`。机密文件用 `POST /share-reviews` 提交 `{share: ShareInput,reason}`。高度机密禁止分享。申请降级用 `POST /files/{fileId}/classification-reviews`，仅所有者可对已保存版本提交，并须传回原版本和原密级 `expectedSecurityLevel`，任一变化都返回 409 `VERSION_CHANGED`。两种申请成功均为 201，含独立审批编号，不签发任何凭证。相同申请人的操作号不得重复创建。
- `GET /file-reviews?scope=MINE|RECENT|PENDING|DECIDED&page=1&size=5` 按当前会话范围查询。只有 `MINE` 可传本人 `operationId` 核对发起记录。受文件功能限制的 `RECENT` 与提醒共用近七天本人结果条件，按处理时间倒序。主管的 `PENDING` 只列可审单据。仅 `DECIDED` 必须附 `reviewId`，按当前审批权限和本人决定者编号精确核对原单，未处理、他人处理与不存在均返回空页。非待审查询会在无当前查看权时隐藏文件名。字段混用返回 400。负责人以 `POST /file-reviews/{reviewId}/decisions` 作出决定，传 `decision`、`expectedCurrentVersionId` 和可选 `comment`，驳回必填理由。不得自审或审批发给自己的分享。待审单内容不可改，批准前复核版本、密级、期限及持续资格，批复只生效一次。发起人可 `DELETE /file-reviews/{reviewId}` 撤回待审单。过期和已失效内容不得再批准。主管仅为审批查看目的和范围，不能通过审批编号读取正文。
- `GET /workspace/invitations` 仅向本人列出可领取的新邀请。用 `inbox.` 加分享编号作为已登录领取路径的 `linkToken`，与原始链接独立。站内编号不授予访问权。先核对收件人，再按原 `/public/shares/{linkToken}` 流程查条件、领取、预览、下载。口令单独传递，收件列表无文件名或口令。机密分享不交付原始链接。提醒增加待我审批的文件单、七天内本人批复和收到的有效邀请计数，不显示他人待办。
- `GET /files/{fileId}/retention` 读本人保留设置。更新以 `PUT` 明确传所见版本、修订号和 `retentionUntil`，传空值取消未来计划。到期归档后仅保留本人只读目录 `GET /workspace/archives`。分享和文件各有期限。收件人站内邀请及领取前检查的 `expiresAt` 是原分享截止与文件保留截止的较早者。调整保留期不改写分享或审批单原截止，不延长已签发凭证。审批、邀请、归档列表默认每页 5 条，上限 100。
- 审计详情的 `fileReviewId` 可为空，检索条件 `q` 输入已存在的完整文件审批编号时，优先仅匹配该编号，不混入恰好同名的文件或人员。CSV 列表保持不变，申请用途和审批意见只在有权办理的申请中显示。
- `DOWNLOAD_VOLUME` 告警的账号、命中窗口秒数及次数来自三类成功下载。预览、失败、拒绝不计入。处置沿用告警修订号，不影响文件隔离或文件授权。

### 协作提醒

`GET /dashboard?view=SUMMARY|DETAIL` 新增外发与销毁待审数 `pendingAiReviews`、`pendingDestructions`，排除本人和不可办理的单。按当前会话和同一业务时刻 `asOf` 查询。默认 `SUMMARY`，两组数组为空，提供本人收到的有效邀请数 `receivedShares`、本人七天内的文件申请结果数 `reviewUpdates`、待我处理的分享和降级申请数 `pendingFileReviews`、本人可申请的交接数 `availableRequests`、待我审批 `pendingReviews`、72 小时内到期的文件数 `expiringFiles` 和最近七天有更新的文件数 `recentUpdates`。`DETAIL` 另按最早失效、最近更新各返回至多五个文件，`at` 分别表示实际失效时刻和结果发生时刻。`requestId` 仅审批结果非空。计数采用完整范围，按文件去重。前端不得将链接视作访问凭证。

`MANAGE_FILES` 与 `FILES` 菜单共同决定交接、到期和访问申请提醒，站内收件和本人文件审批结果要求 `MANAGE_FILES` 以及 `FILES`、`SHARES` 中至少一个入口，`APPROVE_ACCESS` 与 `APPROVALS` 控制待我审批。隐藏一组时其数量置零、明细为空。两项功能均无返回 403，未登录 401，未知视图 400。无外部推送、已读标志或历史消息表。

### 从交接直接申请

- `GET /workspace/request-notices?page=1&size=5` 按上传时间倒序、同刻文件编号升序返回本人的 `{items,page,size,total}`。默认第 1 页、每页 5 条，范围 1–100，页码越界返回空页，非法参数 400。未登录 401，缺少 `MANAGE_FILES`、`REQUEST_ACCESS` 中任一项或不可见 `FILES` 菜单时返回 403。身份只从会话取，不提供指定账号或按文件探测的接口。提醒摘要和详情的 `availableRequests` 在本组不可见时均为 0。
- 只取当前指定给本人且仍有待办的在用文件。每项仅含 `fileId`、`versionId`、`ownerName`、`ownerCode`（成员号）、`createdAt`、`previewAvailable`。不出现文件名、正文、密级、所有者账号 ID、其他人员或存储信息。交接号显示文件编号末八位，只供双方核对。计数和分页使用同一可见范围，未提交交接不计入申请历史或待审统计。历史文件不会创建新提醒。
- 从交接调用 `POST /files/{fileId}/access-requests` 时，除 `permissions`、`reason` 外必须提交该项的 `noticeVersionId`。原有从文件页发起的申请省略该字段，仍须通过原资格与动作规则。显式传入空值、空字符串或非法 UUID 返回 400 `INVALID_INPUT`。在交接路径复核本人、菜单和文件资格后锁内比较版本，版本变更返回 409 `VERSION_CHANGED`，待办已失效返回 409 `STATE_CONFLICT`，不可发现的文件为 404。重叠待审保留 409 `REQUEST_PENDING` 与本人申请编号；任一所申动作已有直接权限时仍为 409 `ALREADY_AUTHORIZED`。重复待审时用 `details.accessRequestId` 核对原单，不以较新的记录代替。失效后刷新列表，不自动提交。首次成功使用原 201 回执并在同一事务内结束待办。
- 其他成员得到授权不会清除本人的交接。指定成员另获直接查看权、成功提交、换版和回收均结束交接，恢复不重发。隐藏入口与清除待办不同。普通链接、已提交的申请记录和单独的指定分享保持各自规则。

### 规划中的操作

以下 22 项及暂停实施的 4 项问答轮次操作（共 26 项）在 OpenAPI 中标记为 `x-implementation-status: planned`。这些操作仅保留设计，不计入可运行功能。

| 设计范围 | 规划中的 operationId |
| --- | --- |
| 登录与个人设置 | `requestPasswordReset`、`confirmPasswordReset`、`updateProfile`、`listMyActivity` |
| 文件复制、永久清理 | `copyFile`、`purgeTrash` |
| 组织账号、部门与角色管理 | `listUsers`、`createUser`、`getUser`、`updateUser`、`resetUserPassword`、`listDepartments`、`createDepartment`、`updateDepartment`、`deleteDepartment`、`listRoles`、`createRole`、`updateRole`、`listPermissionCatalog` |
| 安全策略、审计详情接口 | `getSecurityPolicy`、`saveSecurityPolicy`、`getAuditEvent` |

## 通用约定

| 项目 | 约定 |
| --- | --- |
| 身份 | 登录、刷新返回 15 分钟有效的 JWT。工作台按默认值建立 8 小时的登录会话。登录接口支持传入 `rememberMe=true` 将会话设为 7 天，当前工作台未提供该选项。受保护接口使用 `Authorization: Bearer <accessToken>`。刷新凭证通过同源 HttpOnly Cookie 轮换。浏览器端合并并发刷新，续期失败返回登录页。 |
| 浏览器边界 | 取验证码、刷新、退出要求同源 Origin，登录在提供 Origin 时校验。来源不符合返回 403 FORBIDDEN。刷新 Cookie 限定 Secure、HttpOnly、SameSite=Lax 和 /api/v1/auth。工作台限制向其他来源提交表单，关闭相机、麦克风及定位，API 响应禁止缓存。 |
| 会话变更 | 退出、禁用、强制改密和权限收回时，由服务端重新校验当前会话与授权。改密成功后清除旧会话。 |
| 结构 | 字段使用 camelCase，枚举使用大写。ID 为字符串，时间为带时区的 ISO 8601，接口以 UTC 输出，界面按 Asia/Shanghai 显示。大小以字节计。 |
| 分页 | `page` 从 1 起，`size` 默认 20，最大 100。响应为 `{items,page,size,total}`。空结果是 HTTP 200 且 `items: []`、`total: 0`。 |
| 空值 | 如文件夹的 `sizeBytes`、`mediaType`，明确标注可空。文件 PATCH 操作将缺省字段视为保留原值，`parentId: null` 表示根目录。 |
| 成功响应 | 读取为 200，文件、申请和分享创建为 201，无响应体为 204。预览和下载返回二进制内容及 `Content-Disposition`，失败返回 JSON 错误。 |
| 错误响应 | `{code,message,requestId,details}`。前端按 `code` 展示对应状态。响应头 `X-Request-Id` 与错误体 `requestId` 对应同一次调用，可与[精简请求记录](privacy-operations.md)和相关业务审计核对。 |
| 上传结果 | 每次请求只上传一件。多选时工作台逐件提交，收到 201 和对应文件编号后确认入库。确定失败项才可单独重试。断线、超时、服务异常或无效回执应核对本人文件，不重放整组。 |

## 关键业务示例

### 文件上传与列表

`GET /files?scope=ALL&q=方案&page=1&size=20` 仅返回当前调用者可查看的文件。`q` 匹配文件名或所有者显示名，`parentId` 限定直接子项。`MINE` 限本人所有，`SHARED` 限他人通过直接授权提供的可读文件，不含仅凭邀请领取的文件。`DEPARTMENT` 在可读范围内进一步限制部门。`FAVORITES` 取本人仍可查看的收藏项，`RECENT` 取成功预览或下载的记录，`ACCESSED_DESC` 按最近一次成功读取的时间降序排列。

首次上传、上传新版本和将旧版恢复为新版本均必须先经本机 ClamAV。仅明确通过后允许继续解析、写入。检测拒绝为 `422 FILE_THREAT_DETECTED`，技术失败为 `503 FILE_SCAN_UNAVAILABLE`，两者均未写入。审计保留原操作名及同名原因码，结果分别为 `DENIED`、`FAILURE`。恢复前须先核对历史版本完整性。原请求字段及成功响应不变。

`POST /files` 使用 `multipart/form-data`，必填 `file`、`securityLevel`，可选 `requestApplicantId` 和 `classificationRequestId`。省略 `parentId` 上传至个人根目录，也可指定本人有效目录。无权目录与不存在的目录均返回 `404 NOT_FOUND`。允许内容与后缀均匹配的 PDF、TXT、PNG、JPEG、DOCX、XLSX、PPTX 和常规 ZIP。默认单文件 20,000,000 字节，每账号 200,000,000 字节，按未永久清理文件的全部保留版本的原文长度计量。超出单件大小返回 `413 FILE_TOO_LARGE`，类型不符合返回 `415 FILE_TYPE_BLOCKED`，账号超配额返回 `422 QUOTA_EXCEEDED`。前端通过 `GET /file-capabilities` 读取 `maxUploadBytes`、`quotaBytes`、`allowedExtensions` 和仅能附件下载的 `attachmentOnlyExtensions`。

多选使用相同的 `POST /files`，每次只传一份原件，独立记录密级和可选申请人，不复用 `classificationRequestId`。单件 `409 NAME_CONFLICT` 可改名后重新提交，禁止自动覆盖。`408`、5xx、连接中断及无效回执视为结果待核对。队列与个人目录用 `GET /files?scope=PERSONAL&q=…` 在原位置核对，子目录带原 `parentId`。其他入口的单件核对进入本人上传范围 `MINE`。文件名最长 255 个 UTF-16 代码单元，检索词 `q` 最多 180 个。超长名称按完整字符截取查询前缀，保留原始全名与位置用于核对。同名文件只作为候选项。批量操作没有新的服务器端任务、状态存储或额外权限。

文件列表与详情均返回当前账号的 `viewUntil` 和 `downloadUntil`。授权截止为 UTC 时间点，不含截止瞬间。先按文件和账号排除已撤销及已到期记录，对两项动作各取最长有效期。`viewUntil` 为当前查看截止，`downloadUntil` 取查看与下载两值中较早者，缺一项即为空。以上非空截止及 72 小时提醒均与文件保留截止取早。目录、所有者的固有权限和没有对应授权时返回 `null`。以 `permissions` 判断可用操作，不能从空截止推断无限期。该快照不包含邀请、其他账号的授权记录或口令。客户端按上海时间展示。

`GET /files/{fileId}` 在所有者视角保留 `requestApplicantId`，仅在对应成员仍启用且有文件与申请功能时额外给出 `requestApplicant`（`id`、`name`、`memberCode`）。该摘要只为核对交付对象，不含邮箱。列表不填充摘要，非所有者的两个字段均为 `null`。打开申请入口时仍按会话复核资格。

工作台对已返回的预览页仅做本地缩放。翻页仍以同一类预览请求逐页读取，不缓存其他页。关闭后再次打开仍由服务端核对。

普通文件预览校验 `VIEW`。PDF 按页生成 PNG，TXT、PNG、JPEG 直接返回原始字节。普通下载接口另查 `DOWNLOAD`，此限制无法阻止用户保存已经收到的预览内容。受邀分享通过独立入口预览，所有支持的格式均返回生成的 PNG。

DOCX、XLSX、PPTX 和 ZIP 的文件详情标记为 `previewAvailable=false`。有查看权时请求预览返回 `415 PREVIEW_UNSUPPORTED`。普通下载获准后返回原始字节及 `Content-Disposition: attachment`，并记录 `FILE_DOWNLOAD`。服务端对 ZIP 仅检查有界目录，对 Office 额外匹配包声明、内部主文档关系和根元素。

文件及邀请分享的预览、下载在授权通过后读取原件。找不到原件返回 `503 FILE_CONTENT_MISSING`，存储读取出错返回 `503 FILE_CONTENT_UNREADABLE`，原件与登记长度不一致、未通过认证或摘要校验返回 `503 FILE_INTEGRITY_FAILED`。用户可将响应中的 `requestId` 提供给平台管理员，管理员可据此核对日志和本次操作的 `FAILURE` 审计。授权未通过的请求沿用原访问拒绝规则。

`FILE_PREVIEW` 和 `SHARE_PREVIEW` 成功时，`previewPage` 与返回的 `X-Preview-Page` 一致。无分页预览、下载、拒绝、生成失败均不填页码。通过授权后发现超出文档页数返回 400 `INVALID_INPUT` 并记录拒绝，预览编码读写失败返回 503 `PREVIEW_UNAVAILABLE` 并记录失败。两种入口均在文件锁内取实际版本，分享成功和授权后的生成失败可通过 `versionId`、`shareId` 联查。历史缺失字段保留为空。

### 上传分级建议

显式开启第二轮本机试用时，`POST /file-level-advice` 的请求、权限、原五个响应字段和错误码不变。通过检查的受支持 TXT 额外返回可选对象 `researchPreview`，即使原建议为最高档也独立显示。关闭或不支持时省略。预览使用固定的 `modelVersion=miyu-qwen-r2-preview`。成功时 `status=AVAILABLE`，`suggestedSecurityLevel` 为四档之一，`reasonCodes` 仅含一个匹配的语境码。未取得有效结果时 `status=UNAVAILABLE`，档位为空，依据数组为空。无相似度。它不参与正式建议、选级或保存，客户端不得把它作为写入依据回传。

企业上传使用 `POST /file-level-advice`。默认 `modelVersion=content-v1`。可选回环服务仅在原语境依据不足或给出更严等级时补充建议，此时返回 `AVAILABLE`、`modelVersion=miyu-qwen-v1` 和空的 `confidence`。依据为一个语境码及原有号码规则码（如命中）。公开通知对应公开，内部指引对应内部，业务记录对应机密，工资明细、投标底价、凭据保管对应高度机密。服务不可用、无法完整处理或结果无效时返回原有 `content-v1` 结果。内置样例和写入策略不会调用该服务。

具备文件上传资格的账号可调用 `POST /file-classification-suggestions`。请求体只包含以下其中一个字段：

- `sample` 选择固定模拟场景，例如 `{"sample":"CONFIDENTIAL_RECORD"}`。来源是 `LOCAL_MOCK`。能力字段为 `classificationDemoAvailable`。
- `fixtureId` 选择本机模型的内置 TXT，例如 `{"fixtureId":"PUBLIC_NOTICE"}`。来源是 `LOCAL_MODEL`，返回 `modelVersion` 与 `expiresAt`。能力字段为 `localClassificationEnabled`。`GET /file-classification-fixtures/{fixtureId}` 只载入该合成文件，分析需要用户另行点击。

两条路径的 `status` 均为 `AVAILABLE` 或 `UNAVAILABLE`，同时返回建议密级、固定说明和请求号。不可用时建议密级为 `null`，本机模型不切换到模拟或远端。推理输入仅来自应用内置合成 TXT，最多 2,048 字节，单次模型执行限时 8 秒。普通文件不进入建议请求。

上传显式提交确认后的 `securityLevel`。仅在当前文件、目标目录与身份下保留有效回执时才可附上 `classificationRequestId`。更换上下文、已手动确认之后才返回的建议及响应格式异常均不附号。该编号可供审计关联，无法据此判断用户是否点击过“采用建议”。同一账号的一次建议最多关联一次成功上传。本机模型建议的 `classificationRequestId` 还需在 120 秒内且与相同合成 TXT 字节匹配。不可关联时返回 422 `CLASSIFICATION_REFERENCE_INVALID`，可重新分析或手动确认后上传。最终密级由上传接口独立校验，随后按原有分享策略判定。

审计员可用建议请求号联查 `CLASSIFICATION_SUGGESTION` 与 `FILE_UPLOAD`。建议事件记录状态、固定原因代码和有效期，内部使用合成枚举复核上传关联。成功上传记录确认密级。审计与日志均不保存推理输入或原始输出。

### 湖南工商大学知识库

`GET /knowledge-bases` 沿用数组响应。当前账号可以阅读或管理时，数组中只有一项，包含 `id=hutb-public`、`name=湖南工商大学知识库`、`mode=EXTRACTIVE` 及两个独立的布尔值 `canRead`、`manage`。知识库停用或两项能力均不可用时返回 `[]`。停用时访问其下的资源返回 404。侧栏仅有 `CAMPUS_KNOWLEDGE` 一个知识库菜单，管理功能在库内展示。菜单控制入口是否可见，服务端每次请求仍复核权限。

- 阅读、提问和查看来源需要 `USE_KNOWLEDGE` 和阅读成员资格。管理资料与成员需要 `MANAGE_KNOWLEDGE`，管理权限不会自动加入阅读范围。未登录返回 401，缺少阅读资格访问阅读接口返回 404，缺少管理权限访问管理接口返回 403。
- `GET /knowledge-bases/hutb-public/topics` 返回已发布的当前版本，每项包含 `topic`、`title`、`question`、`fileId`、`versionId`。目录排除「公开师资」个人档案及其示例问句。成员没有可列出资料时收到空数组。
- `POST /knowledge-bases/hutb-public/questions` 只接收一个非空字符串字段 `question`，最长 160 个 Unicode 码点。纯空白或格式不符返回 400。本地匹配成功时，`status=ANSWERED`，`answer` 包含最多五条事实，`citations` 包含一份已复核的引用。检索方式 `retrieval` 为 `LEXICAL` 或 `SEMANTIC`。本机模型关闭时 `generation=DISABLED`。
- 目录和引用中的 `fileId` 是校方资料编号。打开 `GET /knowledge-bases/hutb-public/sources/{documentId}/versions/{versionId}` 时将其作为 `documentId`。服务端核对成员和当前发布版本，失权、移出或换版后均返回 404。
- 有 `VIEW_AUDIT` 权限时，可按请求编号在审计中追溯 `KNOWLEDGE_QUESTION`。记录包含处理结果、范围和复核通过的本地资料及版本编号。没有可关联的本地资料时 `knowledgeSources` 为空。历史事件中的 `policyMenus` 和 `knowledgeScope` 保留事件发生时的编码，当前可配置项以 `GET /role-policies` 为准。

本机检索匹配当前已发布版本的标题、示例问法和事实，支持已收录事项的常见同义表达。显式年份或办理细节缺少证据、选中资料在返回前失效时，服务端返回 `INSUFFICIENT_EVIDENCE`，`answer` 和 `citations` 均为空，`retrieval=NONE`、`generation=NOT_RUN`。开启本机句向量时，只对已通过证据筛选的候选辅助排序。

启用本机语言模型后，先复核选出的资料版本，模型只接收问题及该份资料的标题和编号事实。成功时 `generation=LOCAL_MODEL`、`mode=EXTRACTIVE`，`answer` 是按模型选择排序的已发布原句。模型超时、不可用或未能选出有效条目时，返回已有依据的摘取内容并标记 `FALLBACK`。应用负责组装引用，并在返回前再次复核成员权限和资料版本。

#### 校务问答轮次（规划，暂停实施）

以下路径均相对于 `/knowledge-bases/hutb-public`。当前响应不含 `advisor`，工作台不调用下表。保留 `startHutbTurn`、`searchHutbTurnWeb`、`summarizeHutbTurnWeb`、`cancelHutbTurn` 的设计与可选开关，供后续获准恢复时核对。各阶段不接受客户端上传历史消息、候选、网址或权限信息。每轮只查一次校内候选。用户在本页补充条件后确认可见问题，按新一轮提交。

| 调用 | 契约 |
| --- | --- |
| `POST /turns` | 请求同 `/questions`。立即返回本地 `requestId`、`turnId`、`items`。事项的 `status` 取 `ANSWERED`、`CLARIFY` 或 `INSUFFICIENT_EVIDENCE`。后两者没有引用和事实。澄清可用 `options` 填入条件。 |
| `POST /turns/{turnId}/web-results` | 无正文。使用该轮已清洗的搜索词获取 `CampusWebAnswer`，仅 `FOUND` 可继续请求摘要。 |
| `POST /turns/{turnId}/web-summary` | 无正文，只整理已核验网页，返回 `CampusWebAnswer` 并结束任务。 |
| `DELETE /turns/{turnId}` | 中止本会话任务，返回 204。丢弃在途结果并阻止后续步骤，已发出的外部请求无法撤回。 |

`items[].label` 标识事项，`message` 提示缺失条件或依据。`retrieval` 区分 `LEXICAL`、`HYBRID` 与 `NONE`。`facts[].index` 和 `sourceIndices[]` 从零开始，分别在 `citation` 对应的 `revision` 及本项 `sources` 中定位。索引为空表示只能核对整份资料。链接带上 `fileId`、`versionId` 和事实位置，打开时再检查当前版本。搜索和摘要不能替换本地来源。校内结果、网页列表与摘要到达后分别显示，摘要失败保留已核对的网页。

任务与账号、会话绑定，最长两分钟，每阶段只可领取一次。无权、其他会话或未启用返回 404，未登录返回 401，版本失效返回 `409 HUTB_VERSION_CHANGED`。本轮已结束、阶段不符或过期返回 `409 HUTB_TURN_CLOSED`，不得自动重发旧问题。任务槽满时只返回校内答复并省略 `turnId`。任何时刻不得缓存阅读权限。

#### 已接入的单轮接口

现有工作台每次提问都提交本地检索和公开网页搜索，即使知识库已经匹配。提交前提示用户仅询问公开信息，服务端在联网配置可用且清洗后存在可检索文字时将搜索词发给 DeepSeek。网页找到后再请求联网摘要。各步骤均使用本地 HTTPS 和同一个 `{"question":"校园网"}` 结构。

| 路径（均为 `POST`） | 行为 |
| --- | --- |
| `/knowledge-bases/hutb-public/questions?localOnly=true` | 只查本地。引用可带来源日期 `publishedAt`。已有同步调用省略此参数并接收可选 `web` |
| `/knowledge-bases/hutb-public/web-results` | 执行或复用公开网页搜索。`FOUND` 返回可立即展示的 `citations`，每条含 `title`、`url`、可用时的 `publishedAt` 和 `snippet`。`answer` 为空字符串 |
| `/knowledge-bases/hutb-public/web-summary` | 使用服务端已校验链接格式的短期网页缓存。`ANSWERED` 返回摘要和摘要引用的网页。模型失败或无法基于摘要答复时仍返回 `FOUND` 和网页。整理接口不会自动执行新的搜索 |

`SKIPPED` 表示清洗后缺少可搜索文字，`NO_OFFICIAL_SOURCE` 表示没有可展示的公开网页，`UNAVAILABLE` 表示该步骤不可用。这三种状态的答复及引用为空。各步骤都复核成员权限和可能关联的本地版本。对外搜索从用户输入移除链接、凭据、联系信息和内部标识，其他可搜索内容均可进入公开搜索。摘要请求另外使用短网页摘要及临时序号。知识库正文、引用和账号信息留在本机。工作台分开标注知识库来源与联网来源，引用使用新标签页打开。

#### 资料管理

`documents[].review` 列出 `CHECK_SOURCES`、`EXPIRING`、`EXPIRED` 或 `CONFLICT`。截止日依据明确的适用日期，临期为含当天的未来 30 日，核对日期不当作截止日。复核提示只供筛选，未授权阅读的管理员不能据此获取问答内容。版本详情可带 `document.factSources`，各子数组按顺序对应一条事实支持的来源下标。

管理员通过 `GET /knowledge-bases/hutb-public/management` 查看资料状态及合成成员。其下的 `POST /import` 同步已配置的本机清单，`PUT /sources/{documentId}/versions/{versionId}` 接收 `published`，`PUT /members/{accountId}` 接收 `enabled`。清单校验不通过返回 `400 HUTB_CORPUS_INVALID`，保留原版本。发布或移出时指定的版本已变化则返回 `409 HUTB_VERSION_CHANGED`。普通上传与分享不会进入此范围。请求结构及响应见 [OpenAPI](openapi.yaml)。

### 分享链接和接收页

`POST /shares` 的请求示例。示例中的 UUID 为合成值，以 2026-12-04 为发起日。联调时替换为本机文件和收件人编号，并按发起时间重新计算截止时刻。

```json
{
  "fileId": "00000000-0000-4000-8000-000000003101",
  "expectedCurrentVersionId": "00000000-0000-4000-8000-000000003102",
  "operationId": "00000000-0000-4000-8000-000000003103",
  "audience": "INVITED",
  "inviteeIds": ["00000000-0000-4000-8000-000000002002"],
  "permission": "PREVIEW",
  "expiresAt": "2026-12-08T06:30:00Z",
  "maxAccessCount": 2,
  "watermark": true
}
```

`expectedCurrentVersionId` 和 `operationId` 均为必填 UUID，缺项或格式错误返回 400 INVALID_INPUT。前者取自已核对的文件详情，授权通过后版本冲突返回 409 VERSION_CHANGED，刷新并重新确认。后者由客户端为每次明确创建生成。同一创建者重复操作返回 409 SHARE_ALREADY_CREATED，details.shareId 提供内部编号，不重发链接。结果不明时通过 `GET /shares?operationId={uuid}` 只读核对本人的分享，未查到仍须核对，不能据此自动重建。仅可由用户明确选择沿用原编号重新填写并确认。当前标签页按账号、文件暂存待核对的操作编号，禁止持久化链接、口令、表单或响应。会话刷新后，须通过 `/me` 核对当前账号与原账号一致才能重试原业务请求。核对超时或身份切换均不重发，切换后重新登录。撤销分享以 204 确认完成，其他响应需核对。

本机仅启用 `INVITED`。收件人需为具备文件功能的其他在职账号，名单不能为空或包含重复项。高度机密文件不可分享。有效期须晚于当前时间且在 7 天内。`maxAccessCount` 可取 1–10,000，省略表示次数不限。所有分享接口都要求企业登录，包括路径带 `/public/shares` 的接收端点。创建返回 201 和 `url`，完整链接只显示一次。浏览器入口采用 `/s#<linkToken>`，登录后检查状态，再提交 `POST /public/shares/{linkToken}/sessions`。配置口令时校验 `password`，身份或口令失败不扣次数。成功兑换计一次，返回的凭证最长 5 分钟，并绑定当前企业登录会话。

创建者在 `GET /shares` 和 `GET /shares/{shareId}` 查看有效期、兑换次数、邀请状态和终止原因。创建者可以撤销整条分享或单个邀请。应用内手动交付链接，分享功能没有邮件发送入口。

| 场景 | 响应与页面反馈 |
| --- | --- |
| 未登录或会话失效 | 401 `UNAUTHENTICATED`，需要登录 |
| 已登录但未获邀请、无文件协作功能或口令错误 | 403 `SHARE_AUDIENCE_DENIED` 或 `SHARE_PASSWORD_INVALID`，提示重新验证 |
| 额度已经用尽 | 新兑换返回 410 `SHARE_UNAVAILABLE`，`details.status=EXHAUSTED`。未失效的既有凭证仍可访问 |
| 已兑换后预览或下载 | 企业登录凭证和 `X-Share-Ticket` 同时必需。每次核验凭证及其接收人、分享状态、文件和策略。凭证失效时 401 `INVALID_SHARE_TICKET`，仅预览的分享请求下载时 403 `DOWNLOAD_NOT_GRANTED` |
| 链接已到期、被撤销、文件回收或策略拦截 | 拒绝新兑换和内容读取，返回 410 `SHARE_UNAVAILABLE`。`details.status` 依次区分 `EXPIRED`、`REVOKED`、`UNAVAILABLE` |
| 格式不支持预览 | DOCX、XLSX、PPTX、ZIP 的仅预览创建或预览请求返回 415 `PREVIEW_UNSUPPORTED`。配置下载时可交付原件附件。其他格式的分享预览只返回生成的 PNG |

分享的创建、兑换结果、预览、下载和主动撤销分别写审计。用 `shareId`、`targetId` 与 `requestId` 联查，`actorId` 对应当前会话的接收人或操作人。原始链接令牌、完整 URL、访问凭证、口令和口令哈希不入审计。本机审计列表仅向具备审计读取权限的账号开放。创建者失权和受邀人撤销分别按业务规格第 7 节判定。

创建或维持仅预览分享需要创建者的 `VIEW` 与 `SHARE`；含下载时另需 `DOWNLOAD`。创建者须保有文件协作功能。所有者以所有关系满足文件权限，其他创建者按动作合并直接授权的有效区间，检查从创建分享至当前是否连续覆盖。到期或撤销导致任何一项失效时，服务端持久保存终止状态，拒绝新兑换和旧凭证。响应为 410 `SHARE_UNAVAILABLE`、`details.status=REVOKED`、`details.reasonCode=CREATOR_PERMISSION_LOST`。恢复权限后需创建新分享。创建者管理接口可读 `revocationReason`，系统记录 `SHARE_AUTHORITY_LOST` 并关联文件、分享及可归因的 ACL。服务在撤销授权后和批准补授前复查受影响的分享。自然到期造成的时间缺口还可在使用时按授权历史识别。

接收者的直接 ACL 和受邀分享分别管理。文件授权撤销保留独立的有效邀请。分享创建者通过 `DELETE /shares/{shareId}/invitees/{inviteeId}` 撤销特定邀请，204 且重复调用幂等。仅影响该成员的新兑换及已发凭证，其他受邀成员保持原判定。已撤邀请的凭证读取返回 403 `SHARE_INVITATION_REVOKED`；新兑换也拒绝，分享整体已失效时由 410 表示。创建者可查 `invitations[].revokedAt`，审计使用 `SHARE_INVITATION_REVOKED` 并关联接收人。撤销邀请不删除接收者的文件 ACL。


### 访问申请、审批与授权状态

授权闭环使用文件申请入口和企业账号身份。上传时可发送可选的 `requestApplicantId`，首版只允许上传者指定一名符合资格的在职企业员工。使用后，通过该成员的身份校验只获得申请资格。所有者凭响应中的文件 ID 生成申请入口，工作台页面为 `/files/{fileId}`。无需为此增加接口。受控文件的读写仍按业务规格判定。该字段只向所有者回显，其他账号读取文件详情时为 `null`。

`GET /access-requests?scope=MINE` 可传 `fileId`（UUID）与 `status`，在当前登录人的申请中筛选并分页。不存在的文件与没有本人记录的文件均返回成功空页；省略 `fileId` 沿用原列表。`scope=REVIEW` 仍需审批权限，该范围不接受 `fileId`（400）。

审批列表支持以下组合，筛选和排序先于分页。仅限 `scope=REVIEW`。未知值、超长关键词、与状态不相容的条件或将非默认审批筛选用于 `MINE`，返回 400 `INVALID_INPUT`。审批权限不足返回 403。

| 参数 | 取值与含义 |
| --- | --- |
| `q` | 最多 180 字符。按申请人姓名、成员号、当前可见的文件名做字面包含匹配，也可与完整申请号相等。 |
| `action` | `VIEW` 仅查看、`DOWNLOAD` 仅补下载、`VIEW_DOWNLOAD` 同时申请两项。缺省为全部动作。 |
| `waitingHours` | 仅 `status=PENDING`，允许 24、72、168。申请时间小于或等于观察时刻减去对应小时数。 |
| `expiresWithinDays` | 仅 `status=APPROVED`，允许 1、3、7。仅未撤销且截止位于 (当前时刻, 当前时刻 + n 天] 的本笔授权。 |
| `sort` | 按提交时间 `NEWEST`（默认）或 `OLDEST`，同一时间使用申请号升序。 |

`GET /file-capabilities` 返回可选只读字段 `approvalDefaultDays`。工作台可按默认期限批准，也可指定 `expiresAt`。未指定时，服务端从批准时刻起按默认天数计算授权截止时间。兼容旧服务时，页面提示“按服务端默认期限”。

| 场景／责任角色 | 服务端判定和 API 响应 | 页面反馈 | 审计动作及关联 |
| --- | --- | --- | --- |
| 所有者上传并指定申请人 | `POST /files` 通过校验返回 201。保存文件、所有者和指定账号，不附带 ACL | 展示文件与申请入口 | `FILE_UPLOAD` 携带文件 ID 和指定账号 |
| 可申请的员工尚无授权 | `GET /files/{fileId}` 返回 403 `ACCESS_REQUESTABLE`，`details.reasonCode=NO_GRANT`，给出 `requestablePermissions`。未认证为 401 | 受限提示与申请入口，列表不显示该文件 | `FILE_DETAIL`、`DENIED`、`NO_GRANT` |
| 无查看权且不具备指定申请资格 | 文件详情与正文读取返回 404。响应省略文件名、权限和存在性细节 | 文件不可见，无申请按钮 | 仅在获授权审计域记录判定及必要关联 |
| 员工提交、重复提交 | `POST /files/{fileId}/access-requests` 首次 201。同一账号、文件和动作已有待审时返回 409 `REQUEST_PENDING`，带 `details.accessRequestId`。已有查看权时可按 `permissions=["DOWNLOAD"]` 申请升级 | 创建后查看申请状态，重复定位原申请。获批前下载仍被服务端拒绝 | `ACCESS_REQUEST_SUBMITTED` 或 `ACCESS_REQUEST_DUPLICATE`，带申请和目标关联 |
| 管理员批准 | `POST /access-requests/{requestId}/decisions` 仅申请人以外具备 `APPROVE_ACCESS` 的账号可处理待审申请。批准返回 200，在同一事务内仅为尚未覆盖的动作写入 ACL，并记录审批结论和审计 | 显示已批准和授权生效 | `ACCESS_REQUEST_APPROVED`，关联文件、申请、ACL、审批人和员工 |
| 管理员驳回或重复处理 | 驳回 200 `REJECTED`，理由必填，无新增 ACL。重复 409 `REQUEST_DECIDED`，保留首次结果。批准时申请人已失去必要资格则返回 409 `STATE_CONFLICT`。目标文件不再处于活动状态返回 404 | 驳回时可读理由，重复时提示已处理 | `ACCESS_REQUEST_REJECTED` 或 `ACCESS_DECISION_DUPLICATE`，审核理由仅保存在申请 |
| 管理员试图批准或驳回本人申请 | 403 `SELF_APPROVAL_FORBIDDEN`，不改变申请与 ACL | 本人申请不显示审批表单，提示由其他有权管理员处理 | `ACCESS_SELF_APPROVAL_DENIED`，关联申请及操作人 |
| 获批读取与下载 | 具有 `VIEW` 返回 200。下载还需 `DOWNLOAD`。仅查看且从未获准下载时返回 403 `DOWNLOAD_NOT_GRANTED` | 显示有效操作，仅查看时隐藏下载。旧入口发起下载时仍重新检查 | `FILE_DETAIL`、`FILE_PREVIEW` 或 `FILE_DOWNLOAD`，通过时记录授权来源 |
| 授权到期 | 服务端当前时间达到 `expiresAt` 时该 ACL 无效。若仍可披露且缺少其他有效授权，返回 403 `ACL_EXPIRED` | 历史审批仍为已批准，授权已到期。具资格者可重新申请 | 新的拒绝事件使用 `DENIED`、`ACL_EXPIRED`，保留 ACL 和申请关联 |
| 所有者或显式获授本文件 `MANAGE_ACL` 者撤销直接 ACL | `DELETE /files/{fileId}/acl/{aclId}` 返回 204。对同一条已撤销授权重复操作仍为 204，保留首次审计。重新读取时如缺少其他有效来源且目标可披露，返回 403 `ACL_REVOKED` | 授权详情及申请历史显示已撤销。独立分享邀请需另行管理，已下载副本无法远程收回 | `ACL_REVOKED` 成功，之后读取 `DENIED`、`ACL_REVOKED` |

调试请求可用 `{"permissions":["VIEW","DOWNLOAD"],"reason":"查阅合成项目材料"}`。查看与下载一起申请时必须包含 `VIEW`。直接调用审批接口时，批准须发送 `decision=APPROVE` 和确认的 `expectedGrantPermissions`，可附未来的 `expiresAt`，驳回用 `REJECT` 并填写 `reason`。批准申请和手工授权分别生成直接 ACL，开放查询和撤销。授权从服务端批准时刻起算。省略截止时间为 7 天，最长 30 天，显式空值或不合范围返回错误。超出期限或截止时间已过返回 422 `ACL_EXPIRY_INVALID`。30 秒仅作本地到期演示。

`AccessRequest.status` 保存历史结论。`decidedBy`、`decidedAt`、`aclId`、`grantStatus` 和 `expiresAt` 用于呈现后续状态。`grantStatus` 对待审或驳回为空，对批准为 `ACTIVE / EXPIRED / REVOKED`，只描述本申请创建的授权。直接 ACL 用同一状态枚举。所有者或显式持有目标文件 `MANAGE_ACL` 者才可查看及维护该文件的直接 ACL，管理权不附带内容权限。其他有效来源仍参与判断，审批历史保留。

驳回、撤权或到期后的新申请不设冷却期。撤权后的批准生成独立的新 ACL。下载升级批准前仍需具备当前查看权，批准仅授予 `DOWNLOAD`。下载时重新判断两项权限，撤掉查看权后仅有下载 ACL 无法读取。

普通入口和分享入口的预览、下载均提供 `Cache-Control: private, no-store` 并重新判定服务端角色、文件及动作。拒绝返回结构化 JSON。普通文件入口尚无查看权限且不具备申请资格时返回 404，分享入口按邀请和凭证状态处理。错误体的 `requestId` 对应单次调用，`details.accessRequestId` 对应业务申请。只有具备申请资格时才返回 `requestablePermissions`。

`GET /audit-events` 需要 `VIEW_AUDIT`。用 `q` 查文件名、操作人显示名、事件、文件、申请、授权、分享编号或请求追踪号。`from` 包含起点，`to` 不含终点。闭环事件记录 `actorId`、`targetId`、`subjectId`、`accessRequestId`、`aclId`、`requestId`、动作、结果、判定原因、权限、截止时间、事件时间及来源。与事件无关的字段可按契约置空，权限置空数组。日志和审计不包含申请自由文本、文件正文、口令和令牌。

### 导出审计

`GET /audit-events/export` 使用列表已提交的 `q`、`category`、`action`、`risk`、`outcome`、`actor`、`from`、`to` 条件，不分页。上海日期按次日零点作为排除的上界。区间错误、非法动作代码或超长查询返回 400 `INVALID_INPUT`。缺少 `VIEW_AUDIT` 或 `EXPORT_AUDIT` 返回 403 `FORBIDDEN`，超过 10,000 条返回 422 `EXPORT_LIMIT_EXCEEDED`。

成功返回 200 `text/csv;charset=UTF-8`，带 BOM 和 CRLF，附件为 `miyu-audit.csv`，`X-Export-Count` 是不含表头的行数。零匹配只返回表头。列包括事件与请求编号、上海时间、类别、动作、结果、风险、原因码、操作者与目标编号、申请及授权依据、版本与页码、分享、校验、告警、授权截止与受控权限代码。未输出自由文本。导出后可按 `AUDIT_EXPORT` 查生成与拒绝事件，`exportRows` 为实际行数或空，`exportFilters` 为条件维度名称数组，无原始查询内容。

### 版本、回收与告警

完整性检查、失败隔离、历史版本和回收均已接入。字段与冲突处理见[文件保护与告警](#文件保护与告警)和[文件版本和回收站](#文件版本和回收站)。回收站保留所有版本，不自动清理。

## 业务错误与联调检查

| HTTP | 业务码示例 | 前端反馈 |
| --- | --- | --- |
| 400 | `INVALID_INPUT`、`INVALID_CAPTCHA` | 提示核对输入，验证码错误时换图 |
| 401 | `UNAUTHENTICATED`、`INVALID_CREDENTIALS`、`INVALID_SHARE_TICKET` | 根据路由续期、登录、提示凭据错误或重新验证分享 |
| 403 | `FORBIDDEN`、`ACCESS_REQUESTABLE`、`DOWNLOAD_NOT_GRANTED`、`ACL_EXPIRED`、`ACL_REVOKED`、`SELF_APPROVAL_FORBIDDEN`、`SHARE_INVITATION_REVOKED`、`SHARE_AUDIENCE_DENIED`、`SHARE_PASSWORD_INVALID` | 显示禁止访问。仅可申请情形提供申请入口 |
| 404 | `NOT_FOUND` | 显示资源不可用 |
| 409 | `NAME_CONFLICT`、`ALREADY_AUTHORIZED`、`REQUEST_PENDING`、`REQUEST_DECIDED`、`STATE_CONFLICT`、`ROLE_POLICY_CHANGED` | 保留输入并刷新相关页面状态 |
| 410 | `SHARE_UNAVAILABLE` | 读取 `details.status` 显示过期、撤销、额度用尽或文件不可用 |
| 413 / 415 | `FILE_TOO_LARGE`、`FILE_TYPE_BLOCKED`、`PREVIEW_UNSUPPORTED` | 显示上传约束或替代下载入口 |
| 422 | `POLICY_BLOCKED`、`ACL_EXPIRY_INVALID`、`SHARE_EXPIRY_INVALID`、`CLASSIFICATION_REFERENCE_INVALID` | 按业务码提示策略限制、修正期限或重新确认上传 |
| 423 / 429 | `ACCOUNT_LOCKED`、`RATE_LIMITED` | 显示锁定状态或按 `Retry-After` 提示 |
| 500 | `INTERNAL_ERROR` | 说明出错的操作，给出管理员可查的请求编号 |
| 422 | `FILE_THREAT_DETECTED` | 本机检测阻止该件，不展示引擎消息，不自动重放 |
| 503 | `FILE_SCAN_UNAVAILABLE` | 未写入，批量上传暂停。核实本机检测服务恢复后方可手动重试 |
| 503 | `PREVIEW_UNAVAILABLE` | 清除残余预览，允许重新尝试，不能自动改为下载 |
| 503 | `FILE_CONTENT_MISSING`、`FILE_CONTENT_UNREADABLE`、`FILE_INTEGRITY_FAILED` | 按原因提示联系平台管理员恢复原件、检查存储或核对完整性 |

联调只使用合成数据。先由所有者上传并指定另一名员工。该员工在普通列表中查不到该文件，通过文件入口得到 403 后提交查看及下载申请。换用有审批权的账号批准，再由申请人下载并核对原件。分别验证授权到期、撤销后的拒绝，并以审计权限按业务编号回查。另建仅预览的邀请，验证非受邀拒绝、下载拒绝、单人撤销及整条撤销。对照[本地验收](./security-acceptance.md)分别记录真实 HTTPS、服务层和浏览器结果。

格式参考 [OpenAPI 3.0.3 规范](https://spec.openapis.org/oas/v3.0.3)。

## 本机角色策略、登录与审计概览

| 方法与路径（相对 `/api/v1`） | 输入、输出与权限 |
| --- | --- |
| `POST /auth/captcha` | 公开的同源取图接口。返回 `challengeId`、PNG 数据 URI `image` 和秒数 `expiresIn`（120）。图形包含四位混合字母与数字。 |
| `POST /auth/login` | 同时提交 `captchaId` 与 `captchaAnswer`。验证码大小写不敏感，缺失、错误、到期或已使用均返回 `400 INVALID_CAPTCHA`。登录尝试后需获取新图。取图与登录超出频率限制均返回 429。新客户端提交 `loginName`，可填短账号或邮箱；旧客户端仍可用 `email` 提交完整邮箱。两个字段恰选一个。去除首尾空白后，账号以英文字母或数字开头，最多 100 个字符，可包含点、下划线和连字符；邮箱最长 254 个字符。密码必填且 UTF-8 编码最多 72 字节。格式错误返回 400，无效凭据返回 401。首页可通过刷新 Cookie 恢复会话，需改密的会话进入改密页。 |
| `GET /me` | 当前账号的 `roleCodes`、同序 `roleNames`、有效 `permissions` 和 `menus`。保存的菜单决定侧栏入口。即使缺少阅读范围，已启用的知识库入口仍可见，进入后按范围资格显示可用操作或提示。 |
| `GET /role-policies` | 仅平台管理员。返回 `roles`、`permissions` 和 `menus`。菜单的 `permission` 字段指明依赖，角色条目含 `code/name/permissions/menus/version/editable`。 |
| `PUT /role-policies/{code}` | 提交完整的 `permissions`、`menus` 和已读取的 `version`。实际变更还需附上预览得到的 `impactKey`。成功返回保存后的角色。未知项、重复项或依赖缺失返回 400，普通账号或编辑固定角色返回 403，角色不存在返回 404，过时版本返回 409。提交相同配置时保留原版本。实际变更才递增版本并产生 `ROLE_POLICY_UPDATED` 事件，明细的 `policyRoleId/policyVersion/policyMenus` 及 `permissions` 记录当次配置。 |
| `GET /audit-summary` | 需 `VIEW_AUDIT`。返回上海当日的事件数 `todayOperations`、去重账号数 `activeActors`、拒绝数 `blockedOperations`，以及 `timeZone/from/through/days`。首末日期均包含，按上海自然日从早到晚返回七行，每行含 `date/success/denied/failure`，无事件的日期补零。点击图表后通过已有的 `GET /audit-events` 日期和处理结果条件查明细。 |

`GET /directory/users?purpose=REQUEST_APPLICANT` 供上传表单选择指定申请人，需要上传权限，仅返回本人以外有文件协作及申请能力的在职账号。省略 `purpose` 时默认为 `SHARE_RECIPIENT`。两种选择器均返回 `id`、`name` 和用于核对同名账号的 `memberCode`。

`UPLOAD_FILES`（上传、分级建议与样例）及 `REQUEST_ACCESS`（新建访问申请）依赖 `MANAGE_FILES`。已有申请可继续查看及处理。

`MANAGE_FILES`、`APPROVE_ACCESS`、`VIEW_AUDIT`、`USE_KNOWLEDGE`、`MANAGE_KNOWLEDGE` 分别控制文件协作、审批、审计、知识库使用与管理。角色配置中的 `MANAGE_KNOWLEDGE` 和 `CAMPUS_KNOWLEDGE` 菜单均依赖 `USE_KNOWLEDGE`。`MANAGE_ROLES` 和角色配置入口为平台管理员保留。文件级授权、分享受邀资格、知识库范围及审批禁止自审在对应操作继续生效。

## 企业协作增量契约（2026-12-20）

### 申请、人员与审计

- 目录和本人资料新增 memberCode，用于同名核对。使用成员号可查找人员。接口仍只提交账号 ID。
- 具备申请资格的 403 在 details 中给出 requestOptions，每个元素是一种可提交的权限数组。排除有效授权与重叠待审动作。兼容 requestablePermissions 的单项并集。downloadRestoresUntil 表示补查看可能重新启用的下载授权截止时间。previewAvailable 仅指是否支持在线预览。不可发现的 404 不返回这些信息。
- 申请记录增加 previewAvailable、downloadRestoresUntil、coveredPermissions，用于确认附件格式、已有下载截至时间和当前已被其他授权覆盖的动作。待审单的 proposedPermissions 为拟新增动作，批准后 grantedPermissions 取自本次审批创建的 ACL，两者不适用时返回空数组。批准必传 expectedGrantPermissions，为已核对的 proposedPermissions，允许 VIEW 和 DOWNLOAD，非空且不可重复。缺失或结构错误返回 400 INVALID_INPUT。锁内重算动作不同返回 409 GRANT_SCOPE_CHANGED，须重新确认。驳回仅使用 decision 和 reason。批准可传 expiresAt 及 confirmDownloadUntil。只有补查看会恢复下载时，须回传当前 downloadRestoresUntil，否则返回 409 DOWNLOAD_CONFIRMATION_REQUIRED 并重新确认。
- 审计新增 FILE_DETAIL、FILE_PREVIEW，保留 FILE_DOWNLOAD 和旧 FILE_VIEW 的原始含义。versionId、previewPage、viewAclId、viewAccessRequestId 分别表示读取的版本、实际预览页、同时采用的查看授权及其申请。aclId、accessRequestId 仍为该动作主要授权。按任一授权或申请编号可追溯。

- 分享检查返回邀请 expiresAt 与剩余领取次数 remainingClaims，领取后返回本次凭证 validUntil、expiresIn 和扣除后的剩余次数。无限次用 null，剩余次数只代表返回时的状态，不替代再次领取的服务端判断。页面不自动领取。凭证到期时清空本次预览与凭证。已确认剩余零次或邀请本身到期时提示联系分享人，其余情况仅允许本人主动再次领取。

### 个人限时授权与撤回

- `GET /files/{fileId}/access-summary?subjectId={uuid}` 沿用文件授权列表的查看范围。响应含 subjectId、固定的 scope（OWN_INVITATIONS_ONLY）、directGrants（该员工当前有效的直接 AclEntry 数组）和 invitations（仅查询人发给该员工的可用邀请）。每项含 shareId、permission（PREVIEW 或 DOWNLOAD）、expiresAt、canRedeem 及 ticketUntil（已领取的有效资格最晚截止时间，无则为空）。不返回原链接、凭证或其他人的邀请信息。动作仍须结合查看权、领取条件和交付时的资格判断。撤销沿用 DELETE 授权或个人邀请接口，成功后重新查询，空结果不能证明其他人未发邀请。
- `POST /files/{fileId}/acl` 接收 subjectType 固定 USER、subjectId、permissions（VIEW 或 VIEW 与 DOWNLOAD）、可选 expiresAt、confirmDownloadUntil。inheritable 仅可省略或 false。期限与恢复下载确认同审批。管理员不能转授超出自身的动作和期限。只新增缺失的动作，全部已有时 409 ALREADY_AUTHORIZED，转授超限返回 403 DELEGATION_LIMIT。返回 201，授权列表增加 memberCode、grantedBy。accessRequestId 为空标识手工记录。
- `POST /access-requests/{requestId}/withdrawal` 无请求体，仅本人可撤回待审单。成功返回 200 及 WITHDRAWN 记录，已处理返回 409，其他人的申请返回 404。手工授权覆盖所有目标动作或文件依据变更时，保留 CLOSED 记录并标明原因。这两种状态都无审批人。列表可按两种新状态查询。

### 文件保护与告警

- `GET /file-capabilities` 包含 usedBytes 和 remainingBytes，均按本人保留的所有版本计算。`FileView` 增加 versionNumber、lastCheckedAt 和 latestCheckId（仅有管理权时）。sha256 是登记摘要，不能代表最近实测结果。
- `POST /files/{fileId}/integrity-checks` 在文件锁内确定版本并返回 202。可选查询参数 versionId 指定本文件的历史版本，省略或指定当前版按当前任务处理。空值、重复或非法编号 400，其他文件的版本 404。归档后仅仍具 MANAGE_FILES 的原所有者可显式提供确切的当前 versionId 发起归档复检，未指定版本、指定其他版本、非本人或已清理均返回 404 NOT_FOUND。仍有会话但失去文件管理岗位的原所有者返回 403 FORBIDDEN。已批准销毁且清理未完成返回 409 DESTRUCTION_APPROVED，不再读取原件。归档复检不恢复授权、索引或普通访问。复用相同目标与类型的待处理任务。回收时待执行任务结束为 SUPERSEDED，原因 FILE_TRASHED。升级时同时核对旧任务创建后同文件同版本成功回收记录，已恢复也不复活。当前任务遇换版结束，主动历史复检不改当前指针。expectedSha256 是登记值，actualSha256 来自本次经认证明文，旧任务或未取得可信明文时为 null。`GET /integrity-checks/{checkId}` 供现任文件管理者及审计人员复核。归档任务与当次归档、确切版本绑定，原所有者须仍有文件管理岗位且销毁未获批，状态失效时普通账号查询返回 404。审计岗位仍可核对任务元数据。销毁获批会在同一事务结束待执行及退避的归档复检。PENDING 可重试，VERIFIED 通过，FAILED 确认损坏，UNAVAILABLE 表示缺失、不可读或超时，SUPERSEDED 表示任务依据已变更。
- `GET /security-alerts` 可按 status、risk、fileId 及分页查询，`GET /security-alerts/{alertId}` 查看单条。需要 VIEW_AUDIT。`PATCH /security-alerts/{alertId}` 须有 MANAGE_ROLES 与 VIEW_AUDIT，提交 status、resolution、revision，支持 IN_PROGRESS、RESOLVED、IGNORED。版本不符或已关闭返回 409。处置说明不能留空，最多 500 个字符。

### 个人空间、收藏与最近使用

- `GET /files?scope=PERSONAL` 只查本人根目录的直接子项，传 parentId 时只查该目录。ALL、MINE 等范围省略 parentId 时跨目录检索。RECENT 按最后成功读取排序，FAVORITES 查询当前仍可查看的收藏。返回项增加 lastAccessedAt，非所有者的 parentId 为空。`GET /folders/{folderId}/path` 按从根到目标顺序返回本人目录的 id、name，不含虚拟根。
- `POST /folders` 传 name、securityLevel、可选 parentId。`POST /files` 支持目标 parentId。`PATCH /files/{fileId}` 传 name 或 parentId，可组合。未传 parentId 不移动，显式 null 表示根目录。expectedUpdatedAt 可用于检测过期操作。不支持经此入口调整密级。同层冲突返回 409 NAME_CONFLICT，循环返回 409 FOLDER_CYCLE，扩展名变更返回 422 EXTENSION_CHANGED。`PUT /files/{fileId}/favorite` 提交布尔 favorite，成功 204。

### 文件版本和回收站

- 工作台核对同一文件的两版 XLSX 时，分别请求 `GET /files/{fileId}/versions/{versionId}/download`。每次独立校验 VIEW 和 DOWNLOAD，并记录版本下载结果。两次均成功才在浏览器核对明细，单次失败清除差异。已经交付的版本仍保留真实下载审计。
- `GET /files/{fileId}/versions` 返回从新到旧的版本数组。`POST /files/{fileId}/versions` 接收 multipart file、expectedCurrentVersionId、可选 note。`POST /files/{fileId}/versions/{versionId}/restorations` 接收 expectedCurrentVersionId 和可选 note。两种写入都返回 201，基准版本已变更返回 409 VERSION_CHANGED。restoreFromId 关联恢复来源。`GET /files/{fileId}/versions/{versionId}/download` 按当前查看与下载权限交付并记录 FILE_VERSION_DOWNLOAD。
- `DELETE /files/{fileId}` 可传 expectedUpdatedAt，成功 204。非空目录返回 409 FOLDER_NOT_EMPTY。`GET /trash` 按本人、关键词和分页查询，purgeAt 为 null。`POST /trash/{fileId}/restorations` 接收原位置空对象或 parentId、可选 name 和 expectedDeletedAt。原目录不可用返回 409 DESTINATION_UNAVAILABLE。恢复不重新启用授权、邀请及申请资格。
- 换版与回收的分享终止原因分别为 VERSION_CHANGED 和 FILE_TRASHED。旧链接领取和旧凭证交付均返回 410 SHARE_UNAVAILABLE。管理记录和审计保留内部业务编号。

### 角色影响预览与确认

1. 具备 `MANAGE_ROLES` 的会话向 `POST /role-policies/{code}/preview` 提交 `version`、`permissions`、`menus`，只读计算多角色合并后的净变化。返回 `accounts`（在用人数）、`changedAccounts`（功能有净变化的人数）、`menuChanges`（菜单变化人数）、`gained` 和 `lost`（各功能净增、减人数，零可省略）、`endingShares`（将终止的未到期分享数）、`endingShareReviews`（将关闭的未过期待审分享申请数）、`endingAiRequests`（待审云端申请数）、`endingAiApprovals`（已批准的有效云端许可数）、`impactKey`（本次变更的核对值）。只展示汇总，不写入审计。
2. `PUT /role-policies/{code}` 的实际变更必须一并提交 `impactKey`。相同配置仍可无副作用地返回当前结果。角色版本冲突为 `409 ROLE_POLICY_CHANGED`，未核对或影响已变化为 `409 ROLE_IMPACT_CHANGED`。后者应保留草稿重新预览。禁止变更固定平台角色，越权 403，输入不合法 400，目标不存在 404。
3. 预览核对值绑定操作者、角色、提交版本和选项、实际受影响的账号、功能、菜单、正式分享、待审分享申请、待审与生效云端处理单的独立集合，不能用于认证。保存时锁定角色和相关账号后重算，实际终止的分享或关闭的待审申请与预览不符时整个事务回滚。同数但不同编号仍需重新确认。

### 知识库成员和目录筛选

`GET /knowledge-bases/hutb-public/management` 的 `members[]` 返回 `id`、`name`、`memberCode`、`active`（已加入范围）、`useEnabled`（知识库使用能力）、`menuVisible`、`canRead`（已加入且具有使用能力）。候选账号须为启用状态。菜单不参与服务端阅读判定。

`PUT /knowledge-bases/hutb-public/management/members/{accountId}` 幂等设置范围，响应 `enabled` 仅表示范围资格。真实变化时写入 `HUTB_MEMBER_STATUS`，涉及的账号在审计 `subjectId`。不在来源引用中写成员号。无变化不生成事件。目录支持在已返回的标题、主题和示例中本地组合筛选，不向搜索服务发送筛选词。

### 文件跨页读取

文件详情、预览和下载均支持可选查询参数 `expectedVersionId`（UUID）。文件读取带上已查看的版本号时，服务端先核对直接文件权限，授权通过但已换版时返回 `409 VERSION_CHANGED`。客户端清除旧预览并刷新详情，禁止自动下载另一版本。省略版本号时读取最新版。知识库引用只走[校方资料版本接口](#湖南工商大学知识库)，已退役的普通文件引用不会自动打开其他版本。

### 工作台分布

`GET /workspace/summary?scope=FILES` 的 `scope` 必传。`FILES` 按当前有权查看的在用文件分组，等同于 `GET /files?scope=ALL&kind=FILE`，多条授权只计一次。`MINE` 只统计本人的访问申请，`REVIEW` 统计审批范围内的访问申请。前两者需要 `MANAGE_FILES`，第三者需要 `APPROVE_ACCESS`。不接受任意账号作为查询条件。返回 `{scope,total,counts}`，包含本范围所有密级或五个申请状态的非负整数，空组为零。非法范围 400，无会话 401，功能不足 403。统计失败须允许重试。分享列表沿用原响应，按统一时间先筛选后分页，邀请按当前页批量读取。

## 企业文件检索、模型处理与归档处置（0.4.0）

**企业文件**　以下路径继承 `/api/v1` 与现行登录要求。授权边界见[业务规格](business-analysis.md) 第 11.23、第 11.24 与[第二版规划](hybrid-search-plan.md)。校园公开知识库不接受这些文件或请求。

| 方法与路径 | 行为 |
| --- | --- |
| `POST /enterprise-search/query` | 请求体传 `question`、`scope`（`READABLE` 全部可读、`MINE` 本人、`FOLDER` 本人目录、`FILE` 指定文件）、相应 `targetId`、可选 `level`、`format`、`cloud`。云端默认关闭，仅 JSON 布尔值 true 可主动选择。返回 `attempt`（`NONE` 未尝试、`QUESTION` 尝试提问向量化、`CONTEXT` 尝试处理问题及脱敏摘录，均不保证外部收到）、实际路径、原因、已复核的来源、位置及摘录，必要时附有依据的回答。不将问题放入 URL。已计入可搜索数量的批次中途失效时，即使本机降级后没有命中也返回 409 SEARCH_SCOPE_CHANGED，重新确认范围再查 |
| `POST /enterprise-search/sources/resolve` | 传 `fileId`、`versionId`、`generation` 和 `number`，锁内重新核对当前资格与片段依据后才返回单一匹配。打开原件仍走原接口 |
| `GET /files/{fileId}/index-status` | 返回当前版本的本机索引状态、云端处理状态、可执行动作和原因，不返回切片全文或凭据。重启重载的临时读失败最多在 5、30、120 秒后各重读一次，等待时显示 QUEUED，原待审申请的 cloudState 仍为 PENDING 且可撤回。不返回该版正文或启用云端回答。仍失败显示 FAILED，结束该批申请或许可并可重新处理。在旧许可到期与后台结束该批次之间，所有者可见 LOCAL_ONLY、REVIEW_ENDING 和 canRequest=false |
| `POST /files/{fileId}/index-rebuilds` | 仅所有者按当前版本及最近一次处理状态申请本地重建 |
| `POST /files/{fileId}/ai-reviews` | 仅所有者按版本、密级、处理批次和策略提交理由、截止时间及操作编号。申请涵盖向量化及辅助问答 |
| `GET /ai-reviews` · `POST /ai-reviews/{id}/decisions` · `DELETE /ai-reviews/{id}` | `MINE` 本人记录（可选 `reviewId`）、`SUBMITTED` 凭 `operationId` 核对本人原提交、`PENDING` 主管待审、`DECIDED` 凭 `reviewId` 核对主管自己的单笔决定。提交与决定核对入口均须指定相应编号，不接受其他组合。无本人回执时返回空页。主管核对处理范围后批准或填写理由驳回。本人撤回待审申请或停止获批的处理，旧向量不能再用 |
| `GET /workspace/archives/{fileId}/download` | 仅具文件权限的原所有者可按确切版本取回当前归档原件。已批准销毁、失权或完整性检查未通过不得交付 |
| `POST /files/{fileId}/destruction-reviews` · `GET /destruction-reviews` | 所有者核对当前归档及全部版本范围后申请。读取本人记录（`scope=MINE`）可选 `fileId` 定位文件。主管待审（`PENDING`）带此条件返回 400。结果不明时本人用 `scope=SUBMITTED&operationId=…` 查申请，仍有资格的审批人用 `scope=DECIDED&reviewId=…` 查本人决定。不能查询他人的申请或决定历史。每份回执仅向申请人返回自己的 operationId，仅向决定人返回自己的 decidedBy，其他视角相应字段为 null |
| `POST /destruction-reviews/{id}/decisions` · `POST /destruction-reviews/{id}/retries` | 其他有权负责人批准或驳回。批准决定和清理完成是两个时刻。部分失败仅重试尚未清理的对象。具体字段见[归档处置](enterprise-disposal.md) |

已登录无相应岗位权限返回 403，不能披露的文件及其申请统一 404。版本、依据或状态变化需要重新确认时返回 409。无法外发或无可验证回答时返回已复核的本地结果，权限变化导致无法确认范围时不交付旧答案。审批、分享与原件权限不相互转换。

### 检索与外发约定

- 正文查询需要 `MANAGE_FILES`。问题去空格后 1 至 512 字，不接受空白、控制符或多余的目标编号。仅 `FILE` 和 `FOLDER` 需要 `targetId`，目录只看本人目录的直属文件。`level` 使用四档代码，`format` 使用 `txt/pdf/docx/xlsx/pptx`。`scopeCount` 是范围内可读版本数，`searchableCount` 是本次能查正文的版本数。结果至多 12 个片段。`route=LOCAL` 时仍可有命中，`answer` 为空。`HYBRID` 的 `citations` 从 1 起对应这次 `sources` 数组，`number` 则是原文件内部的段号。模型只选择已有段落。
- `index-status` 的 `generation` 是当前处理批次。未生成批次时只可刷新。重建需要原样传回 `expectedCurrentVersionId`、`expectedGeneration`，成功 202。旧许可和旧引用失效。已损坏、已回收或不具阅读权限的文件不能检索。
- 外发申请、决定都要提交 `expectedCurrentVersionId`、`expectedGeneration`、`expectedSecurityLevel` 和 `expectedPolicy`。申请另传 `operationId`、1 至 300 字的 `reason` 以及带时区的 `expiresAt`，不得超过 30 天或文件保留期。设置保留期限时同步结束超出该期限的待审外发申请和已批准许可，状态转为 CLOSED，审计原因 RETENTION_CHANGED，旧页面审批返回 409 AI_POLICY_CHANGED。延长保留期不会恢复旧许可。重启后本机索引还未就绪时也不允许批准旧页面上的请求，返回 409 AI_POLICY_CHANGED。此时仍可驳回或撤回。同一操作者和操作编号重试只返回原单，不能改换目标或用途。审批 `decision=APPROVE|REJECT`，拒绝须有 `reason`。申请和决定返回 200 及单笔，停止处理返回 204。列表 `scope=MINE|PENDING`，`page` 从 1 起，`size` 默认 5、上限 100。
- `SOURCE_CHANGED` 表示来源或版本已经改变，`SEARCH_SCOPE_CHANGED` 表示检索过程中可读范围改变，`AI_POLICY_CHANGED` 表示处理条件已改变，均返回 409，需重新核对。任何失败路径都不自动重提问题或扩大外发范围。模型服务不可用时返回已验证的本机结果及具体原因。
