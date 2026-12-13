<script setup lang="ts">
import { RouterLink, RouterView, useRoute } from 'vue-router'
import brandIcon from './assets/brand.svg'
import AccessLayout from './components/AccessLayout.vue'
import BackendHealthPanel from './components/BackendHealthPanel.vue'
import LiveWorkspace from './components/LiveWorkspace.vue'
import WorkspaceGlyph from './components/WorkspaceGlyph.vue'
import { workspaces } from './workspaces'

// 侧栏和健康探测在路由之间共用。浏览其他角色页面时，仅替换 RouterView 内的内容，
// 让真实检查结果和重试状态保留下来，同时避免发出重复请求。
const route = useRoute()
// HTTPS 从会话入口开始，直接打开文件或分享地址也会先核对身份。HTTP 仅展示入口和合成样例。
const live = window.location.protocol === 'https:'
</script>

<template>
  <LiveWorkspace v-if="live" />
  <AccessLayout v-else-if="route.name === 'home' || route.name === 'login'">
    <h1 id="login-title" class="preview-heading">登录工作台</h1>
    <p class="preview-intro">通过本机 HTTPS 入口登录，访问企业文件。</p>
    <a class="primary-button preview-entry" href="https://localhost:8443/">
      前往安全登录
      <svg viewBox="0 0 20 20" width="19" height="19" aria-hidden="true">
        <path d="M3.5 10h13M11 4.5l5.5 5.5-5.5 5.5" />
      </svg>
    </a>
    <RouterLink class="secondary-button preview-entry" :to="{ name: 'employee' }">查看本机角色预览</RouterLink>
  </AccessLayout>
  <div v-else class="workspace-shell preview-shell">
    <a class="skip-link" href="#main-content">跳到主要内容</a>
    <aside class="sidebar" aria-label="密屿工作区">
      <div class="brand">
        <RouterLink class="brand-title" :to="{ name: 'home' }">
          <span class="brand-mark"><img :src="brandIcon" alt="" /></span>
          <span>密屿</span>
        </RouterLink>
        <p>本机预览 · 未登录</p>
      </div>

      <nav aria-label="工作台预览">
        <p class="nav-label">切换预览岗位</p>
        <div class="nav-links">
          <RouterLink v-for="workspace in workspaces" :key="workspace.name" :to="{ name: workspace.name }">
            <WorkspaceGlyph :name="workspace.icon" />
            <span>{{ workspace.role }}</span>
          </RouterLink>
        </div>
      </nav>
    </aside>

    <main id="main-content" class="workspace-main" tabindex="-1">
      <div class="workspace-content">
        <RouterView />
        <BackendHealthPanel />
      </div>
    </main>
  </div>
</template>


<style scoped>
.preview-shell .health-panel { max-width: none; }
.preview-shell .nav-links a[aria-current='page'] .workspace-glyph { color: var(--accent); }
@media(max-width: 730px) {
  .preview-shell .brand { display: flex; align-items: center; gap: 12px; }
  .preview-shell .brand p { margin: 0; }
  .preview-shell .nav-label { position: absolute; clip-path: inset(50%); }
  .workspace-shell.preview-shell .nav-links { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 138px), 1fr)); }
  .preview-shell .nav-links a { font-size: .8125rem; gap: 6px; padding-inline: 6px; }
}
.preview-heading { font-size: 2.125rem; letter-spacing: -.025em; line-height: 1.3; font-weight: 610; }
.preview-intro { margin: 10px 0 34px; color: var(--muted); line-height: 1.65; font-size: .93rem; }
.preview-entry { display: flex; min-height: var(--entry-height); border-radius: var(--entry-radius); font-size: 1rem; }
.preview-entry.primary-button { background-color: #f3f2f4; font-weight: 610; }
.preview-entry.primary-button:hover { background-color: #fff; }
.preview-entry svg { fill: none; stroke: currentColor; stroke-width: 1.6; stroke-linecap: round; stroke-linejoin: round; }
.preview-entry.secondary-button { margin-top: 14px; background: var(--surface); box-shadow: none; }
.preview-entry.secondary-button:hover { background: var(--raised); }
@media (prefers-reduced-motion: no-preference) {
  .preview-entry svg { transition: transform 180ms var(--ease-out); }
  .preview-entry:hover svg { transform: translateX(4px); }
}
@media (max-width: 820px) {
  .preview-heading { font-size: 1.8rem; }
  .preview-intro { font-size: .875rem; margin: 6px 0 26px; }
}
</style>
