<script setup lang="ts">
/**
 * 主管仅处理其他人仍在等待审批的销毁申请。每次只展开一张确认单。
 * 换账号时清空列表、草稿和回执，后台提醒不能覆盖正在核对的范围。
 */
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ApiError, securityLevelNames, SessionRestored, type Page } from '../api/workflow'
import { decideDisposal, listDisposals, type Disposal } from '../api/destruction'
import { useWorkspaceRead } from './workspaceRead'
import { byteCount, displayTime } from './workflowLabels'
import PaginationControls from './PaginationControls.vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import DisposalReceipts from './DisposalReceipts.vue'

const props = defineProps<{ accountId: string }>()
const emit = defineEmits<{ sessionExpired: [], changed: [] }>()
const { data, busy, error, read } = useWorkspaceRead<Page<Disposal>>(() => emit('sessionExpired'))
const page = ref(1)
const size = 5
const area = ref<HTMLElement>()
const sending = ref(false)
const active = ref<{ item: Disposal, decision: 'APPROVE' | 'REJECT' }>()
const reason = ref('')
const confirmed = ref(false)
const receipt = ref('')
const warning = ref('')
const tracking = ref<InstanceType<typeof DisposalReceipts>>()
let lifetime = new AbortController()

function close() {
  active.value = undefined
  reason.value = ''
  confirmed.value = false
}

async function load(at: number, keepResult = false) {
  if (sending.value || tracking.value?.checking) return
  close()
  if (!keepResult) warning.value = receipt.value = ''
  page.value = at
  const result = await read(async signal => {
    const bounded = AbortSignal.any([signal, AbortSignal.timeout(15_000)])
    const query = (number: number) => listDisposals('PENDING',props.accountId,number,size,bounded)
    const first = await query(at)
    const last = Math.max(1, Math.ceil(first.total / size))
    return at > last ? query(last) : first
  })
  if (result) page.value = result.page
}

/** 操作中收到刷新提醒只保留当前用户正在检查的原单，提交时由服务端再次核对。 */
function refreshReminder() {
  if (!sending.value && !active.value) return load(1)
}

defineExpose({ refreshReminder })

/** 即便本人决定暂时查不到，也要重新读取待办。只有同一笔仍待审批，才允许重新看单并独立确认。 */
async function checked(message: string) {
  const current = lifetime
  warning.value = ''
  receipt.value = message
  if (message) emit('changed')
  await load(page.value, true)
  if (!current.signal.aborted) area.value?.focus()
}

function focus(id: string) { void nextTick(() => document.getElementById(id)?.focus()) }

function begin(item: Disposal, decision: 'APPROVE' | 'REJECT') {
  if (busy.value || sending.value || active.value || item.applicantId === props.accountId || tracking.value?.checking
    || !data.value?.items.includes(item) || (tracking.value?.forDecision(item) && !tracking.value.reconsider(item))) return
  warning.value = receipt.value = ''
  active.value = { item, decision }
  focus('destruction-confirm')
}

function cancel() {
  if (!active.value || sending.value) return
  const { item, decision } = active.value
  close()
  focus(decision + '-' + item.id)
}

/** 只在收到匹配回执后报告审批结果。队列移除也可能是其他负责人已经处理，不能据此认定成功。 */
async function submit() {
  const selected = active.value
  const tracker = tracking.value
  if (!tracker || tracker.checking || !selected || busy.value || sending.value || selected.item.applicantId === props.accountId
    || (selected.decision === 'APPROVE' ? !confirmed.value : !reason.value.trim())) return
  const current = lifetime
  const { item, decision } = selected
  sending.value = true
  warning.value = receipt.value = ''
  try {
    const signal = AbortSignal.any([current.signal, AbortSignal.timeout(25_000)])
    const result = await tracker.execute(item, async () => {
      const row = await decideDisposal(item, props.accountId, decision, reason.value, signal)
      signal.throwIfAborted()
      return row
    })
    if (current.signal.aborted) return
    if (result) receipt.value = result.status === 'REJECTED' ? '已驳回《' + result.name + '》的销毁申请，原件仍保留。'
      : '已批准销毁《' + result.name + '》，取件已停止。申请人可查看清理进度。'
  } catch (failure) {
    if (current.signal.aborted) return
    if (failure instanceof ApiError && failure.status === 401) { emit('sessionExpired'); return }
    if (failure instanceof SessionRestored) {
      warning.value = '登录已恢复。请重新核对申请和销毁范围，再确认处理。'
      confirmed.value = false
      return
    }
    if (failure instanceof ApiError && [400,422].includes(failure.status)) {
      warning.value = '审批未提交，请核对文件范围和填写内容。'
      return
    }
    warning.value = failure instanceof ApiError && [403,404,409].includes(failure.status)
      ? '申请或审批权限已变化，请重新核对待审记录。'
      : '暂时无法确认审批结果。请联系管理员核对申请编号 ' + item.id + '，不要重复提交。'
  } finally {
    if (!current.signal.aborted) sending.value = false
  }
  if (current.signal.aborted) return
  if (receipt.value) emit('changed')
  await load(page.value,true)
  if (!current.signal.aborted) area.value?.focus()
}

watch(() => props.accountId, () => {
  lifetime.abort()
  lifetime = new AbortController()
  sending.value = false
  void load(1)
}, { immediate: true })
onBeforeUnmount(() => lifetime.abort())
</script>

