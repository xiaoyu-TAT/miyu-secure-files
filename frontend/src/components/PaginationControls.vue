<script setup lang="ts">
import { computed } from 'vue'

// 计数与页码应属于同一查询。文件页由服务端分页，知识目录则在已授权的记录中本地分页。
const props = defineProps<{
  page: number;   // 当前页码，从 1 开始
  size: number;   // 每页最多显示的行数
  total: number;  // 当前条件下的总行数，包括尚未显示的页
  busy?: boolean  // 父页面正在取数时禁止连续翻页
}>()
defineEmits<{
  change: [page: number]  // 把目标页码交给父页面，组件本身不修改数据
}>()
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
