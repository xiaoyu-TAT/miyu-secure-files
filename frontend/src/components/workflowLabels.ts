/** 工作台统一展示授权动作、申请结论与单项授权状态。服务端原码仍用于条件判断。 */
const permissions: Record<string, string> = {
  VIEW: '查看', DOWNLOAD: '下载', MANAGE_ACL: '管理授权', SHARE: '分享', EDIT: '编辑', DELETE: '删除',
}
const requestStates: Record<string, string> = { PENDING: '待审批', APPROVED: '已批准', REJECTED: '已驳回' }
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

/** 文件、审批和审计图使用相同精度。极少数事件仍有意义，不能四舍五入成零或全部。 */
const percent = new Intl.NumberFormat('zh-CN', { style: 'percent', maximumFractionDigits: 1 })

/** 输入 0 到 1 之间的比例，返回用于图例的百分比文字，特别标出接近两端的非整数值。 */
export function displayRatio(fraction: number) {
  if (fraction > 0 && fraction < .001) return '<0.1%'
  if (fraction > .999 && fraction < 1) return '>99.9%'
  return percent.format(fraction)
}
