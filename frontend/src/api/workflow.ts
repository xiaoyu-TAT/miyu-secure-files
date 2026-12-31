/** HTTPS 工作台的业务契约。访问令牌只在内存中保存，刷新凭证由浏览器通过 HttpOnly Cookie 管理。 */

/** 账号摘要，只包含关联记录和展示姓名所需的信息。 */
export interface User {
  memberCode?: string | null;  // 人员选择及本人信息的唯一核对号
  id: string;   // 账号编号。重名时也能区分用户
  name: string  // 目录、文件及审批列表中的显示名
}

/** 登录或恢复会话后从 /me 读取，继承 User 的账号编号和显示名。 */
export interface Profile extends User {
  email: string;          // 当前登录账号的邮箱
  roleCodes: string[];    // 角色代码，用于安排常用入口的顺序
  roleNames: string[];    // 个人资料区显示的岗位名称
  permissions: string[];  // 账号拥有的功能权限，如提交申请、处理审批
  menus: string[]         // 侧栏可见的主菜单代码，文件访问还要逐项校验
}

/** 文件列表、详情和上传成功回执共用的元数据，不包含原件内容。 */
export interface FileView {
  kind: 'FILE' | 'FOLDER';
  parentId: string | null;
  lastAccessedAt?: string | null;
  favorite: boolean;
  versionNumber: number | null;
  encrypted: boolean;
  sha256: string | null;
  integrityStatus: string;
  latestCheckId: string | null;         // 仅管理者看到任务号，页面刷新时用于重新获取进度
  lastCheckedAt: string | null;
  createdAt: string;
  updatedAt: string;
  id: string;                         // 文件编号。入口和授权关联此编号
  name: string;                       // 列表标题，也是下载时建议使用的文件名
  owner: User;                        // 文件所有者的账号摘要
  permissions: string[];              // 当前账号对该文件可执行的操作，如 VIEW、DOWNLOAD
  viewUntil: string | null;           // 本账号查看截止，所有者、目录及无此项时为空
  downloadUntil: string | null;       // 当前查看与下载同时有效的截止值，收件人邀请另计
  sizeBytes: number;                  // 文件大小，单位为字节
  securityLevel: string;              // 上传人确认的密级代码，对照 securityLevelNames 显示
  currentVersionId: string;           // 当前文件版本编号，用于核对预览、下载时文件是否已换版
  previewAvailable: boolean;          // 文件格式是否支持在线预览，实际查看还需要授权
  requestApplicant: User | null;      // 所有者在详情中核对的指定成员，失去申请资格时为空
  requestApplicantId: string | null;  // 被指定可申请访问的账号编号，未指定时为 null
}

/** 固定分组构成完整分母。遗漏状态或部分故障应允许重试，不渲染失真的占比。 */
export const requestStates = ['PENDING','APPROVED','REJECTED','WITHDRAWN','CLOSED'] as const
export interface WorkspaceSummary {
  scope: 'FILES' | 'MINE' | 'REVIEW'
  total: number
  counts: Record<string, number>
}

export async function workspaceSummary(scope: WorkspaceSummary['scope'], signal: AbortSignal) {
  const result = await api<WorkspaceSummary>('/workspace/summary?scope=' + scope, { signal })
  const keys = scope === 'FILES' ? Object.keys(securityLevelNames) : requestStates
  if (result.scope !== scope || !Number.isSafeInteger(result.total) || !result.counts ||
    !keys.every(key => Number.isSafeInteger(result.counts[key]) && result.counts[key] >= 0) ||
    keys.reduce((sum, key) => sum + result.counts[key], 0) !== result.total) {
    throw new Error('统计数据暂不可用。')
  }
  return result
}

/** 由服务端下发的上传、分享、审批和分级配置。页面用它提示限制，提交时仍由服务端判定。 */
export interface Capabilities {
  maxUploadBytes: number;               // 单个文件允许的最大字节数
  usedBytes?: number;                   // 所有仍保留的文件版本占用
  remainingBytes?: number;              // 服务端核算的剩余容量
  quotaBytes: number;                   // 账号可占用的总字节数，不代表剩余空间
  allowedExtensions: string[];          // 上传可选的扩展名，生成文件选择器提示时补上点号
  attachmentOnlyExtensions: string[];   // 只能按附件下载的扩展名，不能打开在线预览
  shareMaxDays: number;                 // 创建分享时允许设置的最长有效天数
  approvalDefaultDays?: number;         // 批准后默认授权天数。旧接口省略时只提示采用服务端默认期限
  classificationDemoAvailable: boolean;  // 是否可演示合成样例分级
  localClassificationEnabled: boolean;  // 是否启用本机模型，启用后按样例编号分析
}

/** 密级代码同时用于提交和筛选，中文名称只用于展示。 */
export const securityLevelNames = { PUBLIC: '公开', INTERNAL: '内部', CONFIDENTIAL: '机密', RESTRICTED: '高度机密' } as const
export type SecurityLevel = keyof typeof securityLevelNames

/** 合成样例编号。模拟模式可额外选择 UNAVAILABLE 来演示无建议时手动确认。 */
export type ClassificationFixture = 'PUBLIC_NOTICE' | 'INTERNAL_GUIDE' | 'CONFIDENTIAL_RECORD' | 'RESTRICTED_POLICY'
export type ClassificationSample = ClassificationFixture | 'UNAVAILABLE'

