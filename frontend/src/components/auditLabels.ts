import type { Audit } from '../api/workflow'

// 只有专用后台动作可以解释为空账号的系统任务。登录失败等未确认身份的事件不能误标成系统操作。
const automaticActions = new Set([
  'FILE_INDEX_LOCAL', 'FILE_VECTOR_STARTED', 'FILE_VECTOR_READY', 'FILE_VECTOR_FAILED',
  'FILE_ARCHIVED', 'FILE_AI_EXPIRED', 'FILE_DESTRUCTION_CLEANUP',
])

export function auditActor(entry: Audit) {
  if (entry.actorName) return entry.actorName
  return !entry.actorId && automaticActions.has(entry.action) ? '系统自动处理' : '—'
}

// 列表文案与审计事件码分开维护。历史记录和接口仍使用原码，新增事件漏配时可在追踪详情核对原码。
export const actionLabels: Readonly<Record<string, string>> = {
  LOGIN: '登录',
  AUDIT_EXPORT: '导出审计记录',
  ROLE_POLICY_UPDATED: '更新角色权限与菜单',
  FILE_UPLOAD: '上传文件',
  FILE_LEVEL_ADVICE: '分析文件密级',
  FILE_LEVEL_RAISED: '提高文件密级',
  FILE_RETENTION_SET: '设置保留期限',
  FILE_RETENTION_CANCELLED: '取消保留期限',
  FILE_ARCHIVED: '到期归档文件',
  FILE_ARCHIVE_DOWNLOAD: '取回归档文件',
  FILE_DESTRUCTION_REQUEST: '申请销毁归档',
  FILE_DESTRUCTION_APPROVE: '批准销毁',
  FILE_DESTRUCTION_REJECT: '驳回销毁申请',
  FILE_DESTRUCTION_RETRY: '重试清理',
  FILE_DESTRUCTION_CLEANUP: '清理归档文件',
  FILE_INDEX_LOCAL: '准备本机正文查找',
  FILE_INDEX_REBUILD: '重新处理正文',
  FILE_AI_REQUEST: '申请云端处理',
  FILE_AI_APPROVED: '批准云端处理',
  FILE_AI_REJECTED: '驳回云端处理',
  FILE_AI_WITHDRAWN: '停止云端处理',
  FILE_AI_CLOSED: '结束云端处理许可',
  FILE_AI_EXPIRED: '云端处理到期',
  FILE_VECTOR_STARTED: '开始准备相似内容查找',
  FILE_VECTOR_READY: '相似内容已可查找',
  FILE_VECTOR_FAILED: '相似内容暂不可用',
  FILE_SEARCH: '查找企业文件',
  FILE_SEARCH_QUESTION: '允许本次尝试处理脱敏问题',
  FILE_SEARCH_CONTEXT: '允许本次尝试处理脱敏摘录',
  FILE_SEARCH_SOURCE: '返回文件出处',
  FILE_SEARCH_OPEN: '核对文件出处',
  DOWNLOAD_ALERT: '触发下载告警',
  FILE_FOLDER_CREATED: '新建文件夹',
  FILE_VERSIONS: '核对历史版本',
  FILE_VERSION_UPLOADED: '上传新版本',
  FILE_VERSION_RESTORED: '从历史版本恢复',
  FILE_VERSION_DOWNLOAD: '下载指定版本',
  FILE_TRASHED: '移入回收站',
  FILE_RESTORED: '从回收站恢复',
  FILE_MOVED: '移动条目',
  FILE_RENAMED: '重命名条目',
  FILE_UPDATED: '更新条目',
  FILE_FAVORITE: '设置收藏',
  FILE_VIEW: '历史查看（详情或预览）',
  FILE_DETAIL: '打开文件详情',
  FILE_PREVIEW: '预览文件正文',
  FILE_DOWNLOAD: '下载文件',
  ACCESS_REQUEST_SUBMITTED: '提交权限申请',
  ACCESS_REQUEST_DUPLICATE: '重复提交权限申请',
  ACCESS_REQUEST_APPROVED: '批准权限申请',
  ACCESS_REQUEST_REJECTED: '驳回权限申请',
  ACCESS_DECISION: '审批权限申请',
  ACCESS_DECISION_DUPLICATE: '重复审批权限申请',
  ACCESS_SELF_APPROVAL_DENIED: '审批自己的权限申请',
  ACL_VIEW: '查看授权记录',
  ACL_REVOKED: '撤销文件授权',
  ACL_GRANTED: '手工限时授权',
  FILE_CHECK_REQUESTED: '发起文件校验',
  FILE_CHECK_COMPLETED: '结束文件校验',
  FILE_ALERT_HANDLED: '处置文件告警',
  ACCESS_REQUEST_WITHDRAWN: '申请人撤回申请',
  ACCESS_REQUEST_CLOSED: '关闭待审申请',
  // 提交分享或降低密级申请都不会直接改变访问权。用具体的操作区分提交、决定和未生效的终止。
  SHARE_REVIEW_SUBMITTED: '申请分享机密文件',
  SHARE_REVIEW_APPROVED: '批准分享机密文件',
  SHARE_REVIEW_REJECTED: '驳回分享申请',
  SHARE_REVIEW_WITHDRAWN: '撤回分享申请',
  SHARE_REVIEW_CLOSED: '关闭分享申请',
  SHARE_REVIEW_EXPIRED: '分享申请到期',
  LEVEL_REVIEW_SUBMITTED: '申请降低密级',
  LEVEL_REVIEW_APPROVED: '批准降低密级',
  LEVEL_REVIEW_REJECTED: '驳回降低密级申请',
  LEVEL_REVIEW_WITHDRAWN: '撤回降低密级申请',
  LEVEL_REVIEW_CLOSED: '关闭降低密级申请',
  FILE_REVIEW_CLOSED: '关闭文件审批单',
  FILE_REVIEW_DECIDED: '处理文件审批单',
  SHARE_CREATED: '创建分享',
  SHARE_INSPECT: '打开分享',
  SHARE_REDEEM: '领取分享访问权限',
  SHARE_PREVIEW: '查看分享文件',
  SHARE_DOWNLOAD: '下载分享文件',
  SHARE_INVITATION_REVOKED: '撤销收件人邀请',
  SHARE_REVOKED: '撤销分享',
  SHARE_AUTHORITY_LOST: '自动撤销分享',
  CLASSIFICATION_FIXTURE: '领取分级示例',
  CLASSIFICATION_SUGGESTION: '获取密级建议',
  KNOWLEDGE_QUESTION: '知识库提问',
  HUTB_CORPUS_IMPORT: '同步知识库资料',
  HUTB_SOURCE_STATUS: '更新资料状态',
  HUTB_MEMBER_STATUS: '调整校园资料阅读范围',
}

