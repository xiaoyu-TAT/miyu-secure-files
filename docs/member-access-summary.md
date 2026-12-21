# 按成员核对文件访问方式

打开“文件授权”，在任一授权记录旁选“访问详情”。仅收到邀请的成员可通过“按成员核对”查找。撤销直接授权后，系统自动显示该成员其余有效的授权和本人发出的邀请。授权历史仍保留在列表中。

## 读取范围

`GET /api/v1/files/{fileId}/access-summary?subjectId={uuid}` 与授权列表使用相同的文件管理权限。服务端从当前会话确定操作人，在文件锁内以同一时刻判定各项期限。缺少文件管理权限时返回 403，文件不可用时返回 404。成员编号无效时返回 400。接口不返回文件正文、分享地址或凭证。

| 字段 | 含义 |
| --- | --- |
| `subjectId` | 所核对的成员，使用账号编号区分同名员工 |
| `scope` | 固定为 `OWN_INVITATIONS_ONLY`。其他人创建的邀请始终不在查询范围内，接口不返回数量或存在性提示 |
| `directGrants` | 该成员仍有效的直接授权，字段沿用授权列表。单独保留的下载授权在缺少查看权时不能用于下载 |
| `invitations` | 由当前操作人发出且对该成员仍可用的邀请，含 `shareId`、`permission`、`expiresAt`、`canRedeem` 和 `ticketUntil` |

已停用或失去文件功能的成员没有当前可用的途径。两项为空时，仍须结合可见范围解释结果。管理者受托发出的邀请还需满足从创建到核对时刻的连续授权。

## 分别判断领取和交付

| `canRedeem` | `ticketUntil` | 管理页显示 |
| --- | --- | --- |
| true | 空 | 还有领取额度，领取时仍需满足分享条件 |
| true | 有值 | 仍可领取，并列出已领凭证的最晚有效时刻 |
| false | 有值 | 额度用尽，已领凭证仍在有效期内，可撤销该成员的邀请 |
| false | 空 | 该成员已无可用资格，此项不返回 |

已领凭证的截止时间同时受邀请和登录会话限制。查询时忽略已失效的会话，访问时服务端重新核验权限。

## 撤销与刷新

撤销单笔授权使用 `DELETE /api/v1/files/{fileId}/acl/{aclId}`。撤销个人邀请使用 `DELETE /api/v1/shares/{shareId}/invitees/{subjectId}`，同时使该成员在这份分享下的已领凭证失效。两项操作均需逐笔确认，撤销后重新读取汇总。写请求结果不明时仅刷新查询。

接口定义见 [OpenAPI](openapi.yaml)，验收场景见 [业务回归](../backend/src/test/java/com/miyu/backend/service/FileWorkflowTests.java) 与 [工作台演练](../frontend/local/verify-workspace.mjs)。
