<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, ApiError, type AccessRequest } from '../api/workflow'
import { displayTime, grantStateText, permissionText, requestStateText } from './workflowLabels'

/**
 * 仅展示申请记录组件已核对过的本人申请。提交和审批结论是历史信息，
 * 此项授权的实时状态与新增权限分别列出，重新申请仍由文件详情核对资格。
 * 每个申请编号挂载独立实例，确认框及异步消息不跟随下一笔申请。
 */
const props = defineProps<{
  requestId: string
  record?: AccessRequest
  busy: boolean
  error: string
  canRequestAccess: boolean
}>()
const emit = defineEmits<{
  refresh: [includeList: boolean]
  close: []
  remember: [event: MouseEvent]
  sessionExpired: []
}>()
const confirming = ref(false)
const withdrawing = ref(false)
const problem = ref('')
const start = ref<HTMLButtonElement>()
const cancel = ref<HTMLButtonElement>()
let active = true
onBeforeUnmount(() => { active = false })

/** 先聚焦取消，防止连续按 Enter 意外确认。取消后回到发起撤回的按钮。 */
function confirmWithdrawal(open: boolean) {
  if (withdrawing.value) return
  confirming.value = open
  problem.value = ''
  void nextTick(() => (open ? cancel.value : start.value)?.focus())
}

function refresh() {
  confirming.value = false
  problem.value = ''
  emit('refresh', false)
}

/** 撤回可能与审批同时发生。只提交一次，失败时也回读详情和列表，不把断线当作撤回成功。 */
async function withdraw() {
  const id = props.requestId
  if (!confirming.value || withdrawing.value || props.record?.id !== id || props.record.status !== 'PENDING') return
  withdrawing.value = true
  problem.value = ''
  try {
    await api<AccessRequest>('/access-requests/' + encodeURIComponent(id) + '/withdrawal', { method: 'POST' })
  } catch (cause) {
    if (!active) return
    if (cause instanceof ApiError && cause.status === 401) return emit('sessionExpired')
    problem.value = cause instanceof ApiError && cause.status < 500 && cause.status !== 408
      ? cause.message + ' 请核对最新状态。' : '暂时无法确认撤回结果。请先核对申请进度。'
  } finally {
    withdrawing.value = false
    confirming.value = false
  }
  if (!active) return
  emit('refresh', true)
  // 确认按钮随处理结果移除。用户已转去其他控件时，不用后台响应抢回焦点。
  await nextTick()
  if (active && document.activeElement === document.body) document.getElementById('request-progress')?.focus()
}
</script>

<template>
  <section class="record-detail" aria-label="申请进度">
    <div class="progress-heading">
      <h3 id="request-progress" tabindex="-1">申请进度</h3>
      <div class="workflow-actions">
        <button class="secondary-button" :disabled="busy || withdrawing" @click="refresh">刷新进度</button>
        <button class="secondary-button" :disabled="withdrawing" @click="emit('close')">收起进度</button>
      </div>
    </div>
    <p v-if="problem" class="notice" role="alert">{{ problem }}</p>
    <p v-if="busy" role="status">正在读取申请进度…</p>
    <p v-else-if="error" class="notice" role="alert">{{ error }}</p>
    <template v-else-if="record">
      <strong>{{ record.fileName ?? '文件申请' }}</strong>
      <dl>
        <dt>申请状态</dt><dd>{{ requestStateText(record.status) }}</dd>
        <dt>申请权限</dt><dd>{{ permissionText(record.permissions) }}</dd>
        <template v-if="record.grantedPermissions?.length"><dt>实际新增</dt><dd>{{ permissionText(record.grantedPermissions) }}</dd></template>
        <dt>申请理由</dt><dd>{{ record.reason }}</dd>
        <template v-if="record.createdAt"><dt>提交时间</dt><dd>{{ displayTime(record.createdAt) }}</dd></template>
        <template v-if="record.decisionReason"><dt>{{ record.status === 'REJECTED' ? '驳回理由' : '处理说明' }}</dt><dd>{{ record.decisionReason }}</dd></template>
        <template v-if="record.decidedBy"><dt>审批人</dt><dd>{{ record.decidedBy.name }}</dd></template>
        <template v-if="record.decidedAt"><dt>决定时间</dt><dd>{{ displayTime(record.decidedAt) }}</dd></template>
        <template v-if="record.grantStatus"><dt>此项授权</dt><dd>{{ grantStateText(record.grantStatus) }}</dd></template>
        <template v-if="record.expiresAt"><dt>授权截止</dt><dd>{{ displayTime(record.expiresAt) }}</dd></template>
      </dl>
      <details>
        <summary>申请编号</summary>
        <code>{{ record.id }}</code>
      </details>
      <div v-if="record.status === 'PENDING'" class="workflow-actions" @keydown.esc="confirmWithdrawal(false)">
        <template v-if="confirming">
          <p id="withdraw-note">撤回后将停止审批，已有授权不受影响。</p>
          <button ref="cancel" class="secondary-button" :disabled="withdrawing" @click="confirmWithdrawal(false)">取消</button>
          <button class="secondary-button" aria-describedby="withdraw-note" :disabled="withdrawing" @click="withdraw">确认撤回</button>
          <span v-if="withdrawing" role="status">正在撤回申请…</span>
        </template>
        <button v-else ref="start" class="secondary-button" @click="confirmWithdrawal(true)">撤回申请</button>
      </div>
      <RouterLink v-if="record.fileName || record.status !== 'CLOSED'" :id="'record-file-' + record.id"
        :to="{ name: 'file', params: { fileId: record.fileId } }" @click="emit('remember', $event)">{{
          canRequestAccess && (['REJECTED', 'WITHDRAWN'].includes(record.status) || ['REVOKED', 'EXPIRED'].includes(record.grantStatus ?? ''))
            ? '前往文件查看能否重新申请' : '前往文件'
        }}</RouterLink>
    </template>
  </section>
</template>

<style scoped>
.record-detail {
  display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; padding: 14px;
  border: 1px solid var(--border); border-radius: 10px; overflow-wrap: anywhere;
}
.progress-heading { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.record-detail h3 { margin: 0; font-size: 1rem; }
.record-detail dl { display: grid; grid-template-columns: max-content minmax(0,1fr); gap: 8px 16px; margin: 0; }
.record-detail dt { color: var(--muted); }
.record-detail dd { margin: 0; white-space: pre-wrap; }
.record-detail summary { color: var(--muted); width: fit-content; }
.record-detail code { user-select: all; }
.record-detail a { color: var(--link); text-decoration: underline; text-underline-offset: 3px; justify-self: start; }
.workflow-actions p { flex-basis: 100%; }
@media (max-width: 730px) {
  .record-detail { padding: 12px; gap: 8px; }
  .record-detail summary { line-height: 44px; }
  .record-detail a { display: inline-flex; align-items: center; min-height: 44px; }
  .record-detail dl { column-gap: 12px; }
}
@media (max-width: 374px) {
  .record-detail dl { grid-template-columns: minmax(0, 1fr); gap: 2px; }
  .record-detail dd + dt { margin-top: 6px; }
}
</style>