/** 权限拒绝和处理故障分别计数。这里的键同时用于校验审计页面的筛选参数。 */
export const outcomeLabels: Readonly<Record<string, string>> = {
  SUCCESS: '成功',
  DENIED: '已拒绝',
  FAILURE: '失败',
}

/** 审计详情使用事件保存时的代码。新版本增加的权限或菜单仍显示原码，便于核查历史记录。 */
const policyLabels: Readonly<Record<string, string>> = {
  MANAGE_FILES: '文件与分享', UPLOAD_FILES: '上传文件', REQUEST_ACCESS: '提交访问申请',
  APPROVE_ACCESS: '审批访问申请', VIEW_AUDIT: '查阅审计', EXPORT_AUDIT: '导出审计记录', USE_KNOWLEDGE: '使用知识库',
  MANAGE_KNOWLEDGE: '管理知识库', MANAGE_ROLES: '管理角色配置',
  FILES: '文件工作台', SHARES: '我的分享', APPROVALS: '审批工作台', AUDIT_OVERVIEW: '审计概览',
  AUDIT_EVENTS: '事件检索', AUDIT_DENIED: '拒绝事件',
  CAMPUS_KNOWLEDGE: '湖南工商大学知识库', ROLE_SETTINGS: '角色与权限',
}

/** 依照事件记录的顺序翻译配置项。未知项保留原码，空列表显示“无”。 */
export function policyText(codes: readonly string[]) {
  return codes.map(code => policyLabels[code] ?? code).join('、') || '无'
}

