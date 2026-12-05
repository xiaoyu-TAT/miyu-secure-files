import homeIcon from './assets/workspace.svg'
import approvalIcon from './assets/approval.svg'
import auditIcon from './assets/audit.svg'

/** 路由和侧栏共用的工作台说明，仅描述界面及预留模块，不参与登录或权限判定。 */
export interface Workspace {
  name: 'employee' | 'admin' | 'auditor'
  path: string
  title: string
  role: string
  icon: string
  summary: string
  modules: readonly { title: string; description: string }[]
}

export const workspaces = [
  {
    name: 'employee',
    path: '/employee',
    title: '员工工作台',
    role: '普通员工',
    icon: homeIcon,
    summary: '管理本人文件，查看已获准访问的文件和本人提交的申请。',
    modules: [
      { title: '文件', description: '查看本人文件与已授权的文件。' },
      { title: '我的申请', description: '追踪本人提交的访问申请。' },
      { title: '访问期限', description: '查看授权有效期及到期状态。' },
    ],
  },
  {
    name: 'admin',
    path: '/admin',
    title: '审批工作台',
    role: '系统管理员',
    icon: approvalIcon,
    summary: '处理符合审批权限的访问申请，管理企业组织和安全策略。',
    modules: [
      { title: '访问审批', description: '处理其他员工提交的待审申请。' },
      { title: '成员与角色', description: '管理企业账号、部门和角色。' },
      { title: '安全策略', description: '查看和维护企业文件安全策略。' },
    ],
  },
  {
    name: 'auditor',
    path: '/auditor',
    title: '审计工作台',
    role: '安全审计员',
    icon: auditIcon,
    summary: '按授权查询操作记录，追溯文件访问与授权变化。',
    modules: [
      { title: '审计日志', description: '关联文件、申请和授权事件。' },
      { title: '日志导出', description: '在授权范围内导出审计记录。' },
      { title: '安全告警', description: '查看告警及其处置进展。' },
    ],
  },
] as const satisfies readonly Workspace[]
