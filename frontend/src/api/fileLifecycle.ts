/**
 * 保留计划、只读归档和降低密级申请。沿用工作台同源会话，仅提交操作者看过的版本和设置。
 * 写入回执须与提交对象逐项一致。响应丢失或残缺时由用户重新读取，避免重复改期或重复申请。
 */
import { api, ApiError, isBusinessId, request, securityLevelNames } from './workflow'
import type { FileView, Page, SecurityLevel } from './workflow'
import { listFileReviews, validFileReview } from './shareReviews'
import type { FileReview } from './shareReviews'

export interface Retention {
  fileId: string
  versionId: string
  revision: number
  retentionUntil: string | null  // 明确的 null 表示未设置，缺字段不能按永久保留处理
}

export interface ArchivedFile {
  versionId: string
  versionCount: number
  totalBytes: number
  destructionStatus: 'PENDING' | 'QUEUED' | 'FAILED' | null
  fileId: string
  name: string
  securityLevel: SecurityLevel
  versionNumber: number
  retentionUntil: string
  archivedAt: string
}

export interface LevelReviewInput {
  expectedCurrentVersionId: string
  expectedSecurityLevel: SecurityLevel
  operationId: string             // 同一次提交或重试共用，只在本人范围内核对回执
  targetLevel: SecurityLevel
  reason: string
}

const levels: SecurityLevel[] = ['PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED']

/** 只给出比当前更低的档位，最接近当前密级的在前。无法辨认的密级不显示候选。 */
export function lowerLevels(level: string) {
  const position = levels.findIndex(item => item === level)
  return position > 0 ? levels.slice(0, position).reverse() : []
}

function isTime(value: unknown): value is string {
  return typeof value === 'string' && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:\d\d)$/.test(value)
    && Number.isFinite(Date.parse(value))
}

function validRetention(plan: Retention, id: string) {
  return !!plan && plan.fileId === id && isBusinessId(plan.fileId) && isBusinessId(plan.versionId)
    && Number.isSafeInteger(plan.revision) && plan.revision >= 0
    && (plan.retentionUntil === null || isTime(plan.retentionUntil))
}

/** 页面停留期间可能已换版。不能借用新版本的修订号替旧页面完成更新。 */
export async function getFileRetention(file: FileView, signal: AbortSignal) {
  const plan = await api<Retention>('/files/' + file.id + '/retention', { signal })
  if (!validRetention(plan, file.id)) throw new Error('保留期信息不完整。')
  if (plan.versionId !== file.currentVersionId) throw new ApiError(409, 'VERSION_CHANGED', '文件已换版。')
  return plan
}

/** 只在用户确认取消时传 null；输入空白、过期或非时间值不能取消现有计划。 */
export async function setFileRetention(plan: Retention, deadline: string | null, signal: AbortSignal) {
  if (!validRetention(plan, plan.fileId) || (deadline !== null && !isTime(deadline))) {
    throw new ApiError(400, 'INVALID_INPUT', '请核对保留期。')
  }
  const response = await request('/files/' + plan.fileId + '/retention', {
    method: 'PUT', signal, headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ expectedCurrentVersionId: plan.versionId, revision: plan.revision, retentionUntil: deadline }),
  })
  const saved: Retention = await response.json()
  if (response.status !== 200 || !validRetention(saved, plan.fileId) || saved.versionId !== plan.versionId
    || saved.revision !== plan.revision + 1 || (deadline === null ? saved.retentionUntil !== null
      : saved.retentionUntil === null || Date.parse(saved.retentionUntil) !== Date.parse(deadline))) {
    throw new Error('保留期设置结果待核对。')
  }
  return saved
}

/** 服务端按当前身份筛选并分页。页码、总数或文件信息不一致时，不显示该页或回退到旧账号数据。 */
export async function listArchives(page: number, size: number, signal: AbortSignal) {
  const data = await api<Page<ArchivedFile>>('/workspace/archives?page=' + page + '&size=' + size, { signal })
  if (!data || data.page !== page || data.size !== size || !Number.isSafeInteger(data.total) || data.total < 0
    || !Array.isArray(data.items) || data.items.length !== Math.max(0, Math.min(size, data.total - (page - 1) * size))
    || !data.items.every(item => item && isBusinessId(item.fileId) && typeof item.name === 'string' && item.name.trim()
      && Number.isSafeInteger(item.versionNumber) && item.versionNumber >= 1
      && isBusinessId(item.versionId) && Number.isSafeInteger(item.versionCount) && item.versionCount >= 1
      && Number.isSafeInteger(item.totalBytes) && item.totalBytes >= 0
      && (item.destructionStatus === null || ['PENDING', 'QUEUED', 'FAILED'].includes(item.destructionStatus))
      && typeof item.securityLevel === 'string' && Object.hasOwn(securityLevelNames, item.securityLevel)
      && isTime(item.retentionUntil) && isTime(item.archivedAt)
      && Date.parse(item.retentionUntil) <= Date.parse(item.archivedAt))
    || new Set(data.items.map(item => item.fileId)).size !== data.items.length) {
    throw new Error('归档信息不完整。')
  }
  return data
}

/** 既核对文件与申请人，也核对两档密级和申请理由，防止将另一笔审批的成功当成本次提交成功。 */
function matchesReview(row: FileReview, file: FileView, input: LevelReviewInput) {
  return validFileReview(row) && row.kind === 'DOWNGRADE' && row.applicant.id === file.owner.id && row.fileId === file.id
    && row.versionId === input.expectedCurrentVersionId && row.versionNumber === file.versionNumber
    && row.securityLevel === input.expectedSecurityLevel && row.targetLevel === input.targetLevel
    && row.reason === input.reason && row.maxAccessCount === null && !row.passwordRequired && !row.watermark
}

export async function requestLevelReview(file: FileView, input: LevelReviewInput, signal: AbortSignal) {
  if (input.expectedCurrentVersionId !== file.currentVersionId || input.expectedSecurityLevel !== file.securityLevel
    || !lowerLevels(file.securityLevel).includes(input.targetLevel) || !isBusinessId(input.operationId)
    || !input.reason.trim() || input.reason.length > 500) throw new ApiError(400, 'INVALID_INPUT', '请核对申请内容。')
  const response = await request('/files/' + file.id + '/classification-reviews', {
    method: 'POST', signal, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(input),
  })
  const row: FileReview = await response.json()
  if (response.status !== 201 || !matchesReview(row, file, input) || row.status !== 'PENDING') {
    throw new Error('降低密级申请待核对。')
  }
  return row
}

/** 断线后只按本人原操作号核对。尚未查到可能是事务仍在进行，不能用新的操作号补交。 */
export async function findLevelReview(file: FileView, input: LevelReviewInput, signal: AbortSignal) {
  const result = await listFileReviews('MINE', 1, 5, signal, input.operationId)
  if (result.total === 0) return undefined
  const row = result.items[0]
  if (result.total !== 1 || !row || !matchesReview(row, file, input)) throw new Error('未能核对原申请。')
  return row
}
