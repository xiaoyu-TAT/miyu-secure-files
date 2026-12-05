# 密屿 · 接口文档

版本 0.1.0。接口前缀为 `/api/v1`，本地 Spring Boot 地址为 `http://localhost:8080`。导入 [openapi.yaml](./openapi.yaml) 可查看 68 项操作的请求、响应、字段与错误结构。文档为开发契约，浏览器演示以本地数据执行这些业务流程。

## 页面与接口

下表路径均相对于 `/api/v1`。末列使用 OpenAPI 的 `operationId`，可直接在导入后的接口中搜索。

| Figma / 浏览器入口 | 请求与行为 | 关联操作 |
| --- | --- | --- |
| 08 登录 / `#login` | 企业邮箱登录，读取当前身份，续期、退出、密码重置 | `login`、`getProfile`、`refreshSession`、`logout`、`requestPasswordReset`、`confirmPasswordReset` |
| 01 工作台、13 侧栏收起 / `#home` | 角色范围统计、最近文件、全局搜索 | `getDashboard`、`listFiles` |
| 02 全部文件、10 移动列表、11 搜索无结果 / `#files` | 文件名或所有者查询，文件范围、目录、类型、密级、排序、分页，创建目录、收藏、重命名和移动 | `listFiles`、`createFolder`、`setFavorite`、`updateFile`、`copyFile`、`trashFile` |
| 09 上传文件 | 获取允许类型和大小，逐件 multipart 提交，独立处理各件成功或失败 | `getFileCapabilities`、`uploadFile` |
| 03 文件预览 / 文件详情 | 读取元数据，再按响应能力请求预览或下载，查询或恢复版本，发起并查询完整性校验 | `getFile`、`previewFile`、`downloadFile`、`listVersions`、`uploadVersion`、`downloadVersion`、`restoreVersion`、`startIntegrityCheck`、`getIntegrityCheck` |
| 06 安全分享、07 分享已创建 / `#shares` | 搜索可邀请成员，创建链接，查看或撤销分享 | `listDirectoryUsers`、`createShare`、`listShares`、`getShare`、`revokeShare` |
| 分享接收页 / `#s/{id}` | 查询状态，验证身份或口令，获取短期凭证后读取内容 | `inspectShareLink`、`redeemShareLink`、`previewSharedFile`、`downloadSharedFile` |
| 12 权限不足、04 权限管理 / `#access` | 申请访问、查看状态、批准或驳回、维护直接 ACL | `requestAccess`、`listAccessRequests`、`getAccessRequest`、`decideAccessRequest`、`listAcl`、`createAcl`、`deleteAcl` |
| 04 权限管理的成员、部门、角色选项卡 | 管理组织账号，分配角色，维护部门和功能权限 | `listUsers`、`createUser`、`getUser`、`updateUser`、`resetUserPassword`、`listDepartments`、`createDepartment`、`updateDepartment`、`deleteDepartment`、`listRoles`、`createRole`、`updateRole`、`listPermissionCatalog` |
| 回收站 / `#trash` | 列表、恢复、永久清理 | `listTrash`、`restoreTrash`、`purgeTrash` |
| 05 审计日志与告警 / `#audit`、`#alerts` | 日期和业务条件过滤、查看详情、导出 CSV、处理告警 | `getAuditSummary`、`listAuditEvents`、`getAuditEvent`、`exportAuditEvents`、`listAlerts`、`getAlert`、`updateAlert` |
| 安全策略 / `#policy` | 查询和更新策略 | `getSecurityPolicy`、`saveSecurityPolicy` |
| 个人设置 / `#profile`、`#activity` | 资料、外观、修改密码和个人活动 | `getProfile`、`updateProfile`、`changePassword`、`listMyActivity` |

Figma 中“企业 SSO”是示意入口。MVP 采用企业邮箱和密码，SSO 集成保留为后续扩展。“搜索文件名称、内容或所有者”在 MVP 收敛为文件名和所有者匹配。分享水印按预览产物渲染，下载能力单独授权。

## 通用约定

