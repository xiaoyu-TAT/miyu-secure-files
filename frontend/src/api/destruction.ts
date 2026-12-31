/**
 * 已归档文件的专用 API。只有确认版本、总数、大小、在办状态全都
 * 齐备时才显示取件或销毁入口。任何不完整回执都需要重新核对，不能替用户再次提交销毁。
 */
import { api, isBusinessId, request, securityLevelNames, type IntegrityCheck, type Page } from './workflow'
import type { ArchivedFile } from './fileLifecycle'

type Status = NonNullable<ArchivedFile['destructionStatus']> | 'REJECTED' | 'COMPLETED'
type Scope = Omit<ArchivedFile, 'destructionStatus' | 'retentionUntil'>
export type Archive = ArchivedFile
export type Disposal = Scope & {
  id: string, applicantId: string, applicantName: string, reason: string, status: Status, requestedAt: string,
  operationId: string | null, decidedBy: string | null,
  attempt: number, clearedCount: number, decidedAt: string | null, rejectionReason: string | null, completedAt: string | null
}

/**
 * 核对申请时 id 是原操作号，清理重试还须比对已批准的单号。核对决定时 id 是原申请号。
 * 这些编号只能定位记录，不能代替会话或赋予读取文件的能力。
 */
export type DisposalReference = Pick<Disposal, 'id' | 'fileId' | 'versionId' | 'applicantId'> & { retryId?: string }
export type ReceiptScope = 'SUBMITTED' | 'DECIDED'

export const disposalStates: Record<Status, string> = {
  PENDING: '等待审批', QUEUED: '已批准，正在清理', FAILED: '清理未完成', REJECTED: '已驳回', COMPLETED: '已清理',
}

const timestamp = (value: unknown): value is string => typeof value === 'string'
  && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:\d\d)$/.test(value)
  && Number.isFinite(Date.parse(value))
const present = (value: unknown): value is string => typeof value === 'string' && value.trim().length > 0
const count = (value: number) => Number.isSafeInteger(value) && value >= 0

function validScope(item: Scope) {
  return !!item && isBusinessId(item.fileId) && isBusinessId(item.versionId) && present(item.name)
    && typeof item.securityLevel === 'string' && Object.hasOwn(securityLevelNames, item.securityLevel)
    && count(item.versionNumber) && item.versionNumber >= 1 && timestamp(item.archivedAt)
    && count(item.versionCount) && item.versionCount >= 1 && count(item.totalBytes)
}

function validReview(item: Disposal) {
  if (!validScope(item) || !isBusinessId(item.id) || !isBusinessId(item.applicantId) || !present(item.applicantName)
    || !present(item.reason) || !timestamp(item.requestedAt) || !count(item.attempt)
    || !count(item.clearedCount) || item.clearedCount > item.versionCount) return false
  if (item.status === 'PENDING') return item.attempt === 0 && item.clearedCount === 0 && item.decidedAt === null
    && item.rejectionReason === null && item.completedAt === null
  if (!timestamp(item.decidedAt)) return false
  if (item.status === 'REJECTED') return item.attempt === 0 && item.clearedCount === 0 && present(item.rejectionReason)
    && item.completedAt === null
  if (item.attempt < 1 || item.rejectionReason !== null) return false
  if (item.status === 'COMPLETED') return item.clearedCount === item.versionCount && timestamp(item.completedAt)
  return (item.status === 'QUEUED' || item.status === 'FAILED') && item.completedAt === null
}

const path = '/destruction-reviews'

/** 两个可空字段均须明确返回。本人申请不带经办人编号，主管只有在本人已决定的回执才见自己的编号。 */
function visible(row: Disposal, scope: ReceiptScope | 'MINE' | 'PENDING', actor: string) {
  if (!validReview(row) || !isBusinessId(actor)) return false
  if (scope === 'MINE' || scope === 'SUBMITTED') {
    return row.applicantId === actor && isBusinessId(row.operationId) && row.decidedBy === null
  }
  if (row.applicantId === actor || row.operationId !== null) return false
  return scope === 'PENDING' ? row.status === 'PENDING' && row.decidedBy === null
    : row.status !== 'PENDING' && row.decidedBy === actor
}

