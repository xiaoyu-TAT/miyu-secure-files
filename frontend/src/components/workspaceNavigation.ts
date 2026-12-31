import type { LocationQuery } from 'vue-router'
import type { Profile } from '../api/workflow'

/**
 * 主菜单由服务端配置。同一个主菜单可包含多个常用视图，它们共享路径和权限，
 * 只携带固定筛选参数。账号、口令、搜索文本和文件名称都不写入菜单地址。
 */
export interface WorkspaceLink {
  code: string                    // 服务端主菜单代码，同组快捷入口共用此值
  group: string                   // 侧栏折叠分组名称
  icon: string                    // 对应的图标名称
  text: string                    // 入口的可见标题
  path: string                    // 目标页面路径
  query?: Record<string, string>  // 入口预设的筛选条件，用来区分同一路径的视图
}

/** 把菜单代码、分组和目标路径整理为导航项。无专用图标时沿用主菜单代码。 */
function entry(code: string, group: string, path: string, text: string, icon = code,
               query?: Record<string, string>): WorkspaceLink {
  return { code, group, path, text, icon, query }
}
const catalog = [
  entry('ROLE_SETTINGS', '平台管理', '/settings/roles', '角色与权限'),
  entry('ROLE_SETTINGS', '平台管理', '/settings/roles', '权限矩阵', 'matrix', { view: 'matrix' }),
  entry('FILES', '文件协作', '/employee', '文件工作台'),
  entry('FILES', '文件协作', '/employee', '我的空间', 'personal', { scope: 'PERSONAL' }),
  entry('FILES', '文件协作', '/employee', '我的收藏', 'star', { scope: 'FAVORITES' }),
  entry('FILES', '文件协作', '/employee', '最近使用', 'recent', { scope: 'RECENT' }),
  entry('FILES', '文件协作', '/employee', '我上传的', 'owned', { scope: 'MINE' }),
  entry('FILES', '文件协作', '/employee', '授权给我的', 'received', { scope: 'SHARED' }),
  entry('FILES', '文件协作', '/employee', '我的申请', 'requests', { tab: 'requests' }),
  entry('FILES', '文件协作', '/employee', '收到的邀请', 'received', { tab: 'received' }),
  entry('FILES', '文件协作', '/employee', '分享与密级申请', 'changes', { tab: 'reviews' }),
  entry('FILES', '文件协作', '/employee', '云端处理申请', 'changes', { tab: 'ai-reviews' }),
  entry('FILES', '文件协作', '/employee', '已归档', 'archive', { tab: 'archive' }),
  entry('FILES', '文件协作', '/employee', '回收站', 'trash', { tab: 'trash' }),
  entry('SHARES', '文件协作', '/shares', '我的分享'),
  entry('APPROVALS', '访问审批', '/admin', '审批工作台'),
  entry('APPROVALS', '访问审批', '/admin', '分享与密级审批', 'changes', { tab: 'file-reviews' }),
  entry('APPROVALS', '访问审批', '/admin', '云端处理审批', 'changes', { tab: 'ai-reviews' }),
  entry('APPROVALS', '访问审批', '/admin', '销毁审批', 'archive', { tab: 'destruction' }),
  entry('APPROVALS', '访问审批', '/admin', '待审申请', 'clock', { status: 'PENDING' }),
  entry('APPROVALS', '访问审批', '/admin', '已批准', 'approved', { status: 'APPROVED' }),
  entry('APPROVALS', '访问审批', '/admin', '已驳回', 'rejected', { status: 'REJECTED' }),
  entry('AUDIT_OVERVIEW', '安全审计', '/audit/overview', '审计概览'),
  entry('AUDIT_OVERVIEW', '安全审计', '/audit/overview', '文件告警', 'alerts', { view: 'alerts' }),
  entry('AUDIT_EVENTS', '安全审计', '/auditor', '事件检索'),
  entry('AUDIT_DENIED', '安全审计', '/audit/denied', '拒绝事件'),
  entry('AUDIT_EVENTS', '安全审计', '/auditor', '失败事件', 'failed', { outcome: 'FAILURE' }),
  entry('AUDIT_EVENTS', '安全审计', '/auditor', '权限变更', 'changes', { action: 'ROLE_POLICY_UPDATED' }),
  // 入口只受角色菜单控制，阅读资格与资料管理权由库内分别判断。
  entry('CAMPUS_KNOWLEDGE', '知识库', '/knowledge/hutb-public', '湖南工商大学知识库'),
]

/** 岗位仅决定已启用入口的顺序。自定义角色、多个角色和空菜单都使用实际可见集合。 */
export function workspaceLinks(profile: Profile | undefined) {
  if (!profile) return []
  // 优先排序整个业务组，保留组内目录顺序。教师有申请能力时从本人申请开始。
  const roles = profile.roleCodes ?? []
  const priority = (item: WorkspaceLink) => {
    if (item.code === 'ROLE_SETTINGS') return 0
    if (roles.includes('ADMIN') && item.code === 'APPROVALS') return 1
    if (roles.includes('AUDITOR') && item.code.startsWith('AUDIT_')) return 2
    if (roles.includes('COLLABORATOR') && profile.permissions.includes('REQUEST_ACCESS') && item.query?.tab === 'requests') return 3
    return 4
  }
  return catalog.filter(item => profile.menus.includes(item.code)
    && ((!['received', 'reviews'].includes(item.query?.tab ?? '')) || !profile.menus.includes('SHARES'))).sort((left, right) => priority(left) - priority(right))
}

/** RouterLink 默认只比较路径参数。这里按业务视图确定唯一选中项，允许明细附带日期或申请编号。 */
export function currentLink(links: WorkspaceLink[], path: string, query: LocationQuery) {
  const candidates = links.filter(item => item.path === path)
  if (path === '/employee' && (query.tab === 'requests' || query.tab === 'trash' || query.tab === 'archive')) return candidates.find(item => item.query?.tab === query.tab)
  const view = candidates.find(item => item.query && Object.entries(item.query).every(([key, value]) => query[key] === value))
  return view ?? candidates.find(item => !item.query)
}

/** 平台管理只保存主菜单代码。列出固定的快捷入口，便于管理员核对开关影响。 */
export function shortcutLabels(code: string) {
  return catalog.filter(item => item.code === code && item.query).map(item => item.text)
}