| 项目 | 约定 |
| --- | --- |
| 身份 | 登录、刷新返回短期 JWT。受保护接口使用 `Authorization: Bearer <accessToken>`。刷新凭证通过同源 HttpOnly Cookie 轮换。浏览器端合并并发刷新，续期失败返回登录页。 |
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

`POST /files` 使用 `multipart/form-data`，字段为 `file`、`securityLevel` 以及可选 `parentId`。服务端以实际文件类型、名称、大小和配额进行校验，默认单个文件限 100 MiB。成功返回 `FileDetail`，其中 `id`、`currentVersionId` 可用于详情、预览和版本管理。上传文件名冲突时可改名重试，或者显式上传新版本。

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

创建返回 201 和 `url`。完整链接只在创建响应返回。调用接收入口时先读取分享状态，再提交 `POST /public/shares/{linkToken}/sessions`。有口令时使用 `password` 字段。受邀、企业链接需要有效 JWT，访问内容使用 `X-Share-Ticket`。每个新兑换的分享会话扣一次额度，已兑换会话仍可用至其失效。分享撤销、到期、文件回收、策略不再允许时立即拒绝后续读取。无下载权限访问下载路由应返回 403。日志记录访问结果和分享 ID，并对原始链接令牌、分享口令和访问凭证脱敏。

### 访问申请和审批

- `GET /files/{fileId}` 对可申请的直接入口返回 403。错误码为 `ACCESS_REQUESTABLE`，`details.requestablePermissions` 返回允许申请的动作。
- `POST /files/{fileId}/access-requests` 的请求体可为 `{"permissions":["VIEW"],"reason":"核对项目预算"}`。同一用户和文件存在待审申请时返回 `REQUEST_PENDING`，在 `details.accessRequestId` 中提供现有申请。
- 管理员通过 `GET /access-requests?scope=REVIEW&status=PENDING` 获取队列，通过 `POST /access-requests/{requestId}/decisions` 提交 `decision` 和可选 `expiresAt`。驳回要求 `reason`。获批后员工重新读取文件，服务端基于新 ACL 判断。重复处理返回 `REQUEST_DECIDED`。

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
| 403 | `FORBIDDEN`、`ACCESS_REQUESTABLE`、`SHARE_AUDIENCE_DENIED`、`SHARE_PASSWORD_INVALID` | 显示禁止访问。仅可申请情形提供申请入口 |
| 404 | `NOT_FOUND` | 显示资源不可用 |
| 409 | `NAME_CONFLICT`、`VERSION_CHANGED`、`REQUEST_PENDING`、`REQUEST_DECIDED`、`RESTORE_LOCATION_UNAVAILABLE` | 保留输入并刷新相关页面状态 |
| 410 | `SHARE_UNAVAILABLE` | 读取 `details.status` 显示过期、撤销、额度用尽或文件不可用 |
| 413 / 415 | `FILE_TOO_LARGE`、`FILE_TYPE_BLOCKED`、`PREVIEW_UNSUPPORTED` | 显示上传约束或替代下载入口 |
| 422 | `POLICY_BLOCKED`、`EXPORT_LIMIT_EXCEEDED` | 展示策略限制或要求缩窄导出范围 |
| 423 / 429 | `ACCOUNT_LOCKED`、`RATE_LIMITED` | 显示锁定状态或按 `Retry-After` 提示 |
| 500 | `INTERNAL_ERROR` | 提供重试和追踪编号 |

联调验收可在 Apifox 或 Swagger UI 导入契约，按普通员工、管理员、审计员顺序验证。先用员工身份上传并搜索，确认无结果响应。再以同一员工申请访问受限文件，检查 403、审批前后和重复审批结果。然后创建仅预览分享，检查不在受邀范围、下载被拒和撤销后 410。最后校验并恢复旧版本，执行软删除和恢复，使用审计员身份查询导出并验证处置权限边界。实际响应验证依赖 Spring Boot 接口实现。

格式参考 [OpenAPI 3.0.3 规范](https://spec.openapis.org/oas/v3.0.3)。
