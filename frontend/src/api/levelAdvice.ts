/**
 * 普通待上传文件的本机分级，与 workflow 中仅传样例编号的演示接口分开。
 * 先按文件后缀和大小提示适用范围。员工主动发起后，才把单份原件交给同源服务。
 * 上传、换版和恢复时服务器都会核对真实内容，建议回执不能充当保存凭据。
 */
import { onBeforeUnmount, shallowRef } from 'vue'
import { api, ApiError, securityLevelNames } from './workflow'
import type { SecurityLevel } from './workflow'

const order: SecurityLevel[] = ['PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED']
const categories = {
  MOBILE_PATTERN: '疑似手机号', ID_CARD_PATTERN: '疑似身份证号',
  PUBLIC_NOTICE: '公开通知', INTERNAL_GUIDE: '内部工作指引', BUSINESS_RECORD: '保密业务记录',
  PAYROLL_DETAIL: '个人工资明细', BID_FLOOR: '投标底价', SECRET_CUSTODY: '敏感凭据保管',
} as const
// 与 content-v1 的输出类别逐一核对，避免将错配的密级配上貌似可信的判断依据。
const contextualLevels: Record<string, SecurityLevel> = {
  PUBLIC_NOTICE: 'PUBLIC', INTERNAL_GUIDE: 'INTERNAL', BUSINESS_RECORD: 'CONFIDENTIAL',
  PAYROLL_DETAIL: 'RESTRICTED', BID_FLOOR: 'RESTRICTED', SECRET_CUSTODY: 'RESTRICTED',
}
const unavailable = {
  UNSUPPORTED_MEDIA: '仅支持 UTF-8 编码的 TXT 文件。',
  TEXT_TOO_LARGE: 'TXT 超过 64 KiB，未分析密级。',
  INVALID_TEXT: '没有可分析的文本。',
  LOW_CONFIDENCE: '内容不足以判断密级。',
  MODEL_UNAVAILABLE: '本机模型暂不可用。',
} as const

/** 页面仅展示本地预置的依据和反馈，不渲染接口自由文本、原文或命中位置。 */
export interface LevelResult {
  level?: SecurityLevel
  basis?: string
  score?: number
  qwen?: boolean
  // 研究预览只供同一文件的两种判断并排展示，不参与 minimumLevel、选用或上传。
  researchPreview?: { level?: SecurityLevel; basis: string }
  matchedNumber?: boolean
  message?: string
  blocked?: boolean
  required?: boolean
}

export const isLevel = (value: unknown): value is SecurityLevel =>
  typeof value === 'string' && Object.hasOwn(securityLevelNames, value)

/** 同一比较顺序用于单件、批量和历史版本。未选密级要单独确认，不能当作“公开”。 */
export function below(level: SecurityLevel | '' | undefined, minimum?: SecurityLevel) {
  return !!minimum && (!level || order.indexOf(level) < order.indexOf(minimum))
}

/**
 * 千问提示可能高于写入要求，不能仅因此锁死较低的选项。保留号码规则下限；
 * 未随千问结果返回的原分类器下限由写入请求独立核实，拒绝后按服务端要求重新确认。
 */
export function minimumLevel(result?: LevelResult): SecurityLevel | undefined {
  if (!result?.qwen) return result?.level
  return result.matchedNumber ? 'CONFIDENTIAL' : undefined
}

export function unsupported(file: File) {
  if (!file.size) return '文件为空，请重新选择。'
  if (!/\.txt$/i.test(file.name)) return '此格式未分析密级，请手动选级。'
  if (file.size > 65_536) return 'TXT 超过 64 KiB，未分析密级，请手动选级。'
  return ''
}

/** 仅当业务码、响应状态与较严密级均可核对时，才允许在当前表单重新确认。 */
export function requiredAdvice(error: ApiError): LevelResult | undefined {
  const level = error.details?.suggestedSecurityLevel
  if (!isLevel(level)) return
  if ((error.status === 409 && error.code === 'LEVEL_CONFIRMATION_REQUIRED') ||
      (error.status === 422 && error.code === 'CLASSIFICATION_REVIEW_REQUIRED')) {
    return { level, required: true }
  }
}

const incomplete: LevelResult = { message: '未取得有效建议。可重新检查或手动选级。' }

/**
 * 第二轮只接受一个和密级相符的语境类别。号码规则、相似度与任意模型原文都不属于这份回执。
 * 单独校验，预览缺失或出错时不能丢掉系统原建议，更不能用预览补写系统的最低密级。
 */
