/** HTTPS 工作台的业务契约。访问令牌只在内存中保存，刷新凭证由浏览器通过 HttpOnly Cookie 管理。 */
export interface User { id: string; name: string }
export interface Profile extends User { email: string; roleCodes: string[]; roleNames: string[]; permissions: string[]; menus: string[] }
export interface FileView {
  id: string; name: string; owner: User; permissions: string[]; sizeBytes: number;
  securityLevel: string; currentVersionId: string; previewAvailable: boolean; requestApplicantId: string | null;
}
export interface Capabilities {
  maxUploadBytes: number; quotaBytes: number; allowedExtensions: string[]; attachmentOnlyExtensions: string[];
  shareMaxDays: number;
  /** 旧服务可能省略该字段，界面相应显示“按服务端默认期限”。 */
  approvalDefaultDays?: number;
  classificationDemoAvailable: boolean;
  localClassificationEnabled: boolean;
}
export const securityLevelNames = { PUBLIC: '公开', INTERNAL: '内部', CONFIDENTIAL: '机密', RESTRICTED: '高度机密' } as const
export type SecurityLevel = keyof typeof securityLevelNames
export type ClassificationFixture = 'PUBLIC_NOTICE' | 'INTERNAL_GUIDE' | 'CONFIDENTIAL_RECORD' | 'RESTRICTED_POLICY'
export type ClassificationSample = ClassificationFixture | 'UNAVAILABLE'
export type ClassificationStatus = 'AVAILABLE' | 'UNAVAILABLE' | 'NOT_REQUESTED'
export interface ClassificationSuggestion {
  requestId: string; source: 'LOCAL_MOCK' | 'LOCAL_MODEL'; status: Exclude<ClassificationStatus, 'NOT_REQUESTED'>;
  suggestedSecurityLevel: SecurityLevel | null; reason: string;
  modelVersion: string | null; expiresAt: string | null;
}
export interface AccessRequest {
  id: string; fileId: string; fileName: string | null; applicant: User; permissions: string[];
  status: string; reason: string; grantStatus: string | null;
  createdAt: string; decidedAt: string | null; decisionReason: string | null; expiresAt: string | null;
  decidedBy: User | null; aclId: string | null;
}
export interface Acl { id: string; subjectName: string; permissions: string[]; status: string; expiresAt: string }
export interface Audit {
  id: string; action: string; actorName: string | null; targetName: string | null; outcome: string; reasonCode: string | null;
  requestId: string; targetId: string | null; accessRequestId: string | null; aclId: string | null;
  shareId: string | null; occurredAt: string;
  classificationStatus: ClassificationStatus | null; confirmedSecurityLevel: SecurityLevel | null;
  classificationRequestId: string | null;
  knowledgeScope: string | null;
  knowledgeSources: Array<{ fileId: string; versionId: string }>;
  /** 策略变更事件保留生效版本和当时保存的完整配置，历史事件可能省略这些字段。 */
  policyRoleId?: string | null; policyVersion?: number | null; policyMenus?: string[]; permissions?: string[];
}
export interface Page<T> { items: T[]; page: number; size: number; total: number }
export interface KnowledgeScope { id: string; name: string; mode: 'EXTRACTIVE'; canRead: boolean; manage: boolean }
export interface CampusWebAnswer {
  status: 'FOUND' | 'ANSWERED' | 'NO_OFFICIAL_SOURCE' | 'UNAVAILABLE' | 'SKIPPED';
  answer: string; citations: Array<{ title: string; url: string; publishedAt?: string; snippet?: string }>;
}
export interface KnowledgeAnswer {
  requestId: string; mode: 'EXTRACTIVE' | 'GENERATED'; status: 'ANSWERED' | 'INSUFFICIENT_EVIDENCE';
  retrieval: 'NONE' | 'LEXICAL' | 'SEMANTIC';
  generation: 'NOT_RUN' | 'DISABLED' | 'FALLBACK' | 'LOOPBACK_STUB' | 'DEEPSEEK' | 'LOCAL_MODEL';
  answer: string[]; citations: Array<{ fileId: string; versionId: string; title: string; publishedAt?: string }>;
  /** 校园联网补充独立返回，顶层状态仍表示知识库检索结果。 */
  web?: CampusWebAnswer;
}
export type SharePermission = 'PREVIEW' | 'DOWNLOAD'
export type ShareStatus = 'ACTIVE' | 'EXPIRED' | 'REVOKED' | 'EXHAUSTED' | 'UNAVAILABLE'
export interface ShareInput {
  fileId: string; audience: 'INVITED'; inviteeIds: string[]; permission: SharePermission;
  expiresAt: string; maxAccessCount?: number; watermark: boolean; password?: string;
}
export interface Share {
  id: string; fileId: string; fileName: string; status: ShareStatus; permission: SharePermission;
  expiresAt: string; usedAccessCount: number; maxAccessCount: number | null; revocationReason: string | null;
  invitations: Array<{ inviteeId: string; revokedAt: string | null }>;
}
export interface ShareEntry { status: ShareStatus; audience: 'INVITED'; passwordRequired: boolean }
export interface ShareAccess {
  accessTicket: string; expiresIn: number; fileName: string; permission: SharePermission; watermark: boolean;
}