/** 区分已给出建议、请求后不可用，以及上传时未关联任何建议。 */
export type ClassificationStatus = 'AVAILABLE' | 'UNAVAILABLE' | 'NOT_REQUESTED'

/** 分级建议需要用户确认，上传时以表单最终确认的密级为准。 */
export interface ClassificationSuggestion {
  requestId: string;                    // 本次建议请求的追踪号，上传时用它关联审计
  source: 'LOCAL_MOCK' | 'LOCAL_MODEL';  // 固定模拟结果或本机模型推断
  status: Exclude<ClassificationStatus, 'NOT_REQUESTED'>;  // 已发起请求，仅区分建议可用或不可用
  suggestedSecurityLevel: SecurityLevel | null;  // 建议密级。未给出建议时留空，仍可手选
  reason: string;                       // 建议依据或不可用说明
  modelVersion: string | null;          // 模型版本，固定模拟可为空
  expiresAt: string | null;             // 建议的失效时刻，过期后不能继续采用
}

/** 未授权时只允许使用这一份交接信息，不用文件详情或审批记录补出被隐藏的文件名。 */
export interface RequestNotice {
  fileId: string;             // 文件编号，页面只显示末段作核对
  versionId: string;          // 发送时版本，提交时必须完整带回
  ownerName: string;          // 企业内公开称呼
  ownerCode: string;          // 用成员号区分同名人员
  createdAt: string;          // 初次上传时间
  previewAvailable: boolean   // 仅表示文件格式是否可预览
}

/** 一张访问申请单。批准是历史结论，批准产生的授权日后仍可能过期或被撤销。 */
export interface AccessRequest {
  downloadRestoresUntil?: string | null; // 补批查看会重新启用下载时由服务端返回
  proposedPermissions: string[]; // 审批前服务端计算的待补动作，原样回传以检测变化
  grantedPermissions: string[];  // 此申请实际新增的动作，过期和撤销不改变该历史记录
  coveredPermissions?: string[]; // 待审期间其他来源已提供的动作
  previewAvailable?: boolean | null; // 当前允许公开的预览能力
  id: string;                     // 申请单编号，审批与追踪进度都用它
  fileId: string;                 // 本次申请涉及的文件编号
  fileName: string | null;        // 文件显示名，接口未返回时允许为空
  applicant: User;                // 发起申请的账号
  permissions: string[];          // 申请的操作，如查看、下载或两者
  status: string;                 // 审批状态，待处理 PENDING、已批准 APPROVED、已驳回 REJECTED、已撤回 WITHDRAWN、已关闭 CLOSED
  reason: string;                 // 申请人说明的文件用途
  grantStatus: string | null;     // 对应授权当前是否有效、已到期或已撤销，未授权时可为空
  createdAt: string;              // 申请提交时刻
  decidedAt: string | null;       // 完成审批的时间，待审时为空
  decisionReason: string | null;  // 审批人填写的说明，如驳回原因
  expiresAt: string | null;       // 获批授权的截止时刻
  decidedBy: User | null;         // 作出审批决定的账号
  aclId: string | null;           // 批准后生成的直接授权编号，撤销时使用
}

/** 文件授权管理页读取的访问控制记录。撤销一条记录不会直接改写申请历史。 */
export interface Acl {
  subjectId: string;      // 同一个人的不同授权以账号编号关联，不能按姓名合并
  memberCode?: string;
  grantedBy?: User;
  accessRequestId: string | null;
  createdAt: string;
  revokedAt: string | null;
  id: string;             // 单条授权编号，用于精确撤销
  subjectName: string;    // 被授权对象的显示名
  permissions: string[];  // 这条记录授予的文件操作
  status: string;         // 当前授权状态，由服务端核对有效期和撤销记录
  expiresAt: string       // 授权截止时刻
}

/** 审计事件只列本次实际引用的文档和版本，不展示远端内容。 */
export interface AuditKnowledgeSource {
  fileId: string;    // 关联的文件或校园文档编号
  versionId: string  // 事件发生时对应的资料版本
}

/** 前端实际使用的审计字段。各业务只填写适用的关联编号，空值表示没有该项关联。 */
export interface Audit {
  sourceVersionId?: string | null;
  checkId?: string | null;
  alertId?: string | null;
  versionId?: string | null;  // 读取时实际采用的版本
  previewPage?: number | null;
  viewAclId?: string | null;
  viewAccessRequestId?: string | null;
  subjectId?: string | null;
  expiresAt?: string | null;
  id: string;                           // 审计事件自身的唯一编号
  action: string;                       // 执行的动作代码，由 auditLabels 转换为中文
  actorId?: string | null;              // 执行操作的账号编号，身份不明或系统任务可为空，不用被授权人的编号代替
  actorName: string | null;             // 操作人姓名，身份无法确认时可为空
  targetName: string | null;            // 文件或角色等操作对象的名称
  outcome: string;                      // SUCCESS 成功、DENIED 被拒绝、FAILURE 处理失败
  reasonCode: string | null;            // 判定原因代码，例如授权已过期或知识库未找到依据

