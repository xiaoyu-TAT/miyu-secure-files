/**
 * 只负责企业文件的本机索引和模型外发申请。没有文件原件、密钥和批准后的通用令牌。
 * 表单中的版本、处理批次、密级和规则都来自刚核对的后端视图，不能在失败后自动改填并重发。
 */
import { api, ApiError, isBusinessId, request, securityLevelNames } from './workflow'
import type { FileView, Page, SecurityLevel } from './workflow'

const knownPolicy = 'text-v1.mask-v1.siliconflow-bge-m3.dify-deepseek-flash.v1'
interface Basis {
  fileId: string
  versionId: string
  generation: string | null
  securityLevel: SecurityLevel
  policy: string
}
export interface IndexState extends Basis {
  state: 'QUEUED' | 'READY' | 'FAILED' | 'NO_TEXT'
  count: number
  cloudState: 'LOCAL_ONLY' | 'AVAILABLE' | 'PENDING' | 'WAITING' | 'RUNNING' | 'READY' | 'FAILED' | 'DISABLED'
  reason: string
  canRequest: boolean
  canRebuild: boolean
  reviewId: string | null
  expiresAt: string | null
}
export interface AiReview extends Basis {
  id: string
  generation: string
  versionNumber: number
  name: string
  applicantId: string
  applicantName: string
  reason: string
  status: 'PENDING' | 'APPROVED' | 'EXPIRED' | 'REJECTED' | 'WITHDRAWN' | 'CLOSED'
  requestedAt: string
  expiresAt: string
  decidedAt: string | null
  rejectionReason: string | null
}

// 仅保留定位原审批所需的不可变编号。刷新前后的入口不依赖文件名、用途或审批人的草稿。
export type AiReference = Pick<AiReview, 'id' | 'fileId' | 'versionId' | 'generation'>
/** 申请尚未拿到单号时，id 是客户端同一次提交的操作编号。停止处理时，id 是已核对的申请编号。 */
export type OwnerOperation = AiReference & { scope: 'SUBMITTED' | 'MINE' }
const date = (value: unknown) => typeof value === 'string' && Number.isFinite(Date.parse(value))
const text = (value: unknown) => typeof value === 'string' && !!value.trim()
const ordinary = (value: string) => value === 'PUBLIC' || value === 'INTERNAL'
const changed = () => new Error('当前信息不完整，请刷新后核对。')
const post = (input: unknown, signal: AbortSignal) => ({
  method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(input), signal,
})
export function processingError(error: unknown, writing = false) {
  if (error instanceof ApiError) {
    if (error.status === 409) return '文件或申请已经变化。请刷新后重新核对。'
    if (error.status === 403 || error.status === 404) return '目前无法办理。请刷新页面，检查文件和账号权限。'
    if (error.status === 400) return '请核对用途和期限。有效期不能超过 30 天或文件保留期。'
  }
  return writing ? '暂时无法确认操作结果。请先刷新核对，避免重复提交。' : '暂时读不到最新信息，请稍后刷新。'
}

function confirm(item: Basis) {
  // 新版处理策略必须先向负责人解释清楚。旧页面不能确认不认识的模型和处理范围。
  if (item.policy !== knownPolicy || !ordinary(item.securityLevel) || !isBusinessId(item.generation)) throw changed()
  return { expectedCurrentVersionId: item.versionId, expectedGeneration: item.generation,
    expectedSecurityLevel: item.securityLevel, expectedPolicy: item.policy }
}

function review(item: AiReview) {
  if (!item || !isBusinessId(item.id) || !isBusinessId(item.fileId) || !isBusinessId(item.versionId)
    || !isBusinessId(item.generation) || !isBusinessId(item.applicantId) || !text(item.reason) || !text(item.applicantName)
    || !Number.isInteger(item.versionNumber) || item.versionNumber <= 0 || !ordinary(item.securityLevel)
    || !text(item.name) || !text(item.policy) || !date(item.requestedAt) || !date(item.expiresAt)
    || !['PENDING','APPROVED','EXPIRED','REJECTED','WITHDRAWN','CLOSED'].includes(item.status)
    || (item.decidedAt != null && !date(item.decidedAt))
    || (item.status === 'PENDING' && item.decidedAt != null)
    || (['REJECTED','APPROVED'].includes(item.status) && !date(item.decidedAt))
    || (item.status === 'REJECTED' ? !text(item.rejectionReason) : item.rejectionReason != null)) throw changed()
  return item
}

function validateState(value: IndexState, file: FileView) {
  if (!value || value.fileId !== file.id || value.versionId !== file.currentVersionId || value.securityLevel !== file.securityLevel
    || !Object.hasOwn(securityLevelNames, value.securityLevel) || !text(value.policy)
    || !Number.isSafeInteger(value.count) || value.count < 0 || !text(value.reason)
    || !['QUEUED','READY','NO_TEXT','FAILED'].includes(value.state)
    || !['LOCAL_ONLY','AVAILABLE','PENDING','WAITING','RUNNING','READY','FAILED','DISABLED'].includes(value.cloudState)
    || typeof value.canRequest !== 'boolean' || typeof value.canRebuild !== 'boolean'
    || (value.reviewId != null && (!isBusinessId(value.reviewId) || !date(value.expiresAt)))
    || ((value.canRequest || value.canRebuild) && !isBusinessId(value.generation))) throw changed()
  if (value.canRequest) {
    if (value.reviewId != null || value.state !== 'READY' || value.reason !== 'ELIGIBLE') throw changed()
    confirm(value)
  }
  return value
}

export async function indexState(file: FileView, signal: AbortSignal) {
  return validateState(await api<IndexState>('/files/' + file.id + '/index-status', { signal }), file)
}

