<script setup lang="ts">
import type { Term } from './workflowLabels'
import { dateInput } from './workflowLabels'

/** 审批和手工授权共用期限选择。输入保持在当前表单，最终结果总是取服务端回执。 */
defineProps<{ days?: number; disabled?: boolean }>()
const term = defineModel<Term>('term', { required: true })
const custom = defineModel<string>('custom', { required: true })
</script>

<template>
  <div class="grant-term">
    <label>授权期限（仅本次新增）
      <select v-model="term" :disabled="disabled">
        <option value="default">{{ days ? '默认 ' + days + ' 天' : '默认期限' }}</option>
        <option value="1">1 天</option><option value="3">3 天</option><option value="custom">指定时间</option>
      </select>
    </label>
    <label v-if="term === 'custom'">截止时间（上海时间）
      <input v-model="custom" type="datetime-local" :disabled="disabled" required aria-describedby="grant-deadline-hint"
        :min="dateInput(new Date())" :max="dateInput(new Date(Date.now() + 30 * 86_400_000))" />
    </label>
    <small v-if="term === 'custom'" id="grant-deadline-hint">截止时间须晚于现在，最长 30 天。</small>
  </div>
</template>

<style scoped>
.grant-term { display: flex; flex-wrap: wrap; align-items: end; gap: 12px; min-width: 0; }
.grant-term label { min-width: 0; max-width: 100%; }
.grant-term small { flex-basis: 100%; color: var(--muted); margin-top: -5px; }
</style>