<template>
  <header class="page-intro review-heading">
    <h1>销毁审批</h1>
    <button type="button" class="secondary-button" :disabled="busy || sending || !!active || !!tracking?.checking" @click="load(page)">
      <WorkspaceGlyph name="refresh" />刷新队列
    </button>
  </header>
  <section ref="area" tabindex="-1" class="panel workflow-panel destruction" aria-label="待我处理的销毁申请">
    <p v-if="receipt" role="status" class="success-notice">{{ receipt }}</p>
    <p v-if="warning" role="alert" class="notice">{{ warning }}</p>
    <DisposalReceipts :key="accountId" ref="tracking" :actor="accountId" scope="DECIDED"
      :busy="busy || sending || !!active" @checked="checked" @expired="emit('sessionExpired')" />
    <p v-if="busy" role="status">正在核对销毁申请…</p>
    <p v-else-if="error" role="alert" class="notice">未能读取销毁申请，请刷新队列。</p>
    <template v-else-if="data?.items.length">
      <p class="muted">审批范围包括当前版和所有历史版本。以下时间均为上海时间。</p>
      <article v-for="row in data.items" :key="row.id" :aria-labelledby="'title-' + row.id">
        <h2 :id="'title-' + row.id">{{ row.name }}</h2>
        <p class="muted">{{ row.applicantName }} 申请于 {{ displayTime(row.requestedAt) }}</p>
        <dl>
          <dt>申请原因</dt><dd>{{ row.reason }}</dd>
          <dt>文件信息</dt><dd>{{ securityLevelNames[row.securityLevel] }} · 最新版为第 {{ row.versionNumber }} 版</dd>
          <dt>归档时间</dt><dd><time :datetime="row.archivedAt">{{ displayTime(row.archivedAt) }}</time></dd>
          <dt>销毁范围</dt><dd><strong>全部 {{ row.versionCount }} 个版本，共 {{ byteCount(row.totalBytes) }}</strong></dd>
        </dl>
        <details><summary>申请编号</summary><code>{{ row.id }}</code></details>
        <form v-if="active?.item.id === row.id" class="decision" @submit.prevent="submit">
          <template v-if="active.decision === 'APPROVE'">
            <h3>批准销毁全部 {{ row.versionCount }} 个版本？</h3>
            <p>批准后立即停止取件。系统将永久清理所有版本，无法还原。已下载的副本和外部备份不受影响。</p>
            <label class="confirm">
              <input id="destruction-confirm" v-model="confirmed" type="checkbox" required :disabled="sending" />
              已核对文件和销毁范围
            </label>
          </template>
          <template v-else>
            <label>驳回原因
              <textarea id="destruction-confirm" v-model="reason" required rows="2" maxlength="300" :disabled="sending"
                placeholder="说明需要保留原件的原因"></textarea>
            </label>
            <p class="muted">申请人可以看到驳回原因。原件会保留。</p>
          </template>
          <div class="workflow-actions">
            <button type="button" class="secondary-button" :disabled="sending" @click="cancel">取消</button>
            <button v-if="active.decision === 'APPROVE'" class="secondary-button danger" :disabled="sending || !confirmed">确认批准销毁</button>
            <button v-else class="primary-button" :disabled="sending || !reason.trim()">确认驳回</button>
            <span v-if="sending" role="status">正在提交…</span>
          </div>
        </form>
        <p v-else-if="tracking?.forDecision(row) && !tracking.reconsider(row)" class="muted">审批结果待核对</p>
        <div v-else class="workflow-actions">
          <button :id="'APPROVE-' + row.id" type="button" class="secondary-button danger" :disabled="!!active || !!tracking?.checking"
            @click="begin(row, 'APPROVE')">{{ tracking?.reconsider(row) ? '重新核对并批准' : '批准销毁' }}</button>
          <button :id="'REJECT-' + row.id" type="button" class="secondary-button" :disabled="!!active || !!tracking?.checking"
            @click="begin(row, 'REJECT')">{{ tracking?.reconsider(row) ? '重新核对并驳回' : '驳回' }}</button>
        </div>
      </article>
      <PaginationControls class="pages" :page="data.page" :size="data.size" :total="data.total"
        :busy="!!active || sending || !!tracking?.checking" @change="load" />
    </template>
    <p v-else role="status">暂无待你处理的销毁申请。</p>
  </section>
</template>

<style scoped>
.review-heading { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 12px; }
.review-heading button, .destruction button, .destruction summary { min-height: 44px; }
.destruction, article, dd { min-width: 0; overflow-wrap: anywhere; }
article { border-top: 1px solid var(--border); padding: 16px 0; }
h2, h3 { font-size: 1rem; margin: 0; }
.muted, dt { color: var(--muted); font-size: .89rem; }
dl { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 8px 18px; margin: 12px 0 0; }
dd { margin: 0; white-space: pre-wrap; }
summary { width: fit-content; cursor: pointer; color: var(--muted); padding-block: 10px; }
details { margin-bottom: 6px; }
.decision { display: grid; gap: 12px; background: var(--field); padding: 14px; border-radius: 10px; }
.decision label { display: grid; min-width: 0; gap: 6px; }
.decision textarea { width: 100%; min-width: 0; resize: vertical; padding: 10px; border: 1px solid var(--control-border); border-radius: 8px; background: var(--surface); color: var(--text); }
.decision .confirm { cursor: pointer; grid-template-columns: 20px minmax(0,1fr); align-items: center; min-height: 44px; }
.confirm input { width: 18px; height: 18px; margin: 0; }
.destruction .danger:not(:disabled) { color: var(--danger); }
@media (max-width: 560px) {
  dl { column-gap: 10px; }
  .destruction .pages { display: grid; grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr); gap: 6px; }
  .pages :deep([role="status"]) { grid-column: 1 / -1; }
  .pages :deep(button) { min-height: 44px; padding-inline: 6px; }
  .pages :deep(span) { font-size: .8rem; }
}
</style>
