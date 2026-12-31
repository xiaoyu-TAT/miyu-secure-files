<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { ApiError } from '../api/workflow'
import type { FileView } from '../api/workflow'
import { indexState, processingError, proposeProcessing, rebuildIndex, stopProcessing } from '../api/aiReviews'
import type { IndexState } from '../api/aiReviews'
import { dateInput, displayTime, shanghaiInstant } from './workflowLabels'
import AiDisclosure from './AiDisclosure.vue'
import AiOwnerReceipts from './AiOwnerReceipts.vue'

/**
 * 只给文件所有者展示。默认收起，不为一次普通预览加载审批数据。
 * 重建将让旧引用失效，因此即使没有外发申请，也先明确说明再由本人确认。
 */
const props = defineProps<{ file: FileView }>()
const emit = defineEmits<{ expired: []; changed: [] }>()
const current = ref<IndexState>()
const busy = ref(false)
const warning = ref('')
const message = ref('')
const purpose = ref('')
const until = ref('')
const modal = ref<HTMLDialogElement>()
const receipts = ref<InstanceType<typeof AiOwnerReceipts>>()
const unresolved = computed(() => receipts.value?.submission(current.value?.generation ?? null))
const locked = computed(() => busy.value || !!receipts.value?.checking)
const action = ref<'propose' | 'stop' | 'rebuild'>('propose')
const formError = ref('')
const lifetime = new AbortController()
const signal = () => AbortSignal.any([lifetime.signal, AbortSignal.timeout(15_000)])
let operation = ''
onBeforeUnmount(() => { lifetime.abort(); modal.value?.close() })

const localText = computed(() => {
  const row = current.value
  if (!row) return ''
  return { READY: '可以在本机查找正文。', QUEUED: '正在准备正文，稍后刷新查看进度。',
    NO_TEXT: '没有可检索的文字。可以用文件名查找。', FAILED: '本次未能读出正文。请核对文件后重新处理。' }[row.state]
})
const cloudText = computed(() => {
  const row = current.value
  if (!row) return ''
  // 原件暂时不可读时，申请仍可撤回。不要让“正在准备”掩盖用户已经提交过的申请。
  if (row.state === 'QUEUED' && row.cloudState === 'PENDING') return '申请仍在等待审批。正文准备好后才能批准，你现在可以撤回。'
  if (row.state === 'QUEUED' && row.cloudState === 'WAITING') return '申请已批准。等正文准备好后，再核对能否使用云端辅助。'
  if (row.state !== 'READY') return ''
  if (row.reason === 'REVIEW_ENDING') return '上次申请已到期。现在可以在本机查找，稍后刷新再申请。'
  return {
    LOCAL_ONLY: row.reason === 'LOCAL_LEVEL' ? '这份文件的密级要求只在本机处理。'
      : row.reason === 'SENSITIVE_CONTENT' ? '可能含有敏感内容，仅在本机查找。'
        : '系统无法完整确认这份文件适合外发，仅在本机查找。',
    AVAILABLE: '需要按意思查找时，可单独申请云端处理。',
    PENDING: '已提交云端处理申请，等待其他负责人审批。',
    WAITING: '已批准，正在等待处理。',
    RUNNING: '正在用脱敏后的片段准备云端辅助查找。',
    READY: '可以在查找时选择云端辅助。每次仍会检查问题和范围。',
    FAILED: '暂时无法使用云端辅助。请先核对处理记录，仍可在本机查找。',
    DISABLED: row.reviewId ? '已有批准，但本机未连接模型服务。' : '本机未连接模型服务。可以先提交申请，批准并接通服务后才会处理。',
  }[row.cloudState]
})
const title = computed(() => action.value === 'propose' ? '申请云端处理'
  : action.value === 'rebuild' ? '重新处理正文？' : current.value?.cloudState === 'PENDING' ? '撤回申请？' : '停止云端处理？')

async function refresh() {
  if (locked.value || modal.value?.open || lifetime.signal.aborted) return
  busy.value = true
  warning.value = ''
  current.value = undefined
  try { current.value = await indexState(props.file, signal()) }
  catch (error) {
    if (lifetime.signal.aborted) return
    if (error instanceof ApiError && error.status === 401) emit('expired')
    else warning.value = processingError(error)
  } finally { busy.value = false }
}