  // 事件追踪
  requestId: string;                    // 单次接口调用的追踪号，可与接口请求日志核对
  targetId: string | null;              // 涉及文件的编号
  accessRequestId: string | null;       // 跨提交和审批使用的同一张申请单编号
  aclId: string | null;                 // 对应的文件授权编号
  aiReviewId: string | null;            // 企业文件云端处理申请
  destructionReviewId: string | null;   // 归档销毁申请
  fileReviewId: string | null;          // 指定分享或降低密级的独立申请编号，可用于精确查询
  shareId: string | null;               // 分享记录的内部编号，不包含原始链接
  occurredAt: string;                   // 事件发生时刻，审计页按上海时间显示

  // 文件分级和知识库来源
  classificationStatus: ClassificationStatus | null;  // 当时能否取得分级建议
  confirmedSecurityLevel: SecurityLevel | null;  // 上传时实际确认的密级，可能与建议不同
  classificationRequestId: string | null;  // 当时关联的分级请求追踪号
  knowledgeScope: string | null;        // 本次问答或资料管理涉及的知识库标识
  // 无来源时保留空数组，页面不自行补查文件内容。
  knowledgeSources: AuditKnowledgeSource[];

  // 策略变更事件保留生效版本和当时保存的完整配置，历史事件可能省略这些字段。
  policyRoleId?: string | null;         // 被调整的角色代码
  policyVersion?: number | null;        // 本次变更生效后的策略版本
  exportRows?: number | null;           // 仅成功生成审计导出时非空，不含表头
  exportFilters?: string[];             // 仅记录筛选维度，不包含实际输入
  policyMenus?: string[];               // 当时启用的菜单代码
  permissions?: string[];               // 事件发生时涉及的角色功能权限或文件权限
}

/** 分页结果。统计图按 total 取数，避免把当前页行数当成总量。 */
export interface Page<T> {
  items: T[];    // 当前页记录，类型 T 由调用页面指定
  page: number;  // 服务端返回的页码，从 1 开始
  size: number;  // 每页最多返回的记录数
  total: number  // 满足查询条件的全部记录数，用于计算总页数
}

/** 当前会话的知识库入口，阅读资格和管理资格分别判断。 */
export interface KnowledgeScope {
  id: 'hutb-public';   // 唯一允许加载的知识库标识
  name: string;        // 工作台显示的知识库名称
  mode: 'EXTRACTIVE';  // 目录声明的检索模式，实际答复模式见 KnowledgeAnswer
  canRead: boolean;    // 当前账号能否浏览和提问
  manage: boolean      // 当前账号能否管理资料和成员，可能只有管理资格
}

/** 校园公开网页查询与摘要共用的返回结构，独立于本地资料的检索结果。 */
export interface CampusWebAnswer {
  // 依次表示找到网页、已答复、无官方来源、服务不可用和跳过查询。
  status: 'FOUND' | 'ANSWERED' | 'NO_OFFICIAL_SOURCE' | 'UNAVAILABLE' | 'SKIPPED';
  answer: string;  // 联网摘要正文，只有搜索结果时可能为空
  // 搜索或生成摘要所依据的公开网页。
  citations: Array<{
    title: string;         // 网页标题
    url: string;           // 外部来源地址，显示前还要校验协议
    publishedAt?: string;  // 来源标注的发布日
    snippet?: string       // 搜索返回的原文摘录
  }>;
}

/** 知识库一次提问的结果。检索和生成可分别降级，界面根据实际结果说明资料来源。 */
export interface KnowledgeAnswer {
  requestId: string;                    // 本次问答请求的追踪号
  mode: 'EXTRACTIVE';                  // 本机提取已发布资料中的事实条目
  status: 'ANSWERED' | 'INSUFFICIENT_EVIDENCE';  // 已回答或资料依据不足，后者仍可能是成功请求
  retrieval: 'NONE' | 'LEXICAL' | 'SEMANTIC';  // 检索方式，区分未检索、关键词和语义匹配
  // 本机整理阶段可能未运行、已禁用、回退到摘录，或由本机模型选择原句。
  generation: 'NOT_RUN' | 'DISABLED' | 'FALLBACK' | 'LOCAL_MODEL';
  answer: string[];                     // 按展示顺序排列的答复片段
  // 打开引用时需要同时匹配资料和版本。
  citations: Array<{
    fileId: string;       // 校园资料编号
    versionId: string;    // 本轮答复引用的确切版本
    title: string;        // 用于呈现引用链接的名称
    publishedAt?: string  // 资料标注的发布时间
  }>;
  web?: CampusWebAnswer;                // 校园联网补充独立返回，顶层状态仍指知识库检索结果
}

/** 邀请允许的访问方式。分享的 PREVIEW 与普通文件授权中的 VIEW 使用不同代码。 */
export type SharePermission = 'PREVIEW' | 'DOWNLOAD'

/** 分享状态依次为有效、到期、撤销、次数用尽和当前不可用。 */
export type ShareStatus = 'ACTIVE' | 'EXPIRED' | 'REVOKED' | 'EXHAUSTED' | 'UNAVAILABLE'

