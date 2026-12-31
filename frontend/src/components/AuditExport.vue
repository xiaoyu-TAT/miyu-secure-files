<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ApiError, errorMessage, exportAudit } from '../api/workflow'
import WorkspaceGlyph from './WorkspaceGlyph.vue'

/**
 * 仅在审计检索已有结果且具备导出能力时挂载。本组件只接收已应用的条件。
 * 未提交的筛选、翻页、失权和切换账号都必须中止当前浏览器交付，绝不自动重新发起。
 */
const props = defineProps<{ params: string, dirty: boolean, total: number, scope: string }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const open = ref(false)
const busy = ref(false)
const receipt = ref('')
const problem = ref('')
const trigger = ref<HTMLButtonElement>()
const confirm = ref<HTMLButtonElement>()
let operation: AbortController | undefined

function reset() {
  operation?.abort()
  operation = undefined
  busy.value = open.value = false
  receipt.value = problem.value = ''
}
watch(() => [props.params, props.dirty, props.total], reset)
onBeforeUnmount(reset)

async function toggle() {
  if (busy.value || props.dirty || props.total > 10000) return
  open.value = !open.value
  receipt.value = problem.value = ''
  await nextTick()
  if (open.value) confirm.value?.focus()
  else trigger.value?.focus()
}

/** 权限可能刚被收回，成功后只报告已生成的行数。浏览器是否最终保存由用户决定。 */
async function download() {
  if (busy.value || !open.value || props.dirty || props.total > 10000) return
  const current = operation = new AbortController()
  busy.value = true
  problem.value = ''
  try {
    const result = await exportAudit(props.params, current.signal)
    if (operation !== current || props.dirty) return
    const url = URL.createObjectURL(result.blob)
    try {
      const link = document.createElement('a')
      link.download = 'miyu-audit.csv'
      link.href = url
      link.click()
      receipt.value = '已生成 ' + result.count.toLocaleString('zh-CN') + ' 条审计记录，已请求浏览器下载。'
      open.value = false
    } finally { window.setTimeout(() => URL.revokeObjectURL(url), 1000) }
  } catch (error) {
    if (operation !== current) return
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else if (error instanceof ApiError && error.status === 403) {
      problem.value = '当前账号无权导出，请重新检索并核对权限。'
      open.value = false
    } else problem.value = errorMessage(error)
  } finally {
    if (operation === current) {
      operation = undefined
      busy.value = false
      await nextTick()
      if (!open.value) trigger.value?.focus()
    }
  }
}
</script>

<template>
  <div class="export-panel" :class="{ expanded: open }">
    <button ref="trigger" type="button" class="secondary-button" :aria-expanded="open" aria-controls="export-check"
      :disabled="busy || dirty || total > 10000" @click="toggle">
      <WorkspaceGlyph name="download" />导出 CSV
    </button>
    <p v-if="dirty" role="status">筛选条件有修改，请先检索。</p>
    <p v-else-if="total > 10000" role="status">超过 10,000 条，请缩小范围后导出。</p>
    <p v-else-if="receipt" role="status">{{ receipt }}</p>
    <p v-if="problem" role="alert" class="notice">{{ problem }}</p>
    <section v-show="open" id="export-check" aria-label="核对导出范围">
      <strong id="export-scope">{{ scope || '全部审计记录' }} · 当前 {{ total.toLocaleString('zh-CN') }} 条</strong>
      <p id="export-range">导出所有匹配页，最多 10,000 条。实际条数取决于生成时的记录，时间按上海时区显示。</p>
      <p id="export-privacy">CSV 保留业务编号，省略姓名、文件名和 IP 地址。请仅在授权范围内保存和使用。</p>
      <div class="workflow-actions">
        <button ref="confirm" class="primary-button" :disabled="busy" aria-describedby="export-scope export-range export-privacy"
          @click="download">{{ busy ? '正在生成…' : '确认导出' }}</button>
        <button class="secondary-button" :disabled="busy" @click="toggle">取消</button>
      </div>
    </section>
  </div>
</template>

<style scoped>
.export-panel { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; margin-left: auto; min-width: 0; overflow-wrap: anywhere; }
.export-panel.expanded { width: 100%; }
.export-panel p { font-size: .84rem; }
.export-panel section { display: grid; gap: 10px; width: 100%; padding: 16px; border-radius: 10px; background: var(--field); }
.export-panel section strong { font-size: .9rem; }
</style>
