import { createRouter, createWebHistory } from 'vue-router'
import WorkspacePage from './components/WorkspacePage.vue'
import { workspaces } from './workspaces'

/**
 * 工作台使用独立 URL，以便刷新和分享本机链接。角色路径只决定展示哪块占位内容，
 * 不创建会话、保存身份或发放权限。受保护业务操作接入后由 Spring Boot 校验。
 */
export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', redirect: { name: 'employee' } },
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
