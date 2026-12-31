<script setup lang="ts">
/**
 * 归档所有者和审批人共用的未决操作。父页面以账号为 key，切换身份时旧请求不再改变新页面。
 * 核对卡独立于列表，即使已批准、已清理、记录换页或列表暂时不可读，也能单独读取本人回执。
 */
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
import { ApiError, SessionRestored } from '../api/workflow'
import { disposalStates, readDisposalReceipt, validReference } from '../api/destruction'
import type { Archive, Disposal, DisposalReference, ReceiptScope } from '../api/destruction'

const props = defineProps<{ actor: string, scope: ReceiptScope, busy: boolean }>()
const emit = defineEmits<{ checked: [message: string], expired: [] }>()
type Entry = { item: DisposalReference, message: string, empty: boolean }
const pending = reactive(new Map<string, Entry>())
const memoryOnly = ref(false)
const storage = 'miyu.disposal.' + props.scope + '.' + props.actor
const lifetime = new AbortController()
const checking = ref('')
const writing = ref('')
const cards = computed(() => Array.from(pending.values()).filter(entry => entry.item.id !== writing.value))
const deciding = props.scope === 'DECIDED'
const unknown = deciding ? '暂时无法确认审批结果。请先核对，不要重复审批。'
  : '暂时无法确认结果。请先核对，不要重复提交。'

/** 只拣出核对用的业务编号。名称、申请理由、草稿、审批意见和查询结论均不跨页面保存。 */
function reference(item: DisposalReference) {
  const { id, applicantId, fileId, versionId, retryId } = item
  return { id, applicantId, fileId, versionId, retryId }
}
try {
  const saved = JSON.parse(sessionStorage.getItem(storage) ?? '[]')
  if (Array.isArray(saved)) for (const item of saved) {
    if (validReference(item, props.scope, props.actor)) pending.set(item.id,
      { item: reference(item), message: unknown, empty: false })
  }
} catch { memoryOnly.value = true }

function persist() {
  try {
    if (pending.size) sessionStorage.setItem(storage, JSON.stringify(Array.from(pending.values(), entry => reference(entry.item))))
    else sessionStorage.removeItem(storage)
    memoryOnly.value = false
  } catch { memoryOnly.value = true }
}

/** 空页之后仍须从服务端重新读取原范围。只有原申请人、文件、版本和申请编号都不变才可重新确认。 */
function forFile(row: Archive) {
  return cards.value.find(({ item }) => item.fileId === row.fileId && item.versionId === row.versionId)
}
function forDecision(row: Disposal) {
  return pending.get(row.id)
}
function reconsider(row: Disposal) {
  const entry = forDecision(row)
  return entry?.empty && entry.item.applicantId === row.applicantId && entry.item.fileId === row.fileId
    && entry.item.versionId === row.versionId && row.status === 'PENDING'
}
function forRetry(row: Disposal) {
  return cards.value.some(({ item }) => item.retryId === row.id || item.id === row.operationId)
}

/**
 * 先保存原编号再发请求，页面卸载时保留它。超时、断线和不匹配的成功应答统一改为只读核对。
 * 第一次明确遭拒可以结束跟踪。若是核对后明确重提，旧操作仍可能已完成，必须保留核对入口。
 */
async function execute(item: DisposalReference, write: () => Promise<Disposal>) {
  const previous = pending.get(item.id)
  if (writing.value || checking.value || lifetime.signal.aborted || (previous && !previous.empty)
    || !validReference(item, props.scope, props.actor)) return
  writing.value = item.id
  pending.set(item.id, { item: reference(item), message: unknown, empty: false })
  persist()
  try {
    const result = await write()
    if (lifetime.signal.aborted) return
    pending.delete(item.id)
    return result
  } catch (error) {
    if (lifetime.signal.aborted) return
    if (error instanceof SessionRestored || (error instanceof ApiError && [400, 401, 403, 404, 409, 422].includes(error.status))) {
      if (!previous) pending.delete(item.id)
      throw error
    }
  } finally {
    writing.value = ''
    if (!lifetime.signal.aborted) persist()
  }
}

/** 服务端只返回现在仍允许本账号查看的原单。显示实际状态，不能把批准、重试与清理完成混为一谈。 */
function outcome(row: Disposal) {
  const name = '《' + row.name + '》'
  if (!deciding) return '已核对' + name + '的销毁申请。' + disposalStates[row.status] + '。'
  if (row.status === 'REJECTED') return '你已驳回' + name + '的销毁申请，原件仍保留。'
  const state = row.status === 'COMPLETED' ? '全部版本已清理。' : row.status === 'FAILED'
    ? '清理未完成，仍不能取回。' : '取件已停止，正在清理。'
  return '你已批准销毁' + name + '。' + state
}

async function check(entry: Entry) {
  if (checking.value || writing.value || props.busy || lifetime.signal.aborted) return
  const item = entry.item
  checking.value = item.id
  entry.empty = false
  const signal = AbortSignal.any([lifetime.signal, AbortSignal.timeout(15_000)])
  let message = ''
  try {
    const row = await readDisposalReceipt(item, props.scope, props.actor, signal)
    if (lifetime.signal.aborted) return
    signal.throwIfAborted()
    if (row) {
      message = outcome(row)
      pending.delete(item.id)
      persist()
    } else {
      // 未查到本人决定不说明其他人已处理，也可能只是原请求尚未完成。重新读取列表后才开放重新确认。
      entry.empty = true
      entry.message = deciding ? '暂未查到你的审批记录。请稍后再核对。' : '暂未查到本次申请。请稍后再核对。'
    }
  } catch (error) {
    if (lifetime.signal.aborted) return
    if (error instanceof ApiError && error.status === 401) emit('expired')
    else entry.message = '暂时无法核对。请稍后再试。'
    return
  } finally { checking.value = '' }
  emit('checked', message)
}

defineExpose({ execute, forFile, forDecision, reconsider, forRetry, checking })
onBeforeUnmount(() => lifetime.abort())
</script>

<template>
  <section v-for="entry in cards" :key="entry.item.id" class="receipt-card" aria-label="待核对的销毁记录">
    <p role="status">{{ entry.message }}</p>
    <details>
      <summary>{{ deciding ? '申请编号' : '操作编号' }}</summary>
      <code>{{ entry.item.id }}</code>
    </details>
    <button type="button" class="secondary-button" :disabled="busy || !!checking || !!writing" @click="check(entry)">
      {{ checking === entry.item.id ? '正在核对…' : '核对本次结果' }}
    </button>
  </section>
  <p v-if="memoryOnly && cards.length" class="notice" role="alert">浏览器无法保留编号。离开页面前，请先核对结果。</p>
</template>

<style scoped>
.receipt-card { min-width: 0; padding: 12px; background: var(--field); border-radius: 10px; overflow-wrap: anywhere; }
.receipt-card p { margin: 0; }
.receipt-card summary { width: fit-content; min-height: 44px; padding-block: 10px; color: var(--muted); cursor: pointer; }
.receipt-card code { display: block; margin-bottom: 10px; }
.receipt-card button { min-height: 44px; max-width: 100%; white-space: normal; }
</style>