/** 同一接口的两个可见范围不可混用。本人页拒收别人的申请，主管页拒收本人或非待审申请。 */
export async function listDisposals(scope: 'MINE' | 'PENDING', actorId: string, page: number, size: number,
  signal: AbortSignal, fileId?: string) {
  if (fileId !== undefined && (scope !== 'MINE' || !isBusinessId(fileId))) throw new Error('请重新核对归档文件。')
  const filter = fileId ? '&fileId=' + fileId : ''
  const data = await api<Page<Disposal>>(path + '?scope=' + scope + '&page=' + page + '&size=' + size + filter, { signal })
  if (!isBusinessId(actorId) || !data || data.page !== page || data.size !== size || !count(data.total)
    || !Array.isArray(data.items) || data.items.length !== Math.max(0, Math.min(size, data.total - (page - 1) * size))
    || data.items.some(row => !visible(row, scope, actorId) || (fileId && row.fileId !== fileId))
    || new Set(data.items.map(row => row.id)).size !== data.items.length) {
    throw new Error('销毁记录不完整，请刷新后核对。')
  }
  return data
}

/** 从标签页恢复前先校验编号和身份。申请人只能查自己的操作，审批人不得查询自己发起的申请。 */
export function validReference(item: DisposalReference, scope: ReceiptScope, actor: string) {
  return !!item && [item.id, item.fileId, item.versionId, item.applicantId, actor].every(isBusinessId)
    && (scope === 'SUBMITTED' ? item.applicantId === actor && (item.retryId === undefined || isBusinessId(item.retryId))
      : item.applicantId !== actor && item.retryId === undefined)
}

/**
 * 空页只表示这次查询没有读到本人回执。不能按文件名或最近一条记录猜测结果。
 * 核对重试时返回原单当前进度，不能从进度倒推出是哪个标签页触发了重试。
 */
export async function readDisposalReceipt(item: DisposalReference, scope: ReceiptScope, actor: string, signal: AbortSignal) {
  const invalid = () => new Error('未能核对这次销毁记录。')
  if (!validReference(item, scope, actor)) throw invalid()
  const key = scope === 'SUBMITTED' ? 'operationId' : 'reviewId'
  const query = new URLSearchParams({ scope, [key]: item.id, page: '1', size: '1' })
  const response = await request(path + '?' + query, { signal })
  if (response.status !== 200) throw invalid()
  const result: Page<Disposal> = await response.json()
  if (result?.page !== 1 || result.size !== 1 || ![0, 1].includes(result.total)
    || !Array.isArray(result.items) || result.items.length !== result.total) throw invalid()
  if (!result.total) return null
  const row = result.items[0]
  if (!visible(row, scope, actor) || row.applicantId !== item.applicantId || row.fileId !== item.fileId
    || row.versionId !== item.versionId || (scope === 'SUBMITTED' ? row.operationId !== item.id : row.id !== item.id)
    || (item.retryId && (row.id !== item.retryId || row.attempt < 1))) throw invalid()
  return row
}

/** 两个读原件的入口都与审批共用这条规则。判断只用于当前界面，最终仍由服务端在文件锁内核对。 */
export function mayReadArchive(item: Archive) {
  return validScope(item) && (item.destructionStatus === null || item.destructionStatus === 'PENDING')
}

/**
 * 初次由用户明确发起，随后凭本次回执编号读取进度。成功时需核对当前账号、版本和实测值；
 * 不把其他记录、空实测值或格式错误的应答误报成“文件一致”。界面只保留跟进任务所需信息。
 */
export async function recheckArchive(item: Archive, owner: string, signal: AbortSignal, task?: string) {
  if (!mayReadArchive(item) || !isBusinessId(owner) || (task !== undefined && !isBusinessId(task))) {
    throw new Error('归档状态已变化，请刷新。')
  }
  const response = task
    ? await request('/integrity-checks/' + task, { signal })
    : await request('/files/' + item.fileId + '/integrity-checks?versionId=' + item.versionId,
      { method: 'POST', signal }, true, 'refreshOnly')
  const row: IntegrityCheck & { requestedBy: string, createdAt: string } = await response.json()
  if (response.status !== (task ? 200 : 202) || !row || !isBusinessId(row.id)
    || (task ? row.id !== task : row.status !== 'PENDING') || row.fileId !== item.fileId
    || row.versionId !== item.versionId || row.requestedBy !== owner || !timestamp(row.createdAt)
    || !count(row.attempts) || !['PENDING','VERIFIED','FAILED','UNAVAILABLE','SUPERSEDED'].includes(row.status)
    || (row.status === 'PENDING' ? row.finishedAt !== null : !timestamp(row.finishedAt))
    || typeof row.expectedSha256 !== 'string' || !/^[a-f0-9]{64}$/.test(row.expectedSha256)
    || (row.status === 'VERIFIED' && (row.actualSha256 !== row.expectedSha256 || row.attempts < 1))) {
    throw new Error('未能核对复检结果。')
  }
  return { id: row.id, status: row.status, finishedAt: row.finishedAt }
}

