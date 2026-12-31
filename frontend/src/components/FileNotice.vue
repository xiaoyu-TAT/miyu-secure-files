<script setup lang="ts">
/** 文件详情的局部反馈。请求号只随可排查的服务端故障出现，管理员据此定位对应请求。 */
defineProps<{
  // 当前操作的局部反馈
  problem: {
    text: string;       // 面向使用者的提示文字
    requestId?: string  // 可供管理员定位故障的单次请求追踪号
  }
}>()
</script>

<template>
  <div class="notice file-notice" role="alert">
    <span>{{ problem.text }}</span>
    <!-- 更换故障时重新收起，避免把上一次展开的追踪号当成当前错误的编号。 -->
    <details v-if="problem.requestId" :key="problem.requestId">
      <summary>技术详情</summary>
      <small>请求编号 <code>{{ problem.requestId }}</code></small>
    </details>
    <slot />
  </div>
</template>

<style scoped>
.file-notice { display: grid; grid-template-columns: minmax(0, 1fr); justify-items: start; gap: .4rem; overflow-wrap: anywhere; }
.file-notice summary { color: var(--link); padding-block: 9px; }
.file-notice small { color: var(--muted); }
.file-notice code { user-select: all; }
</style>