/** 判定原因补充说明动作的结果，例如请求成功但没有足够的答复依据。 */
export const reasonLabels: Readonly<Record<string, string>> = {
  INVALID_CREDENTIALS: '账号或密码有误',
  FILE_THREAT_DETECTED: '未通过文件安全检测',
  FILE_SCAN_UNAVAILABLE: '文件安全检测服务不可用',
  QUOTA_EXCEEDED: '超出账号存储配额',
  BASE_ACCESS: '使用已有访问权限',
  ACL_ACTIVE: '使用有效授权',
  ACL_EXPIRED: '授权已过期',
  ACL_REVOKED: '授权已撤销',
  DOWNLOAD_NOT_GRANTED: '没有下载权限',
  DOWNLOAD_CONFIRMATION_REQUIRED: '恢复查看后也能下载，需再次确认',
  NO_GRANT: '没有所需权限',
  DELEGATION_LIMIT: '超出可授予范围',
  RECIPIENT_INACTIVE: '接收成员当前不可用',
  VERSION_CHANGED: '文件版本或密级已变更',
  SOURCE_CHANGED: '查找依据已变化',
  SEARCH_SCOPE_CHANGED: '查找范围已变化',
  LOCAL: '本机查找',
  HYBRID: '已核对云端辅助结果',
  ELIGIBLE: '可单独申请云端处理',
  LOCAL_LEVEL: '按文件密级保留在本机',
  LOCAL_SELECTED: '用户选择本机查找',
  EMPTY_SCOPE: '范围内没有可查找的文件',
  NO_TEXT: '未提取到可查找的文字',
  NO_EVIDENCE: '没有可验证的回答，已改用本机查找',
  SENSITIVE_QUESTION: '问题可能含敏感信息，仅在本机处理',
  SENSITIVE_CONTENT: '内容可能涉及敏感信息',
  PROTECTED_SCOPE: '范围内有受保护的文件，仅在本机处理',
  INCOMPLETE_SCOPE: '范围内有文件未完成处理',
  NOT_APPROVED: '范围内有文件尚未获准外发',
  UNCONFIRMED: '无法确认适合外发',
  MODEL_UNAVAILABLE: '模型服务不可用或回执无法核实',
  VECTOR_UNAVAILABLE: '相似内容查找尚未就绪',
  WITH_SOURCES: '回答已有可核对的出处',
  INDEX_REBUILT: '已安排重新准备正文',
  AI_CONDITIONS_ENDED: '不再满足云端处理条件',
  AI_EXPIRED: '处理许可已到期',
  AI_POLICY_CHANGED: '文件处理规则或状态已变化',
  VECTOR_UNREADABLE: '本机保存的查找数据无法使用',
  VECTOR_FAILED: '相似内容处理失败',
  VECTOR_INTERRUPTED: '没有收到处理结果，未自动重发',
  QUESTION_PERMITTED: '本次允许发送脱敏问题',
  CONTEXT_PERMITTED: '本次允许发送脱敏后的相关摘录',
  INDEX_FAILED: '正文处理失败',
  INDEX_RELOAD_DEFERRED: '暂时读不到原件，稍后会再次尝试',
  INDEX_RELOAD_RECOVERED: '原件已可读取，恢复本机搜索',
  INDEX_RELOAD_EXHAUSTED: '多次未能读取原件，请检查存储后重新处理',
  DESTRUCTION_CHANGED: '归档或清理进度已变化',
  DESTRUCTION_APPROVED: '已批准销毁，不能取件',
  LEVEL_CHANGED: '文件密级已变更',
  LEVEL_RAISED: '文件密级已提高',
  LEVEL_CONFIRMATION_REQUIRED: '需重新确认文件密级',
  CLASSIFICATION_REVIEW_REQUIRED: '所选密级低于建议密级',
  SHARE_REVIEW_REQUIRED: '分享机密文件前须审批',
  FILE_REVIEW_EXISTS: '申请已提交',
  SHARE_ALREADY_CREATED: '邀请已发出',
  SHARE_EXPIRY_INVALID: '分享截止时间不符合要求',
  CLASSIFICATION_REFERENCE_INVALID: '密级建议已失效或不适用于这份文件',
  FILE_TYPE_BLOCKED: '文件类型不受支持',
  FILE_ARCHIVED: '文件已到保留期限',
  RETENTION_CHANGED: '保留期限已变更',
  STATE_CONFLICT: '文件状态或相关人员的权限已变更',
  POLICY_BLOCKED: '不符合文件使用规则',
  FILE_STORAGE_UNAVAILABLE: '无法保存文件',
  SENSITIVE_DOWNLOAD_VOLUME: '短时间内多次下载机密或高度机密文件',
  DOWNLOAD_VOLUME: '短时间内多次下载文件',
  FILE_TRASHED: '文件已回收',
  CHECK_TIMED_OUT: '校验等待超时',
  IN_PROGRESS: '已受理',
  RESOLVED: '已解决',
  IGNORED: '已忽略',
  GRANT_SCOPE_CHANGED: '审批确认后拟新增权限已变化',
  GRANT_COVERED: '已另行授权',
  NOT_FOUND: '找不到涉及对象',
  PREVIEW_UNSUPPORTED: '文件格式不支持预览',
  PREVIEW_UNAVAILABLE: '本次预览生成失败',
  FILE_CONTENT_MISSING: '找不到文件原件',
  FILE_CONTENT_UNREADABLE: '读取文件原件失败',
  FILE_INTEGRITY_FAILED: '原件未通过完整性校验',
  ALREADY_AUTHORIZED: '已拥有申请的权限',
  REQUEST_PENDING: '已有同类申请待审批',
  REQUEST_DECIDED: '该申请已审批',
  EXPORT_LIMIT_EXCEEDED: '匹配记录超过 10,000 条，未生成附件',
  FORBIDDEN: '当前账号未获该操作授权',
  INVALID_INPUT: '条件不符合要求',
  SELF_APPROVAL_FORBIDDEN: '无法审批自己的申请',
  SHARE_AUDIENCE_DENIED: '当前账号未受邀',
  SHARE_INVITATION_REVOKED: '收件人邀请已撤销',
  SHARE_REVOKED: '分享已撤销',
  SHARE_EXPIRED: '分享已过期',
  SHARE_EXHAUSTED: '分享领取次数已用尽',
  SHARE_PASSWORD_INVALID: '分享口令有误',
  SHARE_UNAVAILABLE: '分享暂不可用',
  CREATOR_PERMISSION_LOST: '发起人已失去所需权限',
  CLASSIFICATION_DEMO_READY: '已生成演示建议',
  CLASSIFICATION_DEMO_UNAVAILABLE: '演示建议不可用',
  CLASSIFICATION_LOCAL_READY: '本机模型已给出建议',
  CLASSIFICATION_LOCAL_UNAVAILABLE: '本机模型未给出建议',
  KNOWLEDGE_ANSWERED: '已给出答复',
  KNOWLEDGE_NO_EVIDENCE: '未找到可用于回答的资料',
  HUTB_WEB_ANSWERED: '已返回联网摘要',
  HUTB_WEB_FOUND: '已找到可引用的公开网页',
  HUTB_WEB_SKIPPED: '未形成可联网的公开关键词',
  HUTB_WEB_NO_SOURCE: '未找到可引用的公开网页',
  HUTB_WEB_UNAVAILABLE: '当前联网服务不可用',
  KNOWLEDGE_SOURCE_CHANGED: '资料或访问权限已变化',
  KNOWLEDGE_SCOPE_DENIED: '没有访问该知识库的权限',
  KNOWLEDGE_SESSION_ENDED: '登录会话已结束',
  KNOWLEDGE_UNAVAILABLE: '知识库暂不可用',
  HUTB_CORPUS_SYNCED: '资料已从本地清单同步',
  HUTB_MEMBER_GRANTED: '已加入校园资料阅读范围',
  HUTB_MEMBER_REVOKED: '已移出校园资料阅读范围',
  HUTB_PUBLISHED: '资料已上架',
  HUTB_REMOVED: '资料已下架',
}

