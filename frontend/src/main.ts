/**
 * 前端入口。先读 router.ts 了解页面路径，再看 App.vue 如何按协议选择界面。
 * HTTP 的角色样例在 workspaces.ts，HTTPS 从 LiveWorkspace.vue 恢复登录并读取实际权限。
 * 全局基础样式先加载，工作台专用颜色和布局随后在 .workspace-shell 范围内覆盖。
 */
import { createApp } from 'vue'
import App from './App.vue'
import { router } from './router'
import './style.css'
import './workspace.css'

// 先安装路由，再挂载公共工作区。App 负责侧栏与连通状态，路由负责选择工作台内容。
createApp(App).use(router).mount('#app')
