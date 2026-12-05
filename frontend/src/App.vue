<script setup lang="ts">
import { RouterLink, RouterView } from 'vue-router'
import brandIcon from './assets/brand.svg'
import BackendHealthPanel from './components/BackendHealthPanel.vue'
import LiveWorkspace from './components/LiveWorkspace.vue'
import { workspaces } from './workspaces'

// 侧栏和健康探测在路由之间共用。浏览其他角色页面时，仅替换 RouterView 内的内容，
// 让真实检查结果和重试状态保留下来，同时避免发出重复请求。
const live = window.location.protocol === 'https:'
</script>

<template>
  <LiveWorkspace v-if="live" />
  <div v-else class="workspace-shell">
    <a class="skip-link" href="#main-content">跳到主要内容</a>
    <aside class="sidebar" aria-label="密屿工作区">
      <div class="brand">
        <RouterLink class="brand-title" :to="{ name: 'employee' }">
          <img :src="brandIcon" alt="" />
          <span>密屿</span>
        </RouterLink>
        <p>企业安全文件管理</p>
      </div>

      <nav aria-label="工作台预览">
        <p class="nav-label">工作台预览</p>
        <div class="nav-links">
          <RouterLink v-for="workspace in workspaces" :key="workspace.name" :to="{ name: workspace.name }">
            <span class="nav-icon" aria-hidden="true"><img :src="workspace.icon" alt="" /></span>
            <span>{{ workspace.title }}</span>
          </RouterLink>
        </div>
      </nav>

      <footer class="sidebar-footer">本机预览 · 未登录</footer>
    </aside>

    <main id="main-content" class="workspace-main" tabindex="-1">
      <div class="workspace-content">
        <RouterView />
        <BackendHealthPanel />
      </div>
    </main>
  </div>
</template>
