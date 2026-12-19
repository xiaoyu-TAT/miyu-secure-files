import type { Audit } from '../api/workflow'

// 列表文案与审计事件码分开维护。历史记录和接口仍使用原码，新增事件漏配时可在追踪详情核对原码。
export const actionLabels: Readonly<Record<string, string>> = {
  LOGIN: '登录',
  AUDIT_EXPORT: '导出审计记录',
  ROLE_POLICY_UPDATED: '更新角色权限与菜单',
  FILE_UPLOAD: '上传文件',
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
  MANAGE_KNOWLEDGE: '管理校园资料库', MANAGE_ROLES: '管理角色配置',
  FILES: '文件工作台', SHARES: '我的分享', APPROVALS: '审批工作台', AUDIT_OVERVIEW: '审计概览',
  AUDIT_EVENTS: '事件检索', AUDIT_DENIED: '拒绝事件', TEAM_KNOWLEDGE: '团队知识库',
  CAMPUS_KNOWLEDGE: '湖南工商大学知识库', ROLE_SETTINGS: '角色与权限',
}

/** 依照事件记录的顺序翻译配置项。未知项保留原码，空列表显示“无”。 */
export function policyText(codes: readonly string[]) {
  return codes.map(code => policyLabels[code] ?? code).join('、') || '无'
}

/** 判定原因补充说明动作的结果，例如请求成功但没有足够的答复依据。 */
export const reasonLabels: Readonly<Record<string, string>> = {
  INVALID_CREDENTIALS: '账号或密码有误',
  QUOTA_EXCEEDED: '超出账号存储配额',
  BASE_ACCESS: '使用已有访问权限',
  ACL_ACTIVE: '使用有效授权',
  ACL_EXPIRED: '授权已过期',
  ACL_REVOKED: '授权已撤销',
  DOWNLOAD_NOT_GRANTED: '没有下载权限',
  NO_GRANT: '没有所需权限',
  DELEGATION_LIMIT: '超出可授予范围',
  RECIPIENT_INACTIVE: '接收成员当前不可用',
  VERSION_CHANGED: '版本已变更',
  FILE_TRASHED: '文件已回收',
  CHECK_TIMED_OUT: '校验等待超时',
  IN_PROGRESS: '已受理',
  RESOLVED: '已解决',
  IGNORED: '已忽略',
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
  CREATOR_PERMISSION_LOST: '创建者已失去分享权限',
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

const knowledgeNames: Readonly<Record<string, string>> = {
  'hutb-public': '湖南工商大学知识库',
  'reimbursement-demo': '合成报销知识库',
}

/** 使用审计接口已返回的文件名和知识库范围。只有编号时显示对象类型，不额外查询资料名称。 */
export function auditObjectName(entry: Audit): string | undefined {
  if (entry.action === 'AUDIT_EXPORT') return entry.exportRows != null ? '审计记录 · ' + entry.exportRows + ' 条' : '审计记录'
  if (entry.knowledgeScope) return knowledgeNames[entry.knowledgeScope] ?? '知识库'
  if (entry.targetName) return entry.targetName
  if (entry.targetId) return '文件'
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
    ['文件授权编号', entry.aclId],
    ['分享编号', entry.shareId],
    ['密级建议编号', entry.classificationRequestId],
  ]
}