export async function rebuildIndex(file: FileView, state: IndexState, signal: AbortSignal) {
  const target = { expectedCurrentVersionId: state.versionId, expectedGeneration: state.generation }
  const result = validateState(await api<IndexState>('/files/' + file.id + '/index-rebuilds', post(target, signal)), file)
  if (!result.generation || result.generation === state.generation || result.reviewId) throw changed()
  return result
}

export async function proposeProcessing(state: IndexState, reason: string, expiresAt: string, operationId: string,
  actor: string, signal: AbortSignal) {
  const input = { ...confirm(state), reason, expiresAt, operationId }
  const response = await request('/files/' + state.fileId + '/ai-reviews', post(input, signal))
  if (response.status !== 200) throw changed()
  const item = review(await response.json())
  if (actor !== item.applicantId || item.fileId !== state.fileId || item.generation !== state.generation
    || item.versionId !== state.versionId || item.securityLevel !== state.securityLevel || item.policy !== state.policy
    || Date.parse(item.expiresAt) !== Date.parse(expiresAt) || item.reason !== reason) throw changed()
  return item
}

export async function listProcessing(mine: boolean, actor: string, page: number, signal: AbortSignal) {
  const query = new URLSearchParams({ scope: mine ? 'MINE' : 'PENDING', page: String(page), size: '5' })
  const result = await api<Page<AiReview>>('/ai-reviews?' + query, { signal })
  if (!result || !Array.isArray(result.items) || result.page !== page || result.size !== 5
    || !Number.isSafeInteger(result.total) || result.total < 0
    || result.items.length !== Math.max(0, Math.min(5, result.total - (page - 1) * 5))
    || new Set(result.items.map(item => item?.id)).size !== result.items.length) throw changed()
  for (const item of result.items) {
    if ((review(item).applicantId === actor) !== mine || (!mine && item.status !== 'PENDING')) throw changed()
    if (!mine) confirm(item)
  }
  return result
}

/**
 * 同一处理批次内可能先驳回再重新申请，必须把申请本身也纳入比较。换页重开时只剩原单编号，
 * 仍需核对同一文件、版本、批次。未离开页面时还应逐项核对审批依据，显示名称不作为身份。
 */
export function sameProcessing(before: AiReview | AiReference, result: AiReview) {
  if (before.id !== result.id || before.fileId !== result.fileId || before.versionId !== result.versionId
    || before.generation !== result.generation) return false
  return !('applicantId' in before) || (before.applicantId === result.applicantId
    && before.versionNumber === result.versionNumber && before.securityLevel === result.securityLevel
    && before.policy === result.policy && before.reason === result.reason
    && before.requestedAt === result.requestedAt && before.expiresAt === result.expiresAt)
}

export async function decideProcessing(item: AiReview, approve: boolean, reason: string, signal: AbortSignal) {
  const input = { ...confirm(item), decision: approve ? 'APPROVE' : 'REJECT', reason: approve ? null : reason }
  const response = await request('/ai-reviews/' + item.id + '/decisions', post(input, signal))
  if (response.status !== 200) throw changed()
  const result = review(await response.json())
  if (!sameProcessing(item, result) || result.status !== (approve ? 'APPROVED' : 'REJECTED')
    || (!approve && result.rejectionReason !== reason)) throw changed()
}

/** 准确查询一笔，禁止用宽泛的申请列表或第一页中“文件名相同”的记录推断结果。 */
async function singleReview(scope: OwnerOperation['scope'] | 'DECIDED', item: AiReference, signal: AbortSignal) {
  if (![item.id, item.fileId, item.versionId, item.generation].every(isBusinessId)) throw changed()
  const key = scope === 'SUBMITTED' ? 'operationId' : 'reviewId'
  const query = new URLSearchParams({ scope, [key]: item.id, page: '1', size: '1' })
  const response = await request('/ai-reviews?' + query, { signal })
  if (response.status !== 200) throw changed()
  const result: Page<AiReview> = await response.json()
  if (result?.page !== 1 || result.size !== 1 || ![0, 1].includes(result.total)
    || !Array.isArray(result.items) || result.total !== result.items.length) throw changed()
  if (!result.total) return null
  const row = review(result.items[0]!)
  if (row.fileId !== item.fileId || row.versionId !== item.versionId || row.generation !== item.generation
    || (scope !== 'SUBMITTED' && row.id !== item.id)) throw changed()
  return row
}

/** 只读核对当前文件所有者提交或停止的申请。服务端按本人和原操作号定位，本页仍须复核返回对象。 */
export async function readOwnerOperation(item: OwnerOperation, actor: string, signal: AbortSignal) {
  const row = await singleReview(item.scope, item, signal)
  if (row && row.applicantId !== actor) throw changed()
  return row
}

/**
 * 仅按准确申请编号核对当前负责人亲自作出的决定。服务端根据会话限定审批人，不能传入其他账号。
 * 已到期、停止、条件变化的原批准保留决定时间。不能将这些历史回执说成当前仍可继续处理。
 */
export async function readProcessingDecision(item: AiReview | AiReference, actor: string, signal: AbortSignal) {
  const row = await singleReview('DECIDED', item, signal)
  if (!row) return null
  if (!sameProcessing(item, row) || row.applicantId === actor || !row.decidedAt || row.status === 'PENDING') throw changed()
  return row
}

export async function stopProcessing(id: string, signal: AbortSignal) {
  if (!isBusinessId(id)) throw changed()
  const response = await request('/ai-reviews/' + id, { method: 'DELETE', signal })
  if (response.status !== 204) throw changed()
}