function toggle(event: Event) {
  if ((event.target as HTMLDetailsElement).open) void refresh()
}

function checked(receipt: string) {
  message.value = receipt
  emit('changed')
  void refresh()
}

async function open(kind: typeof action.value) {
  const row = current.value
  if (!row || locked.value || modal.value?.open || !receipts.value) return
  if (kind === 'propose' && (!row.canRequest || (unresolved.value && !unresolved.value.empty))) return
  if (kind === 'stop' && (!row.reviewId || receipts.value.stopping(row.reviewId))) return
  if (kind === 'rebuild' && (!row.canRebuild || unresolved.value)) return
  action.value = kind
  formError.value = ''
  message.value = ''
  purpose.value = ''
  until.value = dateInput(new Date(Date.now() + 86_400_000))
  // 同一批次的首次提交才生成操作号。核对空页后若主动再确认，也须沿用原编号交给服务端去重。
  operation = kind === 'propose' ? unresolved.value?.item.id ?? crypto.randomUUID() : ''
  await nextTick()
  if (lifetime.signal.aborted || !modal.value || current.value !== row) return
  modal.value.showModal()
  modal.value.scrollTop = 0
}

function clearDraft() {
  if (busy.value || modal.value?.open) return
  purpose.value = until.value = formError.value = operation = ''
}

async function confirm() {
  const row = current.value
  const owner = receipts.value
  if (!row || !row.generation || !owner || locked.value || !modal.value?.open) return
  let expires = ''
  if (action.value === 'propose') {
    try {
      const value = shanghaiInstant(until.value)
      if (value.getTime() <= Date.now() || value.getTime() > Date.now() + 30 * 86_400_000) throw new Error()
      expires = value.toISOString()
    } catch { formError.value = '请选择未来 30 天内的时间。'; return }
    if (!purpose.value.trim()) { formError.value = '请写明为什么需要云端处理。'; return }
  }
  busy.value = true
  warning.value = ''
  const target = { fileId: row.fileId, versionId: row.versionId, generation: row.generation }
  const timeout = signal()
  // 正在提交时保持原先的版本与操作标题。关闭弹窗后再丢弃旧状态，避免“撤回申请”变成“停止处理”。
  try {
    if (action.value === 'propose') {
      const result = await owner.submit({ ...target, id: operation, scope: 'SUBMITTED' }, async () => {
        await proposeProcessing(row, purpose.value.trim(), expires, operation, props.file.owner.id, timeout)
        timeout.throwIfAborted()
        return '已提交。你可以在“云端处理申请”查看进度。'
      })
      if (!result || lifetime.signal.aborted) return
      message.value = result
    } else if (action.value === 'stop' && row.reviewId) {
      const id = row.reviewId
      const result = await owner.submit({ ...target, id, scope: 'MINE' }, async () => {
        await stopProcessing(id, timeout)
        timeout.throwIfAborted()
        return row.cloudState === 'PENDING' ? '已撤回申请。' : '已停止今后的云端处理。'
      })
      if (!result || lifetime.signal.aborted) return
      message.value = result
    } else if (action.value === 'rebuild') {
      await rebuildIndex(props.file, row, timeout)
      if (lifetime.signal.aborted) return
      timeout.throwIfAborted()
      message.value = '已安排重新处理。请稍后刷新。'
    } else throw new Error()
    emit('changed')
  } catch (error) {
    if (lifetime.signal.aborted) return
    if (error instanceof ApiError && error.status === 401) emit('expired')
    else warning.value = processingError(error, true)
  } finally {
    modal.value?.close()
    current.value = undefined
    busy.value = false
  }
  if (!warning.value && !lifetime.signal.aborted) await refresh()
}
</script>

