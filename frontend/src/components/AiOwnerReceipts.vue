<script setup lang="ts">
/**
 * 文件详情与“云端处理申请”共用的本人核对入口。按当前账号区分标签页中的未决操作，
 * 提交前保存定位编号。只读核对不会自动申请、撤回或再次停止，离开页面后仍可回来查。
 */
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
import { ApiError, isBusinessId } from '../api/workflow'
import { readOwnerOperation, type AiReview, type OwnerOperation } from '../api/aiReviews'

const props = defineProps<{ actor: string; fileId?: string; generation?: string | null; busy: boolean }>()
const emit = defineEmits<{ checked: [message: string]; expired: [] }>()
type Pending = { item: OwnerOperation; message: string; empty: boolean }
const saved = reactive(new Map<string, Pending>())
const checking = ref('')
const writing = ref('')
const lifetime = new AbortController()
const memoryOnly = ref(false)
const storage = 'miyu.pendingAiOwner.' + props.actor
const key = (value: OwnerOperation) => value.scope + '.' + value.id
const visible = computed(() => Array.from(saved.values()).filter(entry =>
  key(entry.item) !== writing.value && (!props.fileId || entry.item.fileId === props.fileId)))
const unknown = (item: OwnerOperation) => item.scope === 'SUBMITTED'
  ? '暂时无法确认是否已提交申请。请先核对，避免重复申请。' : '暂时无法确认是否已停止处理。请先核对这份申请。'

try {
  const values = JSON.parse(sessionStorage.getItem(storage) ?? '[]')
  if (Array.isArray(values)) for (const row of values) {
    if (!['SUBMITTED', 'MINE'].includes(row?.scope) || ![row.id, row.fileId, row.versionId, row.generation].every(isBusinessId)) continue
    const { scope, id, fileId, versionId, generation } = row
    const item = { scope, id, fileId, versionId, generation }
    saved.set(key(item), { item, message: unknown(item), empty: false })
  }
} catch { memoryOnly.value = true }

function persist() {
  try {
    // 仅这四个编号和核对类型可以跨刷新。不得把文件名、用途、期限、审批意见或原始请求写入浏览器。
    if (saved.size) sessionStorage.setItem(storage, JSON.stringify(Array.from(saved.values(), ({ item }) =>
      ({ scope: item.scope, id: item.id, fileId: item.fileId, versionId: item.versionId, generation: item.generation }))))
    else sessionStorage.removeItem(storage)
    memoryOnly.value = false
  } catch { memoryOnly.value = true }
}

/** 只允许同一处理批次核对后的显式重提。操作编号沿用原值，即使第一次请求随后完成也不会再建一单。 */
function submission(generation: string | null) {
  return visible.value.find(entry => entry.item.scope === 'SUBMITTED' && entry.item.generation === generation)
}
function stopping(id: string) { return saved.has('MINE.' + id) }

async function submit(item: OwnerOperation, write: () => Promise<string>) {
  const id = key(item)
  const previous = saved.get(id)
  if (checking.value || writing.value || (previous && !previous.empty)) return
  writing.value = id
  saved.set(id, { item, message: unknown(item), empty: false })
  persist()
  try {
    const receipt = await write()
    if (lifetime.signal.aborted) return
    saved.delete(id)
    return receipt
  } catch (error) {
    if (lifetime.signal.aborted) return
    if (error instanceof ApiError && [400, 401, 403, 404, 409, 422].includes(error.status)) {
      // 新操作遭明确拒绝时没有成功回执需要恢复。原操作号重提发生冲突时仍须保留最初的核对入口。
      if (!previous) saved.delete(id)
      throw error
    }
  } finally {
    writing.value = ''
    if (!lifetime.signal.aborted) persist()
  }
}

function outcome(item: OwnerOperation, row: AiReview) {
  if (row.status === 'WITHDRAWN') return row.decidedAt ? '已停止今后的云端处理。' : '这份申请已撤回。'
  if (row.status === 'REJECTED') return '这份申请已驳回。可在申请记录中查看原因。'
  if (row.status === 'CLOSED' || row.status === 'EXPIRED') return '这份申请已结束，目前不能再据此处理。'
  if (item.scope === 'MINE') return row.status === 'PENDING'
    ? '这份申请仍待审批。如需撤回，请重新确认。' : '本次核对时许可仍有效。如需停止，请重新确认。'
  return row.status === 'PENDING' ? '已查到本次申请，正在等待审批。' : '已查到本次申请，负责人已批准。'
}

async function check(entry: Pending) {
  if (checking.value || writing.value || props.busy) return
  const item = entry.item
  checking.value = key(item)
  entry.empty = false
  const signal = AbortSignal.any([lifetime.signal, AbortSignal.timeout(15_000)])
  let message = ''
  try {
    const row = await readOwnerOperation(item, props.actor, signal)
    if (lifetime.signal.aborted) return
    signal.throwIfAborted()
    if (!row) {
      // 空页也可能是提交尚未结束。禁止自动猜测单号，禁止直接用新操作编号另建一份申请。
      entry.empty = true
      entry.message = '暂未查到这次操作的记录。请稍后再核对。'
    } else {
      message = outcome(item, row)
      saved.delete(key(item))
      persist()
    }
  } catch (error) {
    if (lifetime.signal.aborted) return
    if (error instanceof ApiError && error.status === 401) emit('expired')
    else entry.message = '暂时无法核对这份申请。请稍后再试。'
    return
  } finally { checking.value = '' }
  emit('checked', message)
}

function obsolete(entry: Pending) {
  return entry.empty && !!props.fileId && !!props.generation && props.generation !== entry.item.generation
}

/** 新版本或重新处理后的批次不再接受旧操作。仅在本人已查过空回执后允许收起该提醒。 */
function dismiss(entry: Pending) {
  if (!obsolete(entry) || checking.value || props.busy) return
  saved.delete(key(entry.item))
  persist()
}

onBeforeUnmount(() => lifetime.abort())
defineExpose({ submit, submission, stopping, checking, visible })
</script>

<template>
  <p v-if="visible.length && memoryOnly" class="notice">浏览器无法保留入口。请在离开本页前核对结果。</p>
  <div v-for="entry in visible" :key="key(entry.item)" class="owner-check" data-testid="ai-owner-check">
    <p v-if="checking === key(entry.item)" role="status">正在核对你的申请…</p>
    <p v-else role="alert">{{ entry.message }}</p>
    <details>
      <summary>{{ entry.item.scope === 'SUBMITTED' ? '提交编号' : '申请编号' }} …{{ entry.item.id.slice(-6) }}</summary>
      <code>{{ entry.item.id }}</code>
    </details>
    <div class="workflow-actions">
      <button type="button" class="secondary-button" :disabled="busy || !!checking" @click="check(entry)">核对本次结果</button>
      <button v-if="obsolete(entry)" type="button" class="secondary-button" :disabled="busy || !!checking"
        @click="dismiss(entry)">处理条件已变，收起旧提醒</button>
      <RouterLink v-if="!fileId" :to="{ name: 'file', params: { fileId: entry.item.fileId } }">查看当前文件</RouterLink>
    </div>
  </div>
</template>

<style scoped>
.owner-check { display: grid; min-width: 0; gap: .55rem; padding: 1rem; background: var(--raised); border-radius: 12px; overflow-wrap: anywhere; }
.owner-check p { margin: 0; }
.owner-check summary { width: fit-content; padding-block: .35rem; cursor: pointer; color: var(--muted); }
.owner-check button { min-height: 44px; }
</style>
