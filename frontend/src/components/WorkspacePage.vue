<script setup lang="ts">
import { RouterLink } from 'vue-router'
import type { Workspace } from '../workspaces'

// workspace 由路由提供。未知地址没有对应定义，显示返回入口，避免默默跳到另一个角色。
// 模块卡片只介绍后续功能，等契约对应的真实接口可用后再提供操作入口。
defineProps<{ workspace?: Workspace }>()
</script>

<template>
  <section v-if="workspace" class="workspace-page" aria-labelledby="workspace-title">
    <p class="breadcrumb">工作区 <span aria-hidden="true">/</span> {{ workspace.role }}</p>
    <header class="page-intro">
      <h1 id="workspace-title">{{ workspace.title }}</h1>
      <p>{{ workspace.summary }}</p>
    </header>

    <ul class="module-grid" aria-label="预留业务模块">
      <li v-for="module in workspace.modules" :key="module.title" class="module-card panel">
        <h2>{{ module.title }}</h2>
        <p>{{ module.description }}</p>
      </li>
    </ul>
  </section>

  <section v-else class="workspace-page" aria-labelledby="missing-title">
    <header class="page-intro">
      <h1 id="missing-title">页面不存在</h1>
      <RouterLink class="return-link" :to="{ name: 'employee' }">返回员工工作台</RouterLink>
    </header>
  </section>
</template>