export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string,
              public details: Record<string, unknown> = {}, public requestId?: string) { super(message) }
}

interface Session { accessToken: string; mustChangePassword: boolean }
let authorization: string | null = null
let refreshInFlight: Promise<Session> | null = null
let sessionGeneration = 0

export function resetAuthorization() {
  sessionGeneration += 1
  authorization = null
  refreshInFlight = null
}

async function request(path: string, init: RequestInit = {}, authenticated = true, retry = true): Promise<Response> {
  const generation = sessionGeneration
  const headers = new Headers(init.headers)
  if (authenticated && authorization) headers.set('Authorization', `Bearer ${authorization}`)
  const response = await fetch(`/api/v1${path}`, { ...init, headers, credentials: 'same-origin', cache: 'no-store' })
  if (response.status === 401 && authenticated && retry && generation === sessionGeneration) {
    // 企业登录凭证过期才刷新。分享短期凭证过期须显式重新兑换，避免自动消耗分享额度。
    const error = await response.clone().json().catch(() => null)
    if (error?.code !== 'INVALID_SHARE_TICKET') {
      await refreshSession()
      // 刷新期间可能退出或切换身份，旧操作不能带着新会话再次提交。
      if (generation !== sessionGeneration) throw new DOMException('会话已切换', 'AbortError')
      return request(path, init, authenticated, false)
    }
  }
  if (!response.ok) {
    const body = await response.json().catch(() => null)
    // 请求号用于让管理员关联日志。只接受服务端的 UUID，避免把异常响应中的原始内容带到页面。
    const id = body?.requestId ?? response.headers.get('X-Request-Id')
    const requestId = typeof id === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(id) ? id : undefined
    throw new ApiError(response.status, body?.code ?? 'HTTP_ERROR', body?.message ?? `请求失败（${response.status}）`, body?.details, requestId)
  }
  return response
}

function json(method: string, data: unknown): RequestInit {
  return { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(data) }
}

export async function api<T>(path: string, init?: RequestInit): Promise<T> {
  return (await request(path, init)).json() as Promise<T>
}

export async function submitJson<T>(path: string, data: unknown): Promise<T> {
  return api<T>(path, json('POST', data))
}

export function updateJson<T>(path: string, data: unknown): Promise<T> {
  return api<T>(path, json('PUT', data))
}

/** 一次提问只提交当前问题，不附带历史答复、权限或文件编号。 */
export function askKnowledge(scope: string, question: string, signal: AbortSignal) {
  const localOnly = scope === 'hutb-public' ? '?localOnly=true' : ''
  return api<KnowledgeAnswer>(`/knowledge-bases/${encodeURIComponent(scope)}/questions${localOnly}`,
    { ...json('POST', { question }), signal })
}

/** 公开网页先独立返回，摘要阶段由服务端使用同一批核验过的网页。 */
export function findCampusWebResults(question: string, signal: AbortSignal) {
  return api<CampusWebAnswer>('/knowledge-bases/hutb-public/web-results', { ...json('POST', { question }), signal })
}

