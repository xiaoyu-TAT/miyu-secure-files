/**
 * 仅供 HTTP 未登录预览。页面根据同一批合成记录绘制横条并展示明细，
 * 不模拟登录或写操作。HTTPS 工作台由 LiveWorkspace 读取实际会话和授权。
 */
type WorkspaceName = 'employee' | 'collaborator' | 'admin' | 'auditor' | 'role-settings'
interface Example {
  title: string;  // 明细行标题，如文件名或操作名
  detail: string  // 合成记录的用途、处理结果或状态说明
}

interface Group {
  name: string                   // 横条图上的分组名称
  tone?: 'pending' | 'negative'  // 待处理或问题状态的颜色提示
  records: readonly Example[]    // 本组明细，同时用于计算横条长度
}

/** 一项岗位配置连接预览菜单、路由和详情。 */
export interface Workspace {
  name: WorkspaceName       // 角色预览路由名
  path: string              // 浏览器访问路径
  title: string             // 页面主标题
  role: string              // 预览岗位显示名
  icon: string              // WorkspaceGlyph 的图标索引
  summary: string           // 对这个岗位使用场景的说明
  chart: string             // 分布图标题
  unit: string              // 明细量词，如份、笔或项
  groups: readonly Group[]  // 各组记录，图表和列表共用同一份数据
}

// 申请人和审批员分别从用途、审批记录与授权状态观察同一批文件。
const pending = [
  { title: '零售订单对账台账.xlsx', detail: '申请查看和下载，用于核对课堂练习中的退款金额。' },
  { title: '物流成本案例.pdf', detail: '申请查看，用于准备小组案例讨论。' },
]
const approved = [
  { title: '跨班选课容量核对.pdf', detail: '已获准查看，授权有效。' },
  { title: '仓储盘点指引.txt', detail: '已获准查看和下载，授权有效。' },
  { title: '课程排期表.xlsx', detail: '曾获准查看和下载，本次授权已到期。' },
]
const rejected = [
  { title: '门店交接底稿.docx', detail: '驳回理由为用途不明确，请补充课程名称和使用范围。' },
]

/** 为审批队列的每条样例补上申请人岗位，保留教师本人视图原有的描述。 */
function teacherRecords(records: Example[]) {
  return records.map(record => ({ ...record, detail: '商科任课教师 · ' + record.detail }))
}

// 此处仅列出用于演示分工的一组权限，实际角色配置以服务端返回为准。
const files = { title: '文件与分享', detail: '按文件授权查看资料或创建指定收件人分享。' }
const upload = { title: '上传文件', detail: '上传资料后核对密级和指定申请人。' }
const request = { title: '提交访问申请', detail: '说明文件用途，申请查看或下载。' }
const approval = { title: '审批访问申请', detail: '审批他人的申请，核对授权期限或说明驳回理由。' }
const audit = { title: '查阅审计', detail: '检索操作记录，追踪拒绝原因。' }
const knowledge = { title: '使用知识库', detail: '加入阅读范围后可在湖南工商大学知识库搜索和提问。' }
const manage = { title: '管理知识库', detail: '维护资料版本和成员。' }
const policies = { title: '管理角色配置', detail: '配置其他岗位的业务权限与可见菜单。' }

export const workspaces = [
  {
    name: 'employee', path: '/employee', title: '文件工作台', role: '教务资料员', icon: 'FILES',
    summary: '整理本人上传的教学资料，核对同事授权给你的文件。',
    chart: '可访问的文件', unit: '份',
    groups: [
      { name: '我上传的', records: [
        { title: pending[0].title, detail: '内部资料。已指定商科任课教师可提交申请，等待学院审批。' },
        { title: pending[1].title, detail: '内部资料。教师申请查看，用于案例讨论。' },
        { title: approved[0].title, detail: '内部资料。已授权商科任课教师查看。' },
        { title: rejected[0].title, detail: '机密资料。原申请已驳回，尚未授予下载权限。' },
      ] },
      { name: '授权给我的', records: [
        { title: '课程反馈汇总.pdf', detail: '商科任课教师上传，已获准查看。' },
        { title: '实训设备清单.xlsx', detail: '商科任课教师上传，已获准查看和下载。' },
      ] },
    ],
  },
  {
    name: 'collaborator', path: '/collaborator', title: '我的申请', role: '商科任课教师', icon: 'requests',
    summary: '跟进备课资料申请，核对批准后的授权状态或驳回理由。',
    chart: '申请进度', unit: '笔',
    groups: [
      { name: '待审批', tone: 'pending', records: pending },
      { name: '已批准', records: approved },
      { name: '已驳回', tone: 'negative', records: rejected },
    ],
  },
  {
    name: 'admin', path: '/admin', title: '审批工作台', role: '学院审批员', icon: 'APPROVALS',
    summary: '核对申请用途、所需权限和授权期限。本人提交的申请由其他审批员处理。',
    chart: '审批队列', unit: '笔',
    // 教师只看自己的申请，审批队列还包含其他成员的申请。
    groups: [
      { name: '待审申请', tone: 'pending', records: [
        ...teacherRecords(pending),
        { title: '实训室开放安排.pdf', detail: '教务资料员 · 申请查看，用于核对选课容量。' },
      ] },
      { name: '已批准', records: teacherRecords(approved) },
      { name: '已驳回', tone: 'negative', records: teacherRecords(rejected) },
    ],
  },
  {
    name: 'auditor', path: '/auditor', title: '审计概览', role: '校务审计员', icon: 'AUDIT_OVERVIEW',
    summary: '追溯访问结果，区分权限拒绝和文件读取失败。',
    chart: '七日事件分布', unit: '起',
    groups: [
      { name: '成功', records: [
        { title: '上传文件', detail: '教务资料员 · 零售订单对账台账.xlsx' },
        { title: '提交申请', detail: '商科任课教师 · 零售订单对账台账.xlsx' },
        { title: '批准申请', detail: '学院审批员 · 跨班选课容量核对.pdf' },
        { title: '预览文件', detail: '商科任课教师 · 跨班选课容量核对.pdf' },
      ] },
      { name: '拒绝事件', tone: 'pending', records: [
        { title: '下载文件', detail: '课程排期表.xlsx · 授权已到期。' },
        { title: '预览文件', detail: '物流成本案例.pdf · 暂无查看权限。' },
      ] },
      { name: '失败事件', tone: 'negative', records: [
        { title: '读取文件', detail: '仓储盘点指引.txt · 原件暂时无法读取。' },
      ] },
    ],
  },
  {
    name: 'role-settings', path: '/settings/roles', title: '角色与权限', role: '校园平台管理员', icon: 'ROLE_SETTINGS',
    summary: '比较各岗位的业务权限。可见菜单单独配置，文件访问还需核对具体授权。',
    chart: '岗位业务权限', unit: '项',
    groups: [
      { name: '教务资料员', records: [files, upload, request, knowledge] },
      { name: '商科任课教师', records: [files, upload, request, knowledge] },
      { name: '学院审批员', records: [approval, audit] },
      { name: '校务审计员', records: [audit] },
      { name: '校园平台管理员', records: [files, upload, request, approval, audit, knowledge, manage, policies] },
    ],
  },
] as const satisfies readonly Workspace[]