/** 创建指定收件人分享的表单。收件人选择使用账号编号，避免同名成员混淆。 */
export interface ShareInput {
  expectedCurrentVersionId: string; // 创建人打开表单时核对的版本
  operationId: string;             // 每次主动创建分配一个，结果不明时沿用此编号核对
  fileId: string;               // 要分享的文件编号
  audience: 'INVITED';          // 只允许向指定账号发出邀请
  inviteeIds: string[];         // 选中的收件人账号编号
  permission: SharePermission;  // 本次分享允许的操作
  expiresAt: string;            // 将用户选择的本地截止时间转换成 ISO 时间字符串
  maxAccessCount?: number;      // 可成功领取的次数上限，未填写时省略
  watermark: boolean;           // 是否启用水印
  password?: string;            // 选填的分享口令，只随请求体提交，不写入地址栏
}

/** 分享列表和详情共用的记录。创建结果另带一次性展示的链接，后续管理使用内部编号。 */
export interface Share {
  id: string;                           // 管理和撤销时使用的内部分享编号
  fileId: string;                       // 原文件编号
  fileName: string;                     // 原文件的显示名
  status: ShareStatus;                  // 查询时服务端计算出的可用状态
  permission: SharePermission;          // 收件人可执行的分享操作
  expiresAt: string;                    // 分享的失效时刻
  usedAccessCount: number;              // 已成功领取访问凭证的次数
  maxAccessCount: number | null;        // 领取次数上限，null 表示未设限
  revocationReason: string | null;      // 主动撤销或创建者失权等原因，未撤销时可为空
  // 整条分享及单个邀请可分别撤销。
  invitations: Array<{
    inviteeId: string;        // 受邀账号编号
    revokedAt: string | null  // 撤销该邀请的时刻，尚未撤销时为空
  }>;
}

/** 打开链接后先检查入口，只有用户主动领取时才会兑换短期访问凭证。 */
export interface ShareEntry {
  expiresAt?: string;
  remainingClaims?: number | null;
  status: ShareStatus;       // 检查时的分享状态
  audience: 'INVITED';       // 限定已获邀请的账号
  passwordRequired: boolean  // 是否需要收件人在领取时输入口令
}

/** 领取成功后的临时访问结果，不会为账号增加普通文件授权。 */
export interface ShareAccess {
  validUntil?: string;
  remainingClaims?: number | null;
  accessTicket: string;         // 只在本次收件页内存使用的短期凭证
  expiresIn: number;            // 凭证有效秒数，实际可用性由服务端复核
  fileName: string;             // 附件保存时建议使用的文件名
  permission: SharePermission;  // 本次领取允许的查看或下载方式
  watermark: boolean;           // 这次访问的水印设置
}

/** 统一保留 HTTP 状态、业务代码、提示和结构化细节。可选追踪号供管理员定位该次故障。 */
export class ApiError extends Error {
  constructor(
    public status: number,                         // HTTP 状态码，401 等状态用于决定是否回到登录页
    public code: string,                           // 业务代码，区分同一 HTTP 状态下的不同处理路径
    message: string,                               // 传给 Error 的说明文字
    public details: Record<string, unknown> = {},   // 业务补充信息，使用前须确认字段类型
    public requestId?: string                      // 接口追踪号，响应里没有合法编号时省略
  ) { super(message) }
}

/** 登录和刷新共用的回执。刷新凭证由浏览器管理，脚本只读本次访问令牌。 */
interface Session {
  accessToken: string;         // 当前页面使用的访问令牌
  mustChangePassword: boolean  // 为真时先完成强制改密，再重新登录
}

let authorization: string | null = null
// 仅由当前工作台成功读取的 /me 绑定。刷新 Cookie 由同源标签页共享，不能单凭本页代次判断账号。
let confirmedAccount: string | null = null
// 刷新期间保存尚未完成的任务，身份变化后用 sessionGeneration 区分新旧返回结果。
let refreshInFlight: Promise<Session> | null = null
let sessionGeneration = 0

/** 清空当前内存凭据并递增会话代次，阻止上一轮刷新覆盖新账号。 */
export function resetAuthorization() {
  sessionGeneration += 1
  authorization = null
  confirmedAccount = null
  refreshInFlight = null
}

/** 首次进入工作台确认账号。后续读取若发现身份变化，先清除旧身份，再由页面提示重新登录。 */
export function confirmSessionAccount(id: string) {
  if (typeof id !== 'string' || !id || (confirmedAccount !== null && confirmedAccount !== id)) {
    resetAuthorization()
    throw new ApiError(401, 'ACCOUNT_CHANGED', '登录账号已变化，请重新登录。')
  }
  confirmedAccount = id
}

/** 每个请求只取消自己的等待。其他请求仍可等待同一轮刷新，已取消的表单不会在刷新结束后重发。 */
async function waitForRefresh(signal?: AbortSignal | null) {
  if (!signal) return refreshSession()
  if (signal.aborted) throw signal.reason
  let interrupt: () => void
  const cancelled = new Promise<never>((_, reject) => {
    interrupt = () => reject(signal.reason)
    signal.addEventListener('abort', interrupt, { once: true })
  })
  try { return await Promise.race([refreshSession(), cancelled]) }
  finally { signal.removeEventListener('abort', interrupt!) }
}

/** 只由本机成功核对同一账号后产生。调用方据此提示手动操作，不依据远端错误码猜测刷新是否完成。 */
export class SessionRestored extends Error {}

/**
 * 向同源业务路径发请求，返回未解析的成功响应。认证失效默认最多刷新并重试一次，false 禁止刷新。
 * refreshOnly 保留会话恢复、账号核对与取消逻辑，恢复后抛出 SessionRestored，原请求不会自动重放。
 */
