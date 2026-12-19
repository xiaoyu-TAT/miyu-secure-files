/** 工作台统一展示授权动作、申请结论与单项授权状态。服务端原码仍用于条件判断。 */
const permissions: Record<string, string> = {
  VIEW: '查看', DOWNLOAD: '下载', MANAGE_ACL: '管理授权', SHARE: '分享', EDIT: '编辑', DELETE: '删除',
}
const requestStates: Record<string, string> = { PENDING: '待审批', APPROVED: '已批准', REJECTED: '已驳回', WITHDRAWN: '已撤回', CLOSED: '已关闭' }
const grantStates: Record<string, string> = { ACTIVE: '有效', REVOKED: '已撤销', EXPIRED: '已到期' }

/** 合并展示同一条授权的操作，暂未配置中文名的权限保留服务端原码。 */
export const permissionText = (values: string[]) => values.map(value => permissions[value] ?? value).join('、')

/** 描述一张申请单的审批进度，未知值不推断为批准。 */
export const requestStateText = (value: string) => requestStates[value] ?? '状态待核对'

/** 描述获批授权目前的状态。即使申请已批准，授权仍可能过期或被撤销。 */
export const grantStateText = (value: string) => grantStates[value] ?? '状态待核对'
const shanghaiTime = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'short',
})

/** 将接口返回的时间点统一显示为上海日期和时间，避免受访问设备所在时区影响。 */
export const displayTime = (value: string) => shanghaiTime.format(new Date(value))

const timeOfAccess = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium',
})

/** 仅说明本人当前的直接授权期限，不以客户端时钟决定能否操作，也不显示其他授权人的信息。
 * 分享按独立凭证计算。保留秒数，避免同一分钟内不同的截止时间看似完全相同。
 */
export function directDeadlines(file: { permissions: string[], viewUntil: string | null, downloadUntil: string | null }) {
  const view = Date.parse(file.viewUntil ?? '')
  if (!file.permissions.includes('VIEW') || !Number.isFinite(view)) return []
  const download = Date.parse(file.downloadUntil ?? '')
  const until = timeOfAccess.format(view)
  if (!file.permissions.includes('DOWNLOAD') || !Number.isFinite(download)) return ['查看至 ' + until]
  return download === view ? ['查看及下载至 ' + until] : ['查看至 ' + until, '下载至 ' + timeOfAccess.format(download)]
}

/** 文件、审批和审计图使用相同精度。极少数事件仍有意义，不能四舍五入成零或全部。 */
const percent = new Intl.NumberFormat('zh-CN', { style: 'percent', maximumFractionDigits: 1 })

/** 输入 0 到 1 之间的比例，返回用于图例的百分比文字，特别标出接近两端的非整数值。 */
export function displayRatio(fraction: number) {
  if (fraction > 0 && fraction < .001) return '<0.1%'
  if (fraction > .999 && fraction < 1) return '>99.9%'
  return percent.format(fraction)
}

/** 人员核对使用非登录成员号，避免同名误选。历史投影可能仅保留姓名。 */
export function memberLabel(user: { name: string, memberCode?: string | null }) {
  return user.memberCode ? `${user.name} · ${user.memberCode}` : user.name
}

/** datetime-local 本身不携带时区。无论浏览器所在地，输入和展示均采用上海时间。 */
export function dateInput(value: Date) {
  return new Date(value.getTime() + 8 * 3_600_000).toISOString().slice(0, 16)
}
export function shanghaiInstant(input: string) {
  const instant = new Date(input + '+08:00')
  if (!Number.isFinite(instant.getTime()) || dateInput(instant) !== input) throw new Error('请核对上海日期和时间。')
  return instant
}

/** 默认期限交给服务端决定。自选日期按上海时间提交，快捷天数以连续 24 小时计。 */
export type Term = 'default' | '1' | '3' | 'custom'
export function deadlineFor(term: Term, custom: string) {
  if (term === 'default') return undefined
  const now = Date.now()
  const expiry = term === 'custom' ? shanghaiInstant(custom) : new Date(now + Number(term) * 86_400_000)
  if (expiry.getTime() <= now || expiry.getTime() > now + 30 * 86_400_000) {
    throw new Error('截止时间须晚于当前且不超过 30 天。')
  }
  return expiry.toISOString()
}

/** 采用与服务端一致的十进制容量单位，小文件保留实际字节数。 */
export function byteCount(bytes: number) {
  if (!Number.isFinite(bytes) || bytes < 0) return '—'
  const step = bytes < 1000 ? 1 : bytes < 1_000_000 ? 1000 : bytes < 1_000_000_000 ? 1_000_000 : 1_000_000_000
  const unit = step === 1 ? 'B' : step === 1000 ? 'KB' : step === 1_000_000 ? 'MB' : 'GB'
  return (bytes / step).toLocaleString('zh-CN', { maximumFractionDigits: 2 }) + ' ' + unit
}
