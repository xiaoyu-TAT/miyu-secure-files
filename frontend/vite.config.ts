import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'

// 只转发真实健康端点。浏览器请求当前页面同源地址，后端可继续只监听回环，
// 并且额外的 Actuator 路径和业务 API 不会随这条代理规则暴露。
const proxy = { '^/actuator/health(?:\\?|$)': 'http://127.0.0.1:8080' }
const host = '127.0.0.1'

/** 本地开发和构建预览共用回环地址及健康检查代理，正式 HTTPS 业务入口由后端托管构建产物。 */
export default defineConfig({
  plugins: [vue()],
  // 固定端口，端口冲突时直接提示，避免验收或书签连到另一个本机服务。
  server: { host, port: 5173, strictPort: true, proxy },
  preview: { host, port: 4173, strictPort: true, proxy },
})