export async function request(path: string, init: RequestInit = {}, authenticated = true,
  retry: boolean | 'refreshOnly' = true): Promise<Response> {
  const generation = sessionGeneration
  const original = authorization
  const headers = new Headers(init.headers)
  if (authenticated && authorization) headers.set('Authorization', `Bearer ${authorization}`)
  const response = await fetch(`/api/v1${path}`, { ...init, headers, credentials: 'same-origin', cache: 'no-store' })
  if (response.status === 401 && authenticated && retry && confirmedAccount && generation === sessionGeneration) {
    // 企业登录凭证过期才刷新。分享短期凭证过期须显式重新兑换，避免自动消耗分享额度。
    const error = await response.clone().json().catch(() => null)
    if (error?.code !== 'INVALID_SHARE_TICKET') {
      // 迟到的 401 可能来自刷新之前。若同代次已换为核对过的新令牌，直接复用，避免再次轮换。
      if (generation !== sessionGeneration) throw new DOMException('会话已切换', 'AbortError')
      if (original === authorization) await waitForRefresh(init.signal)
      if (init.signal?.aborted) throw init.signal.reason
      // 刷新期间可能退出或切换身份，旧操作不能带着新会话再次提交。
      if (generation !== sessionGeneration) throw new DOMException('会话已切换', 'AbortError')
      if (retry === 'refreshOnly') throw new SessionRestored()
      return request(path, init, authenticated, false)
    }
  }
  if (!response.ok) {
    const body = await response.json().catch(() => null)
    // 请求号用于让管理员关联日志。只接受服务端的 UUID，避免把异常响应中的原始内容带到页面。
    const id = body?.requestId ?? response.headers.get('X-Request-Id')
    const requestId = isBusinessId(id) ? id : undefined
    throw new ApiError(response.status, body?.code ?? 'HTTP_ERROR', body?.message ?? `请求失败（${response.status}）`, body?.details, requestId)
  }
  return response
}

/** 为 POST 或 PUT 组装 JSON 请求体。文件上传使用 FormData，不能复用此处的内容类型。 */
function json(method: string, data: unknown): RequestInit {
  return { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(data) }
}

/** 解析需要登录的 JSON 接口响应。T 表示调用端期望的结构，接口错误或解析失败由调用页面处理。 */
export async function api<T>(path: string, init?: RequestInit): Promise<T> {
  return (await request(path, init)).json() as Promise<T>
}

/**
 * 正常上传和队列共享同一份回执检查。服务端可能已完成入库，缺少回执时必须转为人工核对，
 * 不能把 2xx 的错误页面、空响应或另一份文件的编号当成成功，也不能自动重新上传。
 */
export async function uploadFile(input: {
  file: File, name: string, securityLevel: SecurityLevel, parentId?: string | null,
  applicantId?: string, suggestionId?: string, signal?: AbortSignal
}) {
  const body = new FormData()
  body.set('file', input.file, input.name)
  body.set('securityLevel', input.securityLevel)
  if (input.parentId) body.set('parentId', input.parentId)
  if (input.applicantId) body.set('requestApplicantId', input.applicantId)
  if (input.suggestionId) body.set('classificationRequestId', input.suggestionId)
  const response = await request('/files', { method: 'POST', body, signal: input.signal })
  const result: FileView = await response.json()
  if (response.status !== 201 || !result || typeof result.id !== 'string' ||
      !/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(result.id) ||
      result.name !== input.name || (result.parentId ?? null) !== (input.parentId ?? null) ||
      result.securityLevel !== input.securityLevel || (result.requestApplicantId ?? '') !== (input.applicantId ?? '')) {
    throw new Error('无法确认上传结果。')
  }
  return result
}

/** 无明确业务拒绝时，可能是入库后响应丢失。不重放写请求。 */
export function uploadUnconfirmed(error: unknown) {
  // 仅此明确业务码保证服务在写入前停止。代理生成的普通 503 仍须按结果不明处理。
  if (error instanceof ApiError && error.status === 503 && error.code === 'FILE_SCAN_UNAVAILABLE') return false
  return !(error instanceof ApiError) || error.status >= 500 || error.status === 408
}

/**
 * 上传接受 255 个 UTF-16 代码单元，但查询词最多 180 个。截点若在扩展汉字等字符的代理对
 * 中间，就退回一个单元，避免 URL 编码产生替代字符。只用前缀检索，原名保留给界面核对及重试。
 */
export function uploadLookupTerm(name: string) {
  return name.trim().slice(0, 180).replace(/[\uD800-\uDBFF]$/, '').trimEnd()
}

/** 核对业务回执的完整编号，类型也要检查，不能把单元素数组隐式转成字符串。 */
export function isBusinessId(value: unknown): value is string {
  return typeof value === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(value)
}

