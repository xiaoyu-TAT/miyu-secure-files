/** 工作台统一展示授权动作、申请结论与单项授权状态。服务端原码仍用于条件判断。 */
const permissions: Record<string, string> = {
  VIEW: '查看', DOWNLOAD: '下载', MANAGE_ACL: '管理授权', SHARE: '分享', EDIT: '编辑', DELETE: '删除',
}
const requestStates: Record<string, string> = { PENDING: '待审批', APPROVED: '已批准', REJECTED: '已驳回' }
const grantStates: Record<string, string> = { ACTIVE: '有效', REVOKED: '已撤销', EXPIRED: '已到期' }

export const permissionText = (values: string[]) => values.map(value => permissions[value] ?? value).join('、')
export const requestStateText = (value: string) => requestStates[value] ?? '状态待核对'
export const grantStateText = (value: string) => grantStates[value] ?? '状态待核对'
const shanghaiTime = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'short',
})
export const displayTime = (value: string) => shanghaiTime.format(new Date(value))
