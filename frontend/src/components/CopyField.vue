<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'

/** 文件编号和申请入口的手动交付。不会在挂载时读写剪贴板，也不通过页面地址拼接分享凭证。 */
const props = defineProps<{ label: string, action: string, value: string, done: string }>()
const field = ref<HTMLInputElement>()
const result = ref('')
let generation = 0
watch(() => props.value, () => { generation++; result.value = '' })
onBeforeUnmount(() => { generation++ })

/** 仅处理当前字段的最后一次点击。浏览器拒绝时选中全部内容，保留系统复制菜单。 */
async function copy() {
  const ticket = ++generation
  result.value = ''
  try {
    await navigator.clipboard.writeText(props.value)
    if (ticket === generation) result.value = props.done
  } catch {
    if (ticket !== generation || !field.value) return
    field.value.focus()
    field.value.select()
    result.value = '请手动复制已选中的内容。'
  }
}
</script>

<template>
  <div class="copy-field">
    <label>{{ label }}<input ref="field" readonly :value="value" @focus="field?.select()" /></label>
    <button type="button" class="secondary-button" @click="copy">{{ action }}</button>
    <p v-if="result" role="status">{{ result }}</p>
  </div>
</template>

<style scoped>
.copy-field { display: flex; flex-wrap: wrap; align-items: flex-end; gap: 8px; min-width: 0; }
.copy-field label { flex: 1 1 16rem; min-width: 0; }
.copy-field button { flex: none; }
.copy-field p { flex: 1 0 100%; color: var(--accent); font-size: .84rem; }
@media (max-width: 520px) {
  .copy-field label, .copy-field button { flex-basis: 100%; }
}
</style>