/** 同一原因在不同环节有不同含义。待审失效时还没有发出邀请，不能把它说成已发分享过期。 */
export function auditReason(entry: Audit) {
  if (!entry.reasonCode) return
  if (entry.action === 'FILE_REVIEW_DECIDED' && entry.reasonCode === 'SELF_APPROVAL_FORBIDDEN') {
    return '申请人和收件人不能审批本单'
  }
  if (entry.action === 'SHARE_REVIEW_EXPIRED' && entry.reasonCode === 'SHARE_EXPIRED') {
    return '审批前已到分享截止时间，未发出邀请'
  }
  // 文件分析的业务结果另有专门字段。技术代码在详情中保留，表格里只展示一次建议状态。
  if (entry.action === 'FILE_LEVEL_ADVICE' && entry.classificationStatus === entry.reasonCode) return
  return reasonLabels[entry.reasonCode] ?? '原因见追踪详情'
}

/** 使用审计接口已返回的文件名和知识库范围。只有编号时显示对象类型，不额外查询资料名称。 */
export function auditObjectName(entry: Audit): string | undefined {
  if (entry.action === 'AUDIT_EXPORT') return entry.exportRows != null ? '审计记录 · ' + entry.exportRows + ' 条' : '审计记录'
  if (entry.knowledgeScope) return entry.knowledgeScope === 'hutb-public' ? '湖南工商大学知识库' : '历史知识库记录'
  if (entry.targetName) return entry.targetName
  if (entry.targetId) return '文件'
  if (entry.aiReviewId) return '云端处理申请'
  if (entry.destructionReviewId) return '销毁申请'
  if (entry.fileReviewId) return '文件审批单'
  if (entry.shareId) return '指定收件人分享'
  if (entry.aclId) return '文件授权'
  if (entry.accessRequestId) return '权限申请'
  if (entry.classificationRequestId) return '密级建议'
}

/** 把可在当前页面检索的编号按类型标清。知识库来源的编号另行展示，它们用途是定位资料和版本。 */
export function auditSearchIds(entry: Audit): Array<[string, string | null]> {
  return [
    ['事件编号', entry.id],
    ['请求编号', entry.requestId],
    ['文件编号', entry.targetId],
    ['权限申请编号', entry.accessRequestId],
    ['文件审批编号', entry.fileReviewId],
    ['云端处理申请编号', entry.aiReviewId],
    ['销毁申请编号', entry.destructionReviewId],
    ['文件授权编号', entry.aclId],
    ['分享编号', entry.shareId],
    ['密级建议编号', entry.classificationRequestId],
  ]
}
