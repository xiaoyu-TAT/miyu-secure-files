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
    ...workspaces.map((workspace) => ({
      path: workspace.path,
      name: workspace.name,
      component: WorkspacePage,
      props: { workspace },
    })),
    { path: '/files/:fileId', name: 'file', component: WorkspacePage },
    { path: '/shares', name: 'shares', component: WorkspacePage },
    { path: '/s', name: 'shared-file', component: WorkspacePage },
    { path: '/knowledge/:scopeId', name: 'knowledge', component: WorkspacePage },
    { path: '/knowledge/hutb-public/source/:documentId/:versionId', name: 'hutb-source', component: WorkspacePage },
    { path: '/:pathMatch(.*)*', component: WorkspacePage },
  ],
})
