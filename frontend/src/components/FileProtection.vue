<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { api, ApiError, errorMessage } from '../api/workflow'
import type { FileView, IntegrityCheck } from '../api/workflow'
import CopyField from './CopyField.vue'
import { displayTime } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'

/**
 * 详情中的版本保护状态。刷新后以 latestCheckId 找回任务，不需要本地保存摘要或任务号。
 * 只对进行中的任务短时轮询。暂时失败提供只读重试入口，不能自动发起新的校验。
 */
const props = defineProps<{ file: FileView }>()
const emit = defineEmits<{ sessionExpired: []; changed: [check: IntegrityCheck]; stale: [] }>()
const expire = () => emit('sessionExpired')
const { error, read, busy: querying } = useWorkspaceRead<IntegrityCheck>(expire)
const task = ref<IntegrityCheck>()
const problem = ref('')
const submitting = ref(false)
const paused = ref(false)
const canCheck = computed(() => props.file.permissions.includes('MANAGE_ACL'))
const current = computed(() => props.file.integrityStatus === 'VERIFIED' ? '完整性已验证' :
  props.file.integrityStatus === 'FAILED' ? '完整性校验失败' : '待校验')
const result = computed(() => {
  const state = task.value
  if (!state) return ''
  if (state.status === 'PENDING') return state.attempts ? '正在重试读取原件…' : '已提交，正在校验…'
  if (state.status === 'UNAVAILABLE') {
    if (state.reasonCode === 'FILE_CONTENT_MISSING') return '找不到原件，请联系管理员检查存储。'
    if (state.reasonCode === 'CHECK_TIMED_OUT') return '任务等待超时，可重新发起校验。'
    return '暂时无法读取原件，请联系管理员。'
  }
  if (state.status === 'FAILED') return '本版本已停止交付。请联系管理员修复原件，再重新校验。'
  return state.status === 'VERIFIED' ? '上次校验通过' : '上次任务因文件变动而终止，可重新校验。'
})
let poll = 0
let active = true
const taskId = ref(props.file.latestCheckId)
onBeforeUnmount(() => { active = false; window.clearTimeout(poll) })

/** 核对两级编号，旧页面的任务永远不能改写新的当前版本。 */
function update(check: IntegrityCheck, remaining: number) {
  if (!active) return
  if (check.fileId !== props.file.id || check.versionId !== props.file.currentVersionId) {
    emit('stale')
    return
  }
  // 回收后原地恢复可能仍是同一版本。旧任务已终止，重复拉取详情不会使它重新生效。
  const replacedWhileWaiting = check.status === 'SUPERSEDED' && task.value?.status === 'PENDING'
  task.value = check
  taskId.value = check.id
  window.clearTimeout(poll)
  if (replacedWhileWaiting) { emit('stale'); return }
  if (check.status !== 'PENDING') {
    if (check.status === 'VERIFIED' || check.status === 'FAILED') emit('changed', check)
    return
  }
  paused.value = !remaining
  if (remaining) poll = window.setTimeout(() => query(remaining - 1), 1800)
}
async function query(remaining = 18) {
  if (!taskId.value) return
  paused.value = false
  const latest = await read(signal => api<IntegrityCheck>('/integrity-checks/' + taskId.value, { signal }))
  if (latest) update(latest, remaining)
}
async function start() {
  if (submitting.value || querying.value || task.value?.status === 'PENDING') return
  submitting.value = true
  problem.value = ''
  try {
    const created = await api<IntegrityCheck>('/files/' + props.file.id + '/integrity-checks', { method: 'POST' })
    update(created, 18)
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 401) expire()
    else if (cause instanceof ApiError && [403,404].includes(cause.status)) emit('stale')
    else problem.value = errorMessage(cause) + ' 请刷新详情核对最新任务。'
  } finally { submitting.value = false }
}
onMounted(() => { if (canCheck.value && taskId.value) void query() })
</script>

<template>
  <div class="protection">
    <details>
      <summary>
        <span v-if="file.versionNumber">版本 {{ file.versionNumber }} · </span>{{ file.encrypted ? '加密存储' : '未登记加密信息' }}
        <span :class="{ damaged: file.integrityStatus === 'FAILED' }"> · {{ current }}</span>
        <small v-if="file.lastCheckedAt"> · {{ displayTime(file.lastCheckedAt) }}</small>
      </summary>
      <div class="protection-data">
        <CopyField label="文件编号" action="复制文件编号" :value="file.id" done="文件编号已复制，可用于核对审计记录。" />
        <p>版本编号 <code>{{ file.currentVersionId }}</code></p>
        <p v-if="file.sha256">登记的 SHA-256 摘要 <code>{{ file.sha256 }}</code></p>
        <p v-if="taskId">最近校验任务 <code>{{ taskId }}</code></p>
        <p v-if="task?.alertId">告警编号 <code>{{ task.alertId }}</code></p>
      </div>
    </details>
    <button v-if="canCheck" class="secondary-button" :disabled="submitting || querying || task?.status === 'PENDING'" @click="start">
      {{ task?.status === 'PENDING' ? '校验中…' : '校验当前版本' }}
    </button>
    <p v-if="task && result && task.status !== 'VERIFIED'" role="status" :class="{ notice: task.status !== 'PENDING' }">{{ result }}</p>
    <p v-if="problem" role="alert" class="notice">{{ problem }}</p>
    <p v-if="paused || error" role="status">{{ error || '任务仍在后台处理。' }}
      <button class="secondary-button" @click="query()">刷新校验进度</button>
    </p>
  </div>
</template>

<style scoped>
.protection { display: flex; flex-wrap: wrap; gap: 10px 20px; justify-content: space-between; align-items: center; font-size: .86rem; }
.protection details { flex: 1 1 19rem; min-width: 0; }
.protection summary { cursor: pointer; color: var(--link); line-height: 1.8; }
.protection-data { display: grid; gap: 6px; margin-top: 10px; color: var(--muted); }
.protection code { overflow-wrap: anywhere; font-size: .8rem; color: var(--text); }
.protection > p { flex-basis: 100%; }
.damaged { color: var(--danger); }
</style>
