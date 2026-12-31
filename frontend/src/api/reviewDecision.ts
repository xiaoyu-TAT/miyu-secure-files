/**
 * 负责人只能对一份不可变的申请作出决定。接口不接收替换收件人、动作、密级或截止时间的字段。
 * 提交后若无法确定结果，调用方保留“待核对”提示，不代表用户重提。
 */
import { isBusinessId, request, type Page } from './workflow'
import { validFileReview, type FileReview } from './shareReviews'

export type Decision = 'APPROVE' | 'REJECT'
// 刷新后只保留查找原单所必需的编号。审批理由、姓名、文件名、决定和草稿均不写入浏览器。
export type ReviewReference = Pick<FileReview, 'id' | 'fileId' | 'versionId'>

/**
 * 同一页面内须比对申请人、用途和操作范围。显示称呼可以在此期间更改。
 * 跨页面只能按不可变的申请、文件和版本编号找回本人的历史决定，不能据此断言上次请求成功。
 */
export function sameReview(before: FileReview | ReviewReference, result: FileReview) {
  if (before.id !== result.id || before.fileId !== result.fileId || before.versionId !== result.versionId) return false
  if (!('invitees' in before)) return true
  const fields: (keyof FileReview)[] = ['versionNumber', 'kind', 'securityLevel',
    'targetLevel', 'permission', 'expiresAt', 'reason', 'createdAt', 'maxAccessCount', 'watermark', 'passwordRequired']
  const members = new Set(before.invitees.map(person => person.id))
  return fields.every(field => before[field] === result[field]) && before.applicant.id === result.applicant.id
    && result.invitees.length === members.size && result.invitees.every(person => members.has(person.id))
}

export async function decideReview(item: FileReview, decision: Decision, comment: string, signal: AbortSignal) {
  const response = await request('/file-reviews/' + item.id + '/decisions', {
    method: 'POST', signal, headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ decision, expectedCurrentVersionId: item.versionId, comment: comment.trim() }),
  })
  if (response.status !== 200) throw new Error('审批回执尚未确认。')
  const result: FileReview = await response.json()
  if (!validFileReview(result) || !sameReview(item, result) || result.status !== (decision === 'APPROVE' ? 'APPROVED' : 'REJECTED')
    || !result.decidedAt || (result.comment ?? '') !== comment.trim()) {
    throw new Error('请重新核对审批结果。')
  }
  return result
}

/**
 * 只读核对本人已完成的决定。无记录可能是服务器尚在处理，也可能是别的负责人已做决定。
 * 结果还须与原申请的版本、对象和动作完全匹配，不能从待审列表消失推断为成功。
 */
export async function readDecision(item: FileReview | ReviewReference, signal: AbortSignal) {
  if (!isBusinessId(item.id) || !isBusinessId(item.fileId) || !isBusinessId(item.versionId)) {
    throw new Error('申请编号无效。')
  }
  const query = new URLSearchParams({ scope: 'DECIDED', reviewId: item.id, page: '1', size: '1' })
  const response = await request('/file-reviews?' + query, { signal })
  if (response.status !== 200) throw new Error('审批记录尚未确认。')
  const result: Page<FileReview> = await response.json()
  if (result?.page !== 1 || result.size !== 1 || ![0, 1].includes(result.total)
    || !Array.isArray(result.items) || result.items.length !== result.total) throw new Error('审批回执不可用。')
  if (!result.total) return null
  const row = result.items[0]
  if (!validFileReview(row) || !sameReview(item, row) || !row.decidedAt
    || !['APPROVED', 'REJECTED'].includes(row.status)) throw new Error('审批回执与原申请不符。')
  return row
}
