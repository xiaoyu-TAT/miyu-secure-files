/**
 * 文件分享、降级审批和本人收到的邀请。这里只提供审批内容与站内定位信息。
 * 领取和读文件仍由 ShareInbox 通过原分享接口办理，审批编号本身不能用于取件。
 */
import { api, isBusinessId, request, securityLevelNames } from './workflow'
import type { Page, SecurityLevel, ShareInput, SharePermission, User } from './workflow'

/** 同一张申请的两种可见范围。发起人查看进度，其他有权处理的负责人查看待审单。 */
export interface FileReview {
  id: string
  kind: 'SHARE' | 'DOWNGRADE'
  status: 'PENDING' | 'APPROVED' | 'REJECTED' | 'WITHDRAWN' | 'CLOSED' | 'EXPIRED'
  fileId: string
  fileName: string
  versionId: string
  versionNumber: number
  applicant: User
  reason: string
  securityLevel: SecurityLevel
  targetLevel: SecurityLevel | null // 仅降低密级时填写，原密级见 securityLevel
  permission: SharePermission | null
  invitees: User[]
  expiresAt: string | null          // 申请分享时指定的截止时间，审批等待期间不顺延
  maxAccessCount: number | null
  watermark: boolean
  passwordRequired: boolean         // 只显示是否需要口令，响应中不接收口令
  createdAt: string
  decidedAt: string | null
  comment: string | null            // 驳回理由、审批意见或系统关闭原因
  shareId: string | null            // 分享申请批准后关联的管理编号，不能由此推断当前还能领取
}

/** 本人尚可领取的邀请。领取前不需要也不展示文件名、其他收件人或链接。 */
export interface InvitationNotice {
  shareId: string
  senderName: string
  senderCode: string
  createdAt: string
  expiresAt: string
  permission: SharePermission
  passwordRequired: boolean
}

function hasText(value: unknown): value is string {
  return typeof value === 'string' && !!value.trim()
}
function hasDate(value: unknown) {
  return hasText(value) && Number.isFinite(Date.parse(value))
}
function validPerson(person: User) {
  return person && isBusinessId(person.id) && hasText(person.name)
}
function validPermission(permission: unknown) {
  return permission === 'PREVIEW' || permission === 'DOWNLOAD'
}