/** 只从服务端的本人分页接口读取。不接受空版本，避免新版页面把缺字段的待办降级成普通申请。 */
export async function listRequestNotices(page: number, signal: AbortSignal) {
  const result = await api<Page<RequestNotice>>('/workspace/request-notices?page=' + page + '&size=5', { signal })
  if (!result || result.page !== page || result.size !== 5 || !Number.isSafeInteger(result.total) || result.total < 0 ||
    !Array.isArray(result.items) || result.items.length !== Math.max(0, Math.min(5, result.total - (page - 1) * 5)) ||
    new Set(result.items.map(item => item?.fileId)).size !== result.items.length ||
    result.items.some(item => !item || !isBusinessId(item.fileId) || !isBusinessId(item.versionId) ||
      typeof item.ownerName !== 'string' || !item.ownerName.trim() || typeof item.ownerCode !== 'string' || !item.ownerCode ||
      typeof item.previewAvailable !== 'boolean' || typeof item.createdAt !== 'string' || !Number.isFinite(Date.parse(item.createdAt)))) {
    throw new Error('交接信息不完整，请刷新后重试。')
  }
  return result
}

/**
 * 在交接页明确提交所见版本。只在收到本人、本文件和所选权限的已创建记录时打开进度。
 * 已提交但浏览器没有取得有效结果时，由页面带用户检查记录，不能把网络错误等同于未办理。
 */
export async function submitRequestNotice(item: RequestNotice, account: string, download: boolean, reason: string,
  signal: AbortSignal): Promise<string> {
  if (!isBusinessId(item.fileId) || !isBusinessId(item.versionId)) throw new Error('请先重新核对交接。')
  const permissions = download ? ['VIEW', 'DOWNLOAD'] : ['VIEW']
  const response = await request('/files/' + encodeURIComponent(item.fileId) + '/access-requests',
    { ...json('POST', { permissions, reason: reason.trim(), noticeVersionId: item.versionId }), signal })
  if (response.status !== 201) throw new Error('申请结果有待核对。')
  const submitted: AccessRequest = await response.json()
  if (!submitted || !isBusinessId(submitted.id) || submitted.fileId !== item.fileId || submitted.applicant?.id !== account ||
    !Array.isArray(submitted.permissions) || permissions.length !== submitted.permissions.length ||
    !permissions.every(permission => submitted.permissions.includes(permission))) throw new Error('申请记录需要重新核对。')
  return submitted.id
}

/**
 * 409 重复待审时只核对服务端指向的原单。只有真正没有回执时才查同文件最新一笔，
 * 该查询用于查看进度，不证明本次提交成功。任何错人、错文件或错单都不能进入详情。
 */
export async function findNoticeResult(item: RequestNotice, account: string, original: string | undefined,
  signal: AbortSignal): Promise<string | undefined> {
  if (original !== undefined && !isBusinessId(original)) return
  const record = original
    ? await api<AccessRequest>('/access-requests/' + encodeURIComponent(original), { signal })
    : (await api<Page<AccessRequest>>('/access-requests?scope=MINE&page=1&size=1&fileId=' +
        encodeURIComponent(item.fileId), { signal })).items[0]
  if (!record || !isBusinessId(record.id) || (original && record.id !== original) ||
      record.fileId !== item.fileId || record.applicant?.id !== account) return
  return record.id
}

/** 提交新增或执行业务动作的表单，返回服务端的 JSON 回执。 */
export async function submitJson<T>(path: string, data: unknown): Promise<T> {
  return api<T>(path, json('POST', data))
}

/** 按指定路径更新配置，调用者可随数据携带版本号以检测并发修改。 */
export function updateJson<T>(path: string, data: unknown): Promise<T> {
  return api<T>(path, json('PUT', data))
}

// 部分更新只发送本次编辑过的字段，服务端按具体接口检查字段和并发依据。
export function patchJson<T>(path: string, data: unknown): Promise<T> {
  return api<T>(path, json('PATCH', data))
}

/** 一次提问只提交当前问题，不附带历史答复、权限或文件编号。 */
export function askKnowledge(question: string, signal: AbortSignal) {
  // 公开网页另行查询，避免重复检索，也让本机结果能先返回。
  return api<KnowledgeAnswer>('/knowledge-bases/hutb-public/questions?localOnly=true',
    { ...json('POST', { question }), signal })
}

/** 公开网页先独立返回，摘要阶段由服务端使用同一批核验过的网页。 */
export function findCampusWebResults(question: string, signal: AbortSignal) {
  return api<CampusWebAnswer>('/knowledge-bases/hutb-public/web-results', { ...json('POST', { question }), signal })
}

/** 请求校园检索结果的摘要。取消提问时沿用同一信号，摘要失败仍可展示先前的网页。 */
export function summarizeCampusWebResults(question: string, signal: AbortSignal) {
  return api<CampusWebAnswer>('/knowledge-bases/hutb-public/web-summary', { ...json('POST', { question }), signal })
}

/** 固定模拟和真实模型都只接收合成场景编号，File 对象仍由正式上传接口单独处理。 */
export function requestClassification(selection: { sample: ClassificationSample } | { fixtureId: ClassificationFixture },
                                      signal: AbortSignal) {
  return api<ClassificationSuggestion>('/file-classification-suggestions', { ...json('POST', selection), signal })
}

/** 只按预设编号领取合成 TXT。上传面板切换文件、目标目录或身份时，用 signal 停止等待旧样例。 */
export function fetchClassificationFixture(fixture: ClassificationFixture, signal: AbortSignal) {
  return api<{
    name: string;  // 服务端预置的合成样例文件名
    text: string   // 用于构造待上传 TXT 的合成正文
  }>(`/file-classification-fixtures/${fixture}`, { signal })
}

