<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { api, ApiError, errorMessage } from '../api/workflow'
import type { FileVersion, FileView, IntegrityCheck } from '../api/workflow'
import CopyField from './CopyField.vue'
import { displayTime } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'

/**
 * 当前版通过详情的 latestCheckId 找回任务。历史版只跟踪在本行发起或复用的任务，
 * 不借用当前版任务号，不把历史复检结果写回文件详情。刷新前后都不在本地保存摘要。
 * 只对进行中的任务短时轮询。暂时失败提供只读重试入口，不能自动发起新的校验。
 */
const props = defineProps<{ file: FileView; history?: FileVersion; locked?: boolean }>()
const emit = defineEmits<{ sessionExpired: []; changed: [check: IntegrityCheck]; stale: [] }>()
const expire = () => emit('sessionExpired')
const { error, read, busy: querying } = useWorkspaceRead<IntegrityCheck>(expire)
const task = ref<IntegrityCheck>()
const problem = ref('')
const submitting = ref(false)
const paused = ref(false)
// 版本列表的当前行只展示这一版的技术信息，复查入口及其进度统一留在文件详情，避免重复提交。
const canCheck = computed(() => !props.history?.current && props.file.permissions.includes('MANAGE_ACL'))
const damaged = computed(() => (props.history ?? props.file).integrityStatus === 'FAILED')
const expected = computed(() => props.history ? props.history.sha256 : props.file.sha256)

/**
 * 保存文件时服务端也会给出 VERIFIED。只有详情中的 lastCheckedAt 才能证明后来检查过，
 * 缺失、超时和排队不覆盖已有结论。版本列表没有检查时间，只可显示本行实际拿到的复查记录。
 */
const current = computed(() => {
  if (damaged.value) return '文件检查未通过'
  if (props.file.integrityStatus !== 'VERIFIED') return '文件检查结果待核对'
  if (props.file.lastCheckedAt) return '上次复查时，文件与保存时一致'
  // 普通读者无权获取最近任务号，缺少任务号不能排除正在复查或上次未能读取。
  return !canCheck.value || props.file.latestCheckId || task.value ? '文件已保存，暂无复查结论' : '文件已保存，尚未复查'
})
const result = computed(() => {
  const state = task.value
  if (!state) return ''
  if (state.status === 'PENDING') return state.attempts ? '正在重新读取原件…' : '已提交复查，正在等待结果…'
  if (state.status === 'UNAVAILABLE') {
    if (state.reasonCode === 'FILE_CONTENT_MISSING') return '这次复查找不到原件，请联系管理员恢复原件。'
    if (state.reasonCode === 'CHECK_TIMED_OUT') return '这次复查等待超时，可以重新发起。'
    return '这次复查未能读取原件，请联系管理员检查存储。'
  }
  if (state.status === 'SUPERSEDED') {
    if (state.reasonCode === 'FILE_TRASHED') return '文件移入回收站时，之前的复查已停止。'
    if (state.reasonCode === 'VERSION_CHANGED') return '文件已换版，之前的复查已停止。'
    return '文件有变动，之前的复查已停止。'
  }
  // 交付时也可能发现损坏。不能让旧任务的成功结果覆盖稍后发生的故障。
  if (props.history && state.status === 'VERIFIED' && !damaged.value) return '本次复查时，文件与保存时一致'
  if (props.history && state.status === 'FAILED' && damaged.value) return '本次复查未通过'
  return ''
})
let poll = 0
let active = true
const taskId = ref(props.history ? undefined : props.file.latestCheckId)
onBeforeUnmount(() => { active = false; window.clearTimeout(poll) })

/** 同时核对文件和版本。历史任务只影响目标版本，不触发正文下载或切换当前指针。 */
function update(check: IntegrityCheck, remaining: number) {
  if (!active) return
  if (check.fileId !== props.file.id || check.versionId !== (props.history?.id ?? props.file.currentVersionId)) {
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
  const id = taskId.value
  if (!id) return
  paused.value = false
  const latest = await read(signal => api<IntegrityCheck>('/integrity-checks/' + encodeURIComponent(id), { signal }))
  if (latest && latest.id !== id) { emit('stale'); return }
  if (latest) update(latest, remaining)
}
async function start() {
  if (!canCheck.value || props.locked || submitting.value || querying.value || task.value?.status === 'PENDING') return
  submitting.value = true
  problem.value = ''
  try {
    const target = props.history ? '?versionId=' + encodeURIComponent(props.history.id) : ''
    const created = await api<IntegrityCheck>('/files/' + encodeURIComponent(props.file.id) + '/integrity-checks' + target,
      { method: 'POST' })
    update(created, 18)
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 401) expire()
    else if (cause instanceof ApiError && [403,404].includes(cause.status)) emit('stale')
    else problem.value = (cause instanceof ApiError ? errorMessage(cause) : '暂时无法确认复查是否已提交。')
      + (props.history ? ' 请先核对版本记录。' : ' 请刷新详情核对复查进度。')
  } finally { submitting.value = false }
}
onMounted(() => { if (canCheck.value && taskId.value) void query() })
</script>