function decodePreview(value: unknown): LevelResult['researchPreview'] {
  if (!value || typeof value !== 'object') return
  const { modelVersion, status, suggestedSecurityLevel: level, reasonCodes } = value as Record<string, unknown>
  if (modelVersion !== 'miyu-qwen-r2-preview') return
  if (Object.keys(value).length === 4 && Array.isArray(reasonCodes)) {
    if (status === 'UNAVAILABLE' && level === null && !reasonCodes.length) {
      return { basis: '本机千问暂不可用。' }
    }
    const [code] = reasonCodes
    if (status === 'AVAILABLE' && isLevel(level) && reasonCodes.length === 1 && typeof code === 'string' &&
        Object.hasOwn(contextualLevels, code) && contextualLevels[code] === level) {
      return { level, basis: categories[code as keyof typeof categories] }
    }
  }
  return { basis: '未能核对千问返回的建议。' }
}

/** 区分已给建议、未能判断和回执不完整。只命中号码规则时没有模型得分，不能显示成 0 分。 */
function decode(input: unknown): LevelResult {
  if (!input || typeof input !== 'object') return incomplete
  const { status, suggestedSecurityLevel: level, reasonCodes: codes, confidence, modelVersion, researchPreview } =
    input as Record<string, unknown>
  // 千问只补充有效的语境结论。超时或未判断由后端回退，不能伪造相似度。
  const qwen = modelVersion === 'miyu-qwen-v1'
  if ((!qwen && modelVersion !== 'content-v1') || !Array.isArray(codes) || !codes.length ||
      codes.some(code => typeof code !== 'string') || new Set(codes).size !== codes.length) return incomplete
  if (qwen && (status !== 'AVAILABLE' || confidence !== null)) return incomplete
  if (status === 'UNAVAILABLE' && level === null && confidence === null && codes.length === 1 &&
      Object.hasOwn(unavailable, codes[0])) {
    return { message: unavailable[codes[0] as keyof typeof unavailable] + '请手动选级。',
      researchPreview: decodePreview(researchPreview) }
  }
  if (status !== 'AVAILABLE' || !isLevel(level) || !codes.every(code => Object.hasOwn(categories, code))) return incomplete
  const context = codes.filter(code => Object.hasOwn(contextualLevels, code))
  if (codes.length > context.length && below(level, 'CONFIDENTIAL')) return incomplete
  if (!context.length) {
    if (qwen || confidence !== null || level !== 'CONFIDENTIAL') return incomplete
  } else {
    if (context.length !== 1 || contextualLevels[context[0]] !== level) return incomplete
    if (!qwen && (typeof confidence !== 'number' || !Number.isInteger(confidence) ||
        confidence < 0 || confidence > 100)) return incomplete
  }
  return { level, qwen, matchedNumber: codes.length > context.length,
    researchPreview: qwen ? undefined : decodePreview(researchPreview),
    basis: codes.map(code => categories[code as keyof typeof categories]).join('、'),
    score: typeof confidence === 'number' ? confidence : undefined }
}

/**
 * 每个表单至多有一个在途检查。切换文件（含同名重选）、目录、账号或关闭面板后，
 * 即使旧请求先拿到了响应、稍后才完成解析，也必须丢弃。批次用同一入口按顺序逐件请求。
 */
export function useLevelCheck(expired: () => void) {
  const checkingFile = shallowRef<File>()
  let pending: AbortController | undefined

  function cancelCheck() {
    const controller = pending
    pending = undefined
    checkingFile.value = undefined
    controller?.abort()
  }

  async function checkLevel(file: File): Promise<LevelResult | undefined> {
    if (pending || unsupported(file)) return
    checkingFile.value = file
    const body = new FormData()
    body.set('file', file)
    const controller = pending = new AbortController()
    const timeout = window.setTimeout(() => controller.abort(), 15_000)
    try {
      const result = await api<unknown>('/file-level-advice', { method: 'POST', body, signal: controller.signal })
      if (controller === pending) return controller.signal.aborted ? incomplete : decode(result)
    } catch (cause) {
      if (controller !== pending) return
      if (cause instanceof ApiError) {
        if (cause.status === 401) { expired(); return }
        // 不能把检测拒绝、权限或容量不足说成“可以跳过检查继续上传”。
        const reasons: Record<string, string> = {
          FILE_THREAT_DETECTED: '文件未通过安全检测。请更换文件或联系管理员。',
          FILE_SCAN_UNAVAILABLE: '安全检测暂不可用，请稍后重新检查。',
          FILE_TYPE_BLOCKED: '文件内容与格式不匹配，请更换文件。',
          QUOTA_EXCEEDED: '剩余空间不足。请释放空间后重新检查。',
          FILE_TOO_LARGE: '超过上传大小限制，请更换文件。',
        }
        if (Object.hasOwn(reasons, cause.code)) return { message: reasons[cause.code], blocked: true }
        if (cause.status === 403) return { message: '上传权限已变化，请刷新后核对。', blocked: true }
      }
      return incomplete
    } finally {
      window.clearTimeout(timeout)
      if (pending === controller) {
        pending = undefined
        checkingFile.value = undefined
      }
    }
  }

  onBeforeUnmount(cancelCheck)
  return { checkingFile, checkLevel, cancelCheck }
}