export interface CaptchaChallenge {
  challengeId: string;  // 本次验证码的编号，与输入的答案一起提交
  image: string;        // 显示题目的 PNG 图片数据
  expiresIn: number     // 挑战的有效秒数，超时后需换图
}

/** 登录前取一次性图片，无须既有会话。答案由人读取，服务端只返回不透明编号、PNG 和有效秒数。 */
export async function fetchCaptcha(signal: AbortSignal): Promise<CaptchaChallenge> {
  const response = await request('/auth/captcha', { method: 'POST', signal }, false)
  return response.json()
}

/** 清除上一轮身份后提交账号、密码和一次性验证码。成功时仅在内存中保留访问令牌。 */
export async function login(loginName: string, password: string, captchaId: string, captchaAnswer: string): Promise<Session> {
  resetAuthorization()
  const response = await request('/auth/login', json('POST', { loginName, password, captchaId, captchaAnswer }), false)
  const session: Session = await response.json()
  authorization = session.accessToken
  return session
}

/** 同一会话的并发请求共用一个刷新任务。结束时只清理原代次，避免旧任务覆盖后续登录。 */
export function refreshSession(): Promise<Session> {
  if (refreshInFlight) return refreshInFlight
  const generation = sessionGeneration
  const account = confirmedAccount
  // 限制共享任务本身的最长等待时间。分享等操作还会按各自更短的期限提前退出。
  const signal = AbortSignal.timeout(30_000)
  refreshInFlight = request('/auth/refresh', { method: 'POST', signal }, false).then(async (response) => {
    const session: Session = await response.json()
    if (generation !== sessionGeneration) throw new DOMException('会话已切换', 'AbortError')
    if (typeof session?.accessToken !== 'string' || !session.accessToken) throw new Error('无法核对本次会话。')
    if (account !== null) {
      // 只把候选令牌用于只读身份核对。禁用默认身份和自动刷新，避免 /me 的 401 再等待自身。
      // 首次启动尚无业务表单，由工作台按正常流程加载 /me 后建立绑定。
      const check = await request('/me', { headers: { Authorization: `Bearer ${session.accessToken}` }, signal }, false, false)
      const current: Profile = await check.json()
      if (generation !== sessionGeneration) throw new DOMException('会话已切换', 'AbortError')
      confirmSessionAccount(current?.id)
    }
    authorization = session.accessToken
    return session
  }).finally(() => { if (generation === sessionGeneration) refreshInFlight = null })
  return refreshInFlight
}

/** 通知服务端结束会话。退出请求禁止自动刷新，成功后清理本地凭据。 */
export async function logout() {
  await request('/auth/logout', { method: 'POST' }, true, false)
  resetAuthorization()
}

/** 提交原密码与新密码，成功后清理原身份，要求用户重新登录。 */
export async function changePassword(currentPassword: string, newPassword: string) {
  await request('/me/password', json('PUT', { currentPassword, newPassword }))
  resetAuthorization()
}

/** 按文件编号和授权编号撤销一条直接授权，调用端随后回读列表核实最新状态。 */
export async function revoke(file: string, acl: string) {
  const response = await request(`/files/${file}/acl/${acl}`, { method: 'DELETE' })
  // 代理可能只返回“已受理”。直接授权和独立邀请都必须等到约定的完成状态才能声称撤销成功。
  if (response.status !== 204) throw new Error('暂时无法确认撤销结果，请核对最新授权。')
}

/** 无响应体的修改也经过会话校验。避免对成功的 204 调用 response.json() 而误报失败。 */
export async function setFavorite(id: string, favorite: boolean) {
  await request('/files/' + encodeURIComponent(id) + '/favorite', json('PUT', { favorite }))
}

/** 每页预览与下载都核对详情返回的当前版本，防止换版后误读另一份正文。 */
function readQuery(version?: string, page?: number) {
  const query = new URLSearchParams()
  if (version) query.set('expectedVersionId', version)
  if (page !== undefined) query.set('page', String(page))
  return query.size ? '?' + query.toString() : ''
}

/** 取指定页的预览内容，页码和总页数以响应头为准，未分页的内容默认一页。 */
export async function previewPage(id: string, page: number, version?: string) {
  const response = await request('/files/' + id + '/preview' + readQuery(version, page))
  return { blob: await response.blob(), page: Number(response.headers.get('X-Preview-Page') ?? '1'),
    total: Number(response.headers.get('X-Preview-Pages') ?? '1') }
}

/** 审计导出使用当前会话，服务端再次核权。只接受声明为 CSV 且带合法行数的附件。 */
export async function exportAudit(params: string, signal: AbortSignal) {
  const response = await request('/audit-events/export?' + params, { signal })
  const count = response.headers.get('X-Export-Count')
  if (!/^text\/csv(?:;|$)/i.test(response.headers.get('Content-Type') ?? '') ||
      !count || !/^\d{1,5}$/.test(count) || Number(count) > 10000) {
    throw new Error('未收到完整的 CSV 附件，请重新检索后再试。')
  }
  return { blob: await response.blob(), count: Number(count) }
}

/** 通过普通文件授权请求原件。返回二进制对象，由页面选择下载文件名。 */
export async function downloadFile(id: string, version?: string): Promise<Blob> {
  return (await request('/files/' + id + '/download' + readQuery(version))).blob()
}