/** 未知操作、混杂的两类申请、缺失的版本和范围都不能进入决定或撤回表单。 */
export function validFileReview(row: FileReview) {
  if (!row || !isBusinessId(row.id) || !isBusinessId(row.fileId) || !isBusinessId(row.versionId)
    || !Number.isSafeInteger(row.versionNumber) || row.versionNumber < 1 || !hasText(row.fileName)
    || !validPerson(row.applicant) || !hasText(row.reason) || !Object.hasOwn(securityLevelNames, row.securityLevel)
    || !hasDate(row.createdAt) || !(row.decidedAt === null || hasDate(row.decidedAt))
    || !['PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'CLOSED', 'EXPIRED'].includes(row.status)
    || (row.status === 'REJECTED' ? !hasText(row.comment) : row.comment !== null && typeof row.comment !== 'string')
    || !Array.isArray(row.invitees) || typeof row.passwordRequired !== 'boolean' || typeof row.watermark !== 'boolean') return false
  if (row.kind === 'DOWNGRADE') {
    const levels: SecurityLevel[] = ['PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED']
    return !!row.targetLevel && Object.hasOwn(securityLevelNames, row.targetLevel) && row.invitees.length === 0
      && levels.indexOf(row.targetLevel) < levels.indexOf(row.securityLevel) && row.status !== 'EXPIRED'
      && row.permission === null && row.expiresAt === null && row.shareId === null
  }
  return row.kind === 'SHARE' && row.securityLevel === 'CONFIDENTIAL' && row.targetLevel === null
    && validPermission(row.permission) && hasDate(row.expiresAt) && row.invitees.length > 0
    && row.invitees.every(member => validPerson(member) && member.id !== row.applicant.id)
    && new Set(row.invitees.map(member => member.id)).size === row.invitees.length
    && (row.maxAccessCount === null || (Number.isSafeInteger(row.maxAccessCount) && row.maxAccessCount > 0))
    && (row.status === 'APPROVED' ? isBusinessId(row.shareId) : row.shareId === null)
}

/** 分页和计数采用同一可见范围。页码越界应返回空页，由列表决定是否回到最后一页。 */
function validPage<T>(result: Page<T>, page: number, size: number) {
  return !!result && result.page === page && result.size === size && Number.isSafeInteger(result.total)
    && result.total >= 0 && Array.isArray(result.items)
    && result.items.length === Math.max(0, Math.min(size, result.total - (page - 1) * size))
}

/** 从铃铛进入时只读本人近七天的处理结果。只有完整申请记录能按本人的操作编号核对提交。 */
export async function listFileReviews(scope: 'MINE' | 'RECENT' | 'PENDING', page: number, size = 5, signal?: AbortSignal,
  operationId?: string) {
  const query = new URLSearchParams({ scope, page: String(page), size: String(size) })
  if (operationId !== undefined) {
    if (scope !== 'MINE' || !isBusinessId(operationId)) throw new Error('请从本人申请记录中核对。')
    query.set('operationId', operationId)
  }
  const result = await api<Page<FileReview>>('/file-reviews?' + query, { signal })
  if (!validPage(result, page, size) || !result.items.every(row =>
    validFileReview(row) && (scope === 'MINE' || (scope === 'PENDING' ? row.status === 'PENDING'
      : !!row.decidedAt && ['APPROVED', 'REJECTED', 'EXPIRED', 'CLOSED'].includes(row.status))))
    || new Set(result.items.map(row => row.id)).size !== result.items.length) {
    throw new Error('申请信息不完整，请重新读取申请记录。')
  }
  return result
}

/** 只有完整的 201 回执才能提示提交成功。其他成功码也有可能已写入，由表单核对原操作。 */
export async function createShareReview(share: ShareInput, reason: string, signal: AbortSignal) {
  const response = await request('/share-reviews', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ share, reason }), signal,
  })
  if (response.status !== 201) throw new Error('分享申请结果待核对。')
  const row: FileReview = await response.json()
  // 成员顺序由数据库决定。核对集合和范围，不能因为重名或顺序变化把别的申请当作本次回执。
  const members = new Set(share.inviteeIds)
  if (!validFileReview(row) || row.kind !== 'SHARE' || row.status !== 'PENDING' || row.fileId !== share.fileId
    || row.versionId !== share.expectedCurrentVersionId || row.reason !== reason || row.permission !== share.permission
    || row.invitees.length !== members.size || row.invitees.some(person => !members.has(person.id))
    || !row.expiresAt || Date.parse(row.expiresAt) !== Date.parse(share.expiresAt)
    || row.maxAccessCount !== (share.maxAccessCount ?? null) || row.watermark !== share.watermark
    || row.passwordRequired !== !!share.password) throw new Error('分享申请结果待核对。')
  return row
}

/** 不能把“请求已受理”当作撤回成功。遇到不确定结果，列表只允许先重新读取。 */
export async function withdrawFileReview(id: string, signal: AbortSignal) {
  if (!isBusinessId(id)) throw new Error('请重新核对申请。')
  const response = await request('/file-reviews/' + id, { method: 'DELETE', signal })
  if (response.status !== 204) throw new Error('申请撤回结果待核对。')
}

/** 仅取本人收到的邀请。不能把分享编号解析成外链，也不接收本地传来的其他账号编号。 */
export async function listInvitations(page: number, size: number, signal: AbortSignal) {
  const result = await api<Page<InvitationNotice>>('/workspace/invitations?page=' + page + '&size=' + size, { signal })
  if (!validPage(result, page, size) || !result.items.every(item => item && isBusinessId(item.shareId)
    && hasText(item.senderName) && hasText(item.senderCode) && validPermission(item.permission)
    && hasDate(item.createdAt) && hasDate(item.expiresAt) && typeof item.passwordRequired === 'boolean')
    || new Set(result.items.map(item => item.shareId)).size !== result.items.length) {
    throw new Error('邀请信息不完整，请重新读取收到的邀请。')
  }
  return result
}
