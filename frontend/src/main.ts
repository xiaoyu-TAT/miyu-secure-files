import { createApp } from 'vue'
import App from './App.vue'
import { router } from './router'
import './style.css'
import './workspace.css'

// 先安装路由，再挂载公共工作区。App 负责侧栏与连通状态，路由负责选择工作台内容。
createApp(App).use(router).mount('#app')