/** 返回创建回执和当前页面可交付的链接，后续查询只能使用内部业务编号。 */
export async function createShare(data: ShareInput, signal?: AbortSignal) {
  const response = await request('/shares', { ...json('POST', data), signal })
  // 只将创建契约明确返回的 201 交给表单。其他成功码或损坏的 JSON 也可能已提交，需核对业务编号。
  if (response.status !== 201) throw new Error('分享创建结果待核对')
  return response.json() as Promise<Share & { url: string }>
}

/** 读取邀请状态和口令要求，不主动领取凭证。 */
export function inspectShare(linkToken: string, signal?: AbortSignal) {
  return api<ShareEntry>(`/public/shares/${encodeURIComponent(linkToken)}`, { signal })
}

/** 收件人主动兑换短期凭证。可能消耗分享额度，口令仅在填写后随请求体提交。 */
export async function redeemShare(linkToken: string, password: string, signal?: AbortSignal) {
  const response = await request(`/public/shares/${encodeURIComponent(linkToken)}/sessions`,
    { ...json('POST', password ? { password } : {}), signal })
  // 领取会消耗有限次数。没有约定的完成状态时交由用户核对，不能用一份不确定的响应开始取件。
  if (response.status !== 201) throw new Error('暂时无法确认领取结果。')
  return response.json() as Promise<ShareAccess>
}

/** 每次翻页或下载都用请求头附上短期凭证，返回二进制内容及服务端页码。 */
export async function readShare(linkToken: string, ticket: string, mode: 'preview' | 'download', page = 1, signal?: AbortSignal) {
  const response = await request(`/public/shares/${encodeURIComponent(linkToken)}/${mode}?page=${page}`, {
    headers: { 'X-Share-Ticket': ticket }, signal,
  })
  return { blob: await response.blob(), page: Number(response.headers.get('X-Preview-Page') ?? '1'),
    total: Number(response.headers.get('X-Preview-Pages') ?? '1') }
}

/** 传入收件人编号时只撤销其邀请，省略时撤销整条分享。 */
export async function revokeShare(shareId: string, inviteeId?: string, signal?: AbortSignal) {
  const invitation = inviteeId ? `/invitees/${inviteeId}` : ''
  const response = await request(`/shares/${shareId}${invitation}`, { method: 'DELETE', signal })
  // 例如 202 只能确认受理。调用方须继续保留待核对操作，不能宣称邀请或凭证已经终止。
  if (response.status !== 204) throw new Error('撤销结果尚未确认，请重新核对。')
}

/** 提取可展示的异常说明，未知抛出值使用统一提示。 */
export function errorMessage(error: unknown) {
  return error instanceof Error ? error.message : '请求暂时无法完成'
}

/** 校验任务仅绑定发起时的版本。不可用与校验失败是不同结果。 */
export interface IntegrityCheck {
  expectedSha256: string
  actualSha256: string | null // 旧任务和未取得经认证明文的任务无实测值
  id: string
  fileId: string
  versionId: string
  status: 'PENDING' | 'VERIFIED' | 'FAILED' | 'SUPERSEDED' | 'UNAVAILABLE'
  reasonCode: string | null
  alertId: string | null
  attempts: number
  finishedAt: string | null
}
export type AlertState = 'OPEN' | 'IN_PROGRESS' | 'RESOLVED' | 'IGNORED'
export interface SecurityAlert {
  type: string
  reasonCode: string
  downloadActorId: string | null   // 仅批量下载告警有值，业务账号用于核对审计
  windowSeconds: number | null
  downloadCount: number | null     // 最近命中窗口内已准备好响应的下载数
  id: string
  fileId: string
  versionId: string
  checkId: string | null
  risk: string
  title: string
  description: string
  status: AlertState
  revision: number
  occurrences: number
  occurredAt: string
  latestAt: string
  handledAt: string | null
  handledBy: string | null
  resolution: string | null
}

/** 版本列表只列公开元数据。正文取件继续走需授权的二进制请求。 */
export interface FileVersion {
  id: string
  number: number
  uploadedBy: User
  createdAt: string
  sizeBytes: number
  note: string
  sha256: string
  current: boolean
  restoreFromId: string | null
  integrityStatus: string
}
export interface TrashEntry {
  fileId: string
  name: string
  kind: 'FILE' | 'FOLDER'
  originalPath: string
  parentId: string | null
  deletedAt: string
  purgeAt: string | null
  sizeBytes: number
  deletedBy: User
}

/** 核对表格与手工下载共用版本交付和审计。用户切换版本或离开详情时可停止读取。 */
export async function downloadVersion(file: string, version: string, signal?: AbortSignal) {
  const path = '/files/' + encodeURIComponent(file) + '/versions/' + encodeURIComponent(version) + '/download'
  return (await request(path, { signal })).blob()
}

/** 只发起可恢复的回收操作。带上界面上次看到的变更时间，避免误删已经变动的文件。 */
export async function moveToTrash(item: FileView) {
  const query = item.updatedAt ? '?expectedUpdatedAt=' + encodeURIComponent(item.updatedAt) : ''
  await request('/files/' + encodeURIComponent(item.id) + query, { method: 'DELETE' })
}
