/**
 * 企业正文搜索共用工作台会话。问题、回答和摘录只在当前弹窗的内存中使用。
 * 实际可查范围、外发判断和打开来源前的权限核对均发生在服务端。
 */
import { ApiError, isBusinessId, request, securityLevelNames } from './workflow'
import type { SecurityLevel } from './workflow'

export type SearchScope = 'READABLE' | 'MINE' | 'FOLDER' | 'FILE'
/** 仅表示请求最远尝试到了哪一步，不证明对方已经收到。最终显示本机结果也可能经历过外发。 */
export type CloudAttempt = 'NONE' | 'QUESTION' | 'CONTEXT'
export const searchFormats = ['txt', 'pdf', 'docx', 'xlsx', 'pptx'] as const
export type SearchFormat = typeof searchFormats[number]

export interface SearchQuestion {
  question: string
  scope: SearchScope
  /** 只在指定文件或当前目录时传递，不能将上次选择的编号留在其他范围内。 */
  targetId?: string
  level?: SecurityLevel
  format?: SearchFormat
  cloud: boolean
}

export interface SearchSource {
  fileId: string
  versionId: string
  generation: string
  number: number                   // 同一轮正文处理中的段号，重新打开时必须原样核对
  name: string
  securityLevel: SecurityLevel
  versionNumber: number
  location: string
  excerpt: string                  // 仅接收经过服务端处理的纯文本，不当作网页或链接
}

export interface SearchResult {
  route: 'LOCAL' | 'HYBRID'
  attempt: CloudAttempt
  reason: string
  scopeCount: number
  searchableCount: number
  sources: SearchSource[]
  answer?: string | null
  citations: number[]              // 从 1 开始指向本次 sources 的序号，与来源自身的段号不同
}

/**
 * 只有按标识复核来源允许自动重试。提交问题会触发检索和可能的外发，即使登录恢复也要重新确认。
 * 这里用固定路径区分两种操作，新增路径不能在未决策时默认沿用重试。
 */
async function post<T>(path: '/enterprise-search/query' | '/enterprise-search/sources/resolve',
  body: object, signal: AbortSignal): Promise<T> {
  const response = await request(path, {
    method: 'POST', signal, redirect: 'error',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  }, true, path === '/enterprise-search/sources/resolve' ? true : 'refreshOnly')
  if (response.status !== 200) throw invalidReceipt()
  return response.json() as Promise<T>
}

function invalidReceipt() {
  return new ApiError(502, 'INVALID_SEARCH_RESPONSE', '搜索结果不完整。')
}

function content(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0
}

function validSource(source: SearchSource) {
  return !!source && isBusinessId(source.fileId) && isBusinessId(source.versionId)
    && isBusinessId(source.generation) && Number.isSafeInteger(source.number) && source.number > 0
    && Number.isSafeInteger(source.versionNumber) && source.versionNumber > 0 && content(source.name)
    && content(source.location) && content(source.excerpt) && typeof source.securityLevel === 'string'
    && Object.hasOwn(securityLevelNames, source.securityLevel)
}

/**
 * 每条回答都是服务端从已复核的摘录中选出的原句。只接受一一对应的编号，不解析自由格式的模型文本。
 * 本机模式不能夹带云端回答。回执异常时不自动重提，避免把已经勾选过的云端请求再发一次。
 */
function validAnswer(result: SearchResult, question: SearchQuestion) {
  const { citations, answer, sources } = result
  if (result.attempt !== 'NONE' && result.attempt !== 'QUESTION' && result.attempt !== 'CONTEXT') return false
  if (!question.cloud && result.attempt !== 'NONE') {
    throw new ApiError(502, 'CLOUD_ATTEMPT_MISMATCH', '云端处理记录与本次选择不符。')
  }
  if (result.route === 'LOCAL') return !citations.length && answer == null
  if (!question.cloud || result.route !== 'HYBRID' || result.attempt !== 'CONTEXT' || result.reason !== 'WITH_SOURCES'
    || result.scopeCount !== result.searchableCount || !citations.length || citations.length > 3
    || new Set(citations).size !== citations.length
    || citations.some(n => !Number.isSafeInteger(n) || n < 1 || n > Math.min(8, sources.length))) return false
  return answer === citations.map(n => sources[n - 1]!.excerpt + ' [' + n + ']').join('\n')
}

/** 每次按当前范围提交。数据只在 POST 正文传输，不通过浏览器地址、历史或存储传递问题。 */
export async function queryEnterpriseFiles(question: SearchQuestion, signal: AbortSignal): Promise<SearchResult> {
  const specific = question.scope === 'FOLDER' || question.scope === 'FILE'
  if (specific ? !isBusinessId(question.targetId) : question.targetId !== undefined) {
    throw new ApiError(400, 'INVALID_INPUT', '请重新选择搜索范围。')
  }
  const result = await post<SearchResult>('/enterprise-search/query', question, signal)
  if (!result || !content(result.reason) || !Array.isArray(result.sources) || !Array.isArray(result.citations)
    || !Number.isSafeInteger(result.scopeCount) || !Number.isSafeInteger(result.searchableCount)
    || result.searchableCount < 0 || result.scopeCount < result.searchableCount
    || (question.scope === 'FILE' && result.scopeCount > 1)
    || result.sources.some(source => !validSource(source)
      || (question.scope === 'FILE' && source.fileId !== question.targetId)
      || (question.level && source.securityLevel !== question.level))
    || new Set(result.sources.map(source => source.fileId)).size > result.searchableCount
    || new Set(result.sources.map(source => source.generation + '/' + source.number)).size !== result.sources.length
    || !validAnswer(result, question)) throw invalidReceipt()
  return result
}

/**
 * 只送出来源标识，不回传问题、摘要或模型文字。版本、批次、段落或出处变化时清空旧结果，
 * 避免把过期的引用跳转到当前版本，或把另一份文件的回执当成成功。
 */
export async function resolveEnterpriseSource(source: SearchSource, signal: AbortSignal) {
  const { fileId, versionId, generation, number } = source
  const current = await post<SearchSource>('/enterprise-search/sources/resolve',
    { fileId, versionId, generation, number }, signal)
  if (!validSource(current) || current.fileId !== fileId || current.versionId !== versionId
    || current.generation !== generation || current.number !== number || current.name !== source.name
    || current.versionNumber !== source.versionNumber || current.securityLevel !== source.securityLevel
    || current.excerpt !== source.excerpt || current.location !== source.location) {
    throw new ApiError(409, 'SOURCE_CHANGED', '来源已变化。')
  }
  return { fileId, versionId }
}
