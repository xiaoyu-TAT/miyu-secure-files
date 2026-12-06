<script setup lang="ts">
import { computed } from 'vue'

// 计数、页码均来自同一服务端查询。翻页只发出意图，由调用页面重新取数。
const props = defineProps<{ page: number; size: number; total: number; busy?: boolean }>()
defineEmits<{ change: [page: number] }>()
const last = computed(() => Math.max(1, Math.ceil(props.total / props.size)))
</script>

<template>
  <div class="workflow-actions" aria-label="分页">
    <span role="status">{{ total ? `第 ${(page - 1) * size + 1}–${Math.min(page * size, total)} 条，共 ${total} 条` : '共 0 条' }}</span>
    <template v-if="total > size">
      <button type="button" class="secondary-button" :disabled="busy || page <= 1" @click="$emit('change', page - 1)">上一页</button>
      <span>第 {{ page }} / {{ last }} 页</span>
      <button type="button" class="secondary-button" :disabled="busy || page >= last" @click="$emit('change', page + 1)">下一页</button>
    </template>
  </div>
</template>