export function summarizeCampusWebResults(question: string, signal: AbortSignal) {
  return api<CampusWebAnswer>('/knowledge-bases/hutb-public/web-summary', { ...json('POST', { question }), signal })
}

/** 固定模拟和真实模型都只接收合成场景编号，File 对象仍由正式上传接口单独处理。 */
export function requestClassification(selection: { sample: ClassificationSample } | { fixtureId: ClassificationFixture },
                                      signal: AbortSignal) {
  return api<ClassificationSuggestion>('/file-classification-suggestions', { ...json('POST', selection), signal })
}

export function fetchClassificationFixture(fixture: ClassificationFixture) {
  return api<{ name: string; text: string }>(`/file-classification-fixtures/${fixture}`)
}

export interface CaptchaChallenge { challengeId: string; image: string; expiresIn: number }

/** 登录前取一次性图片，无须既有会话。答案由人读取，服务端只返回不透明编号、PNG 和有效秒数。 */
export async function fetchCaptcha(signal: AbortSignal): Promise<CaptchaChallenge> {
  const response = await request('/auth/captcha', { method: 'POST', signal }, false)
  return response.json()
}

export async function login(loginName: string, password: string, captchaId: string, captchaAnswer: string): Promise<Session> {
  resetAuthorization()
  const response = await request('/auth/login', json('POST', { loginName, password, captchaId, captchaAnswer }), false)
  const session: Session = await response.json()
  authorization = session.accessToken
  return session
}

export function refreshSession(): Promise<Session> {
  if (refreshInFlight) return refreshInFlight
  const generation = sessionGeneration
  refreshInFlight = request('/auth/refresh', { method: 'POST' }, false).then(async (response) => {
    const session: Session = await response.json()
    if (generation === sessionGeneration) authorization = session.accessToken
    return session
  }).finally(() => { if (generation === sessionGeneration) refreshInFlight = null })
  return refreshInFlight
}

export async function logout() {
  await request('/auth/logout', { method: 'POST' }, true, false)
  resetAuthorization()
}

export async function changePassword(currentPassword: string, newPassword: string) {
  await request('/me/password', json('PUT', { currentPassword, newPassword }))
  resetAuthorization()
}

export async function revoke(file: string, acl: string) {
  await request(`/files/${file}/acl/${acl}`, { method: 'DELETE' })
}

export async function previewPage(id: string, page: number) {
  const response = await request(`/files/${id}/preview?page=${page}`)
  return { blob: await response.blob(), page: Number(response.headers.get('X-Preview-Page') ?? '1'),
    total: Number(response.headers.get('X-Preview-Pages') ?? '1') }
}

export async function downloadFile(id: string): Promise<Blob> {
  return (await request(`/files/${id}/download`)).blob()
}

export function createShare(data: ShareInput) {
  return submitJson<Share & { url: string }>('/shares', data)
}

export function inspectShare(linkToken: string) {
  return api<ShareEntry>(`/public/shares/${encodeURIComponent(linkToken)}`)
}

export function redeemShare(linkToken: string, password: string) {
  return submitJson<ShareAccess>(`/public/shares/${encodeURIComponent(linkToken)}/sessions`, password ? { password } : {})
}

export async function readShare(linkToken: string, ticket: string, mode: 'preview' | 'download', page = 1) {
  const response = await request(`/public/shares/${encodeURIComponent(linkToken)}/${mode}?page=${page}`, {
    headers: { 'X-Share-Ticket': ticket },
  })
  return { blob: await response.blob(), page: Number(response.headers.get('X-Preview-Page') ?? '1'),
    total: Number(response.headers.get('X-Preview-Pages') ?? '1') }
}

export async function revokeShare(shareId: string, inviteeId?: string) {
  const invitation = inviteeId ? `/invitees/${inviteeId}` : ''
  await request(`/shares/${shareId}${invitation}`, { method: 'DELETE' })
}

export function errorMessage(error: unknown) {
  return error instanceof Error ? error.message : '请求暂时无法完成'
}