<template>
  <details class="panel workflow-panel index-panel" data-testid="index-panel" @toggle="toggle">
    <summary>正文查找与云端处理<span v-if="receipts?.visible.length"> · 结果待核对</span></summary>
    <div class="index-body">
      <AiOwnerReceipts ref="receipts" :actor="file.owner.id" :file-id="file.id" :generation="current?.generation"
        :busy="busy" @checked="checked" @expired="emit('expired')" />
      <p v-if="warning" role="alert" class="notice">{{ warning }}</p>
      <p v-if="message" role="status">{{ message }}</p>
      <p v-if="busy" role="status">正在核对处理进度…</p>
      <template v-if="current">
        <p>{{ localText }}</p>
        <p v-if="cloudText" class="muted">{{ cloudText }}</p>
        <p v-if="current.expiresAt">申请的截止时间为 {{ displayTime(current.expiresAt) }}（上海时间）。</p>
      </template>
      <div class="workflow-actions">
        <button v-if="current?.canRequest && (!unresolved || unresolved.empty)" class="primary-button" type="button"
          :disabled="locked" @click="open('propose')">{{ unresolved ? '重新确认申请' : '申请云端处理' }}</button>
        <button v-if="current?.reviewId && !receipts?.stopping(current.reviewId)" type="button" class="secondary-button"
          :disabled="locked" @click="open('stop')">{{ current.cloudState === 'PENDING' ? '撤回申请' : '停止云端处理' }}</button>
        <button type="button" class="secondary-button" :disabled="locked" @click="refresh">刷新处理进度</button>
        <button v-if="current?.canRebuild && !unresolved && !(current.reviewId && receipts?.stopping(current.reviewId))"
          type="button" class="secondary-button" :disabled="locked" @click="open('rebuild')">重新处理正文</button>
        <RouterLink to="/employee?tab=ai-reviews">查看云端处理申请</RouterLink>
      </div>
    </div>
    <dialog ref="modal" class="item-dialog" data-testid="index-confirm" aria-labelledby="processing-question"
      @cancel="busy && $event.preventDefault()" @close="clearDraft">
      <form class="index-body" @submit.prevent="confirm">
        <h2 id="processing-question" autofocus tabindex="-1">{{ title }}</h2>
        <strong>{{ file.name }} · 版本 {{ file.versionNumber }}</strong>
        <template v-if="action === 'propose'">
          <AiDisclosure />
          <p v-if="unresolved" class="notice">将按原提交编号核对。请重新填写用途与期限，不会自动发送。</p>
          <label>申请用途<input v-model="purpose" :disabled="busy" maxlength="300" required placeholder="用途请勿写入敏感信息" /></label>
          <label>允许处理至（上海时间）<input v-model="until" type="datetime-local" :disabled="busy" required /></label>
          <p class="muted">最长 30 天，不能晚于文件保留期。</p>
        </template>
        <p v-else-if="action === 'rebuild'">会清除当前查找记录与已生成的向量，旧出处将失效。未完成的申请和已有批准会结束。需要云端辅助时请重新申请。</p>
        <p v-else>当前申请和相关处理会结束。系统将重新准备本机查找，不会收回已经发出的内容。</p>
        <p v-if="formError" class="notice" role="alert">{{ formError }}</p>
        <div class="workflow-actions">
          <button type="button" class="secondary-button" :disabled="busy" @click="modal?.close()">取消</button>
          <button type="submit" class="primary-button" :disabled="busy">{{ action === 'propose' ? '确认提交' : action === 'rebuild' ? '确认重新处理' : current?.cloudState === 'PENDING' ? '确认撤回' : '确认停止' }}</button>
        </div>
      </form>
    </dialog>
  </details>
</template>

<style scoped>
.index-panel summary { cursor: pointer; font-weight: 600; padding-block: .45rem; }
.index-body { display: grid; gap: .85rem; margin-block-start: .8rem; overflow-wrap: anywhere; }
.index-body :is(p, h2) { margin: 0; }
.index-body :is(input, label) { min-width: 0; width: 100%; }
.index-panel dialog { width: min(35rem, calc(100vw - 24px)); overflow: auto; }
.index-panel dialog label { display: grid; gap: .4rem; }
.index-panel dialog .index-body { margin: 0; }
</style>