/** 归档专用附件不走普通下载接口，也不能接受网关登录页或 JSON 错误作为本地文件。 */
export async function downloadArchive(item: Archive, signal: AbortSignal) {
  if (!mayReadArchive(item)) {
    throw new Error('归档状态已变化，请刷新。')
  }
  const response = await request('/workspace/archives/' + item.fileId + '/download?versionId=' + item.versionId, { signal })
  if (response.status !== 200 || !/^application\/octet-stream(?:;|$)/i.test(response.headers.get('Content-Type') ?? '')
    || !/^attachment(?:;|$)/i.test(response.headers.get('Content-Disposition') ?? '')) {
    throw new Error('未收到归档原件，请刷新后重试。')
  }
  return response.blob()
}

const expected = (row: Scope) => ({ expectedCurrentVersionId: row.versionId,
  expectedVersionCount: row.versionCount, expectedTotalBytes: row.totalBytes })

/** 逐项核对本次操作的文件、版本和申请人，不把其他文件的成功回执显示给当前用户。 */
async function write(target: string, body: object, expectedStatus: number, original: Scope, owner: string, signal: AbortSignal) {
  // 即使重新登录到同一账号也不自动重放写操作。调用者保留当前原单并引导用户自行核对。
  const response = await request(target, {
    method: 'POST', signal, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  }, true, 'refreshOnly')
  const row: Disposal = await response.json()
  if (response.status !== expectedStatus || !validReview(row) || row.applicantId !== owner || row.fileId !== original.fileId
    || row.name !== original.name || row.versionId !== original.versionId || row.versionCount !== original.versionCount
    || row.versionNumber !== original.versionNumber || row.securityLevel !== original.securityLevel
    || row.archivedAt !== original.archivedAt || row.totalBytes !== original.totalBytes) {
    throw new Error('未能核对本次销毁记录。')
  }
  return row
}

export async function submitDisposal(item: Archive, owner: string, reason: string, operationId: string, signal: AbortSignal) {
  const row = await write('/files/' + item.fileId + path, { operationId, ...expected(item), reason: reason.trim() },
    200, item, owner, signal)
  if (!visible(row, 'SUBMITTED', owner) || row.operationId !== operationId || row.reason !== reason.trim()) {
    throw new Error('未能核对销毁申请。')
  }
  return row
}

/** 决策范围来自用户正在确认的快照，不读取页面刷新后新出现的条目。驳回理由单独发送。 */
export async function decideDisposal(item: Disposal, actor: string, decision: 'APPROVE' | 'REJECT', reason: string, signal: AbortSignal) {
  if (!visible(item, 'PENDING', actor)) throw new Error('请重新核对待审记录。')
  const body = decision === 'APPROVE' ? { decision, ...expected(item) } : { decision, reason: reason.trim() }
  const row = await write(path + '/' + item.id + '/decisions', body, 200, item, item.applicantId, signal)
  if (!visible(row, 'DECIDED', actor) || row.id !== item.id || row.reason !== item.reason || row.requestedAt !== item.requestedAt
    || (decision === 'APPROVE' ? row.status !== 'QUEUED' || row.attempt !== 1
      : row.status !== 'REJECTED' || row.rejectionReason !== reason.trim())) throw new Error('未能核对审批结果。')
  return row
}

export async function retryDisposal(item: Disposal, signal: AbortSignal) {
  const row = await write(path + '/' + item.id + '/retries', { expectedAttempt: item.attempt }, 202, item, item.applicantId, signal)
  if (!visible(row, 'SUBMITTED', item.applicantId) || row.operationId !== item.operationId || row.id !== item.id
    || row.status !== 'QUEUED' || row.attempt !== item.attempt + 1 || row.decidedAt !== item.decidedAt
    || row.clearedCount !== item.clearedCount) throw new Error('未能核对清理进度。')
  return row
}