<template>
  <div class="protection" :class="{ historical: history }">
    <div v-if="!history" class="check-state" role="status">
      <strong v-if="file.versionNumber">版本 {{ file.versionNumber }}</strong>
      <span :class="{ damaged }">{{ current }}</span>
      <time v-if="file.lastCheckedAt" :datetime="file.lastCheckedAt">{{ displayTime(file.lastCheckedAt) }}（上海时间）</time>
    </div>
    <p v-if="damaged" class="notice">
      <template v-if="history">文件检查未通过。</template>暂时不能预览或下载这个版本。请联系管理员修复原件，复查通过后才能恢复使用。
    </p>
    <p v-if="result" role="status" :class="{ notice: task?.status === 'UNAVAILABLE' || task?.status === 'SUPERSEDED' }">
      {{ result }}
      <time v-if="task?.finishedAt" :datetime="task.finishedAt">{{ displayTime(task.finishedAt) }}（上海时间）</time>
    </p>
    <details>
      <summary>技术详情<span v-if="history"> · 版本 {{ history.number }}</span></summary>
      <div class="protection-data">
        <CopyField v-if="!history" label="文件编号" action="复制文件编号" :value="file.id" done="文件编号已复制，可用于核对审计记录。" />
        <p>原件大小 {{ (history ?? file).sizeBytes.toLocaleString('zh-CN') }} 字节</p>
        <p v-if="!history">{{ file.encrypted ? '已加密保存' : '未登记加密信息' }}</p>
        <p>版本编号 <code>{{ history?.id ?? file.currentVersionId }}</code></p>
        <p v-if="history?.restoreFromId">恢复来源版本编号 <code>{{ history.restoreFromId }}</code></p>
        <p v-if="expected">保存时的 SHA-256 校验值 <code>{{ expected }}</code></p>
        <p v-if="taskId">复查编号 <code>{{ taskId }}</code></p>
        <p v-if="task?.finishedAt">复查结束时间 <time :datetime="task.finishedAt">{{ displayTime(task.finishedAt) }}（上海时间）</time></p>
        <p v-if="task?.reasonCode">原因代码 <code>{{ task.reasonCode }}</code></p>
        <p v-if="task?.expectedSha256 && task.expectedSha256 !== expected">复查依据的 SHA-256 校验值 <code>{{ task.expectedSha256 }}</code></p>
        <p v-if="task?.actualSha256">实测 SHA-256 校验值 <code>{{ task.actualSha256 }}</code></p>
        <p v-else-if="task && task.status !== 'PENDING'">这次复查没有可用的实测校验值。</p>
        <p v-if="task?.alertId">告警编号 <code>{{ task.alertId }}</code></p>
      </div>
    </details>
    <button v-if="canCheck" class="secondary-button" :disabled="locked || submitting || querying || task?.status === 'PENDING'" @click="start">
      {{ history ? '复查版本 ' + history.number : '复查当前版本' }}
    </button>
    <p v-if="problem" role="alert" class="notice">{{ problem }}</p>
    <p v-if="paused || error" role="status">{{ error ? '暂时无法读取复查进度。' : '复查仍在进行。' }}
      <button class="secondary-button" :disabled="querying" @click="query()">刷新复查进度</button>
    </p>
  </div>
</template>

<style scoped>
.protection { display: flex; flex-wrap: wrap; min-width: 0; gap: 6px 16px; align-items: start; font-size: .86rem; }
.check-state, .protection > p { flex: 1 1 100%; }
.check-state { display: flex; align-items: baseline; flex-wrap: wrap; gap: 4px 12px; line-height: 1.6; }
.check-state time, .protection > p time { font-size: .81rem; color: var(--muted); }
.protection > p time { display: inline-block; margin-inline-start: .25em; }
.protection details { min-width: 0; max-width: 100%; }
.protection details[open] { flex: 1 1 100%; }
.protection summary { cursor: pointer; color: var(--link); padding-block: 9px; line-height: 1.6; }
.protection-data { display: grid; grid-template-columns: minmax(0, 1fr); gap: 6px; padding-block: 4px 10px; color: var(--muted); overflow-wrap: anywhere; }
.protection code { font-size: .8rem; color: var(--text); user-select: all; }
.historical { margin-top: 6px; }
.damaged { color: var(--danger); }
@media (max-width: 520px) {
  .protection summary { min-height: 44px; padding-block: 11px; }
  .check-state time { flex-basis: 100%; }
  .protection > p time { display: block; margin-inline-start: 0; }
}
</style>
