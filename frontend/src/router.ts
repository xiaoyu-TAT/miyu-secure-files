import { createRouter, createWebHistory } from 'vue-router'
import WorkspacePage from './components/WorkspacePage.vue'
import { workspaces } from './workspaces'

/**
 * 工作台使用独立 URL。HTTP 预览按岗位切换合成示例，包含独立的教师入口。
 * HTTPS 工作台直接读取同名路由和服务端会话，角色预览不会建立身份或发放权限。
 */
export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', name: 'home', component: WorkspacePage },
    { path: '/login', name: 'login', component: WorkspacePage },
    { path: '/audit/overview', name: 'audit-overview', component: WorkspacePage },
    { path: '/audit/denied', name: 'audit-denied', component: WorkspacePage },
    // 用同一份岗位配置生成路由和预览页参数，切换岗位时由 WorkspacePage 重新选中首组记录。
    ...workspaces.map((workspace) => ({
      path: workspace.path,
      name: workspace.name,
      component: WorkspacePage,
      props: { workspace },
    })),
    { path: '/files/:fileId', name: 'file', component: WorkspacePage },
    { path: '/shares', name: 'shares', component: WorkspacePage },
    // 收件页从地址片段读取邀请标识。路径只负责定位页面，查看权由服务端按登录账号重新判断。
    { path: '/s', name: 'shared-file', component: WorkspacePage },
    { path: '/knowledge/hutb-public', name: 'knowledge', component: WorkspacePage },
    // 校园引用绑定文档和确切版本，避免把新版内容当成旧问题的依据。
    { path: '/knowledge/hutb-public/source/:documentId/:versionId', name: 'hutb-source', component: WorkspacePage },
    { path: '/:pathMatch(.*)*', component: WorkspacePage },
  ],
})
