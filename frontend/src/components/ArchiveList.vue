<script setup lang="ts">
/**
 * 本人已归档目录和处置记录。缺少完整操作范围时按未能核对提示刷新。
 * 取回只读当前版本，销毁须由另一位负责人审批，失败后仅允许重试已批准的清理任务。
 */
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ApiError, isBusinessId, securityLevelNames, SessionRestored, type Page } from '../api/workflow'
import { listArchives, type ArchivedFile } from '../api/fileLifecycle'
import { disposalStates, downloadArchive, listDisposals, mayReadArchive, recheckArchive, retryDisposal, submitDisposal,
  type Archive, type Disposal } from '../api/destruction'
import { byteCount } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'
import PaginationControls from './PaginationControls.vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import DisposalReceipts from './DisposalReceipts.vue'

const props = defineProps<{ accountId: string }>()
const emit = defineEmits<{ expired: [] }>()
const { data, busy, error, read, clear } = useWorkspaceRead<Page<ArchivedFile>>(() => emit('expired'))
const history = useWorkspaceRead<Page<Disposal>>(() => emit('expired'))
const records = computed(() => history.data.value)
const showingHistory = ref(false)
// 归档列表与本人全部申请独立分页。查看某份文件时由接口过滤，避免刚好不在首屏时误报没有申请。
const filterFile = ref<string>()
const loading = computed(() => busy.value || history.busy.value)
const page = ref(1)
const size = 5
const clock = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium' })
const show = (value: string) => clock.format(new Date(value))
const active = ref<{ item: Archive, operationId: string }>()
const retryId = ref('')
const reason = ref('')
const sending = ref(false)
const receipt = ref('')
const warning = ref('')
const tracking = ref<InstanceType<typeof DisposalReceipts>>()
const locked = computed(() => sending.value || !!active.value || !!retryId.value || !!tracking.value?.checking)
const area = ref<HTMLElement>()
let lifetime = new AbortController()
// 归档时刻可能精确到微秒，不能先转换成毫秒。只有原账号返回同一文件、同一版和同一归档时刻才恢复。
const pendingChecks = ref(new Map<string, string>())
const memoryOnly = ref(false)
const checkKey = (item: Archive) => 'miyu.archiveCheck.' + props.accountId + '/' + item.fileId + '/' + item.versionId + '/' + item.archivedAt

/** 只记已受理任务号。恢复任务只改变按钮，不自动查询或重新提交，已批准销毁的档案不再提供复检。 */
function rememberCheck(key: string, id?: string) {
  if (id) pendingChecks.value.set(key, id)
  else pendingChecks.value.delete(key)
  try {
    if (id) sessionStorage.setItem(key, id)
    else sessionStorage.removeItem(key)
  } catch { memoryOnly.value = true }
}

function restoreChecks(items: Archive[]) {
  for (const item of items) {
    const key = checkKey(item)
    if (!mayReadArchive(item)) { rememberCheck(key); continue }
    if (pendingChecks.value.has(key)) continue
    try {
      const id = sessionStorage.getItem(key)
      if (isBusinessId(id)) pendingChecks.value.set(key, id)
    } catch { memoryOnly.value = true }
  }
}

function resetForm() {
  reason.value = retryId.value = ''
  active.value = undefined
}

function clearNotices() { receipt.value = warning.value = '' }

/** 两个可见范围分开读取，刷新时不复用旧账号数据，末页为空时按服务器当前总数退回。 */
async function load(number: number, keepResult = false) {
  if (sending.value || tracking.value?.checking) return
  resetForm()
  if (!keepResult) clearNotices()
  page.value = number
  if (showingHistory.value) {
    clear()
    const result = await history.read(async signal => {
      const bounded = AbortSignal.any([signal, AbortSignal.timeout(15_000)])
      const query = (at: number) => listDisposals('MINE', props.accountId, at, size, bounded, filterFile.value)
      const first = await query(number)
      const last = Math.max(1, Math.ceil(first.total / size))
      return number > last ? query(last) : first
    })
    if (result) page.value = result.page
    return
  }
  history.clear()
  const current = lifetime
  const result = await read(async signal => {
    const bounded = AbortSignal.any([signal, AbortSignal.timeout(15_000)])
    const first = await listArchives(number, size, bounded)
    const last = Math.max(1, Math.ceil(first.total / size))
    return number > last ? listArchives(last, size, bounded) : first
  })
  if (result && !current.signal.aborted) {
    page.value = result.page
    restoreChecks(result.items)
  }
}

/** 查询空页也要重读归档列表，不能仅凭空页推断申请没有送达。 */
async function checked(message: string) {
  const current = lifetime
  warning.value = ''
  receipt.value = message
  await load(page.value, true)
  if (!current.signal.aborted) area.value?.focus()
}

function changeTab(historyTab: boolean, fileId?: string) {
  if (locked.value || (showingHistory.value === historyTab && filterFile.value === fileId)) return
  filterFile.value = fileId
  showingHistory.value = historyTab
  void load(1)
}

function focus(id: string) { void nextTick(() => document.getElementById(id)?.focus()) }

function begin(item: Archive) {
  const previous = tracking.value?.forFile(item)
  if (locked.value || loading.value || item.destructionStatus !== null || !data.value?.items.includes(item)
    || (previous && (!previous.empty || previous.item.retryId))) return
  clearNotices()
  // 上次查询空页后重新核对，沿用原操作号。即使原请求随后才到达，也不能再建第二张单。
  active.value = { item, operationId: previous?.item.id ?? crypto.randomUUID() }
  focus('destruction-reason')
}

function cancel(id: string) {
  if (sending.value) return
  resetForm()
  focus(id)
}

/**
 * 复检只认列表中具体的归档版本。请求排队后按钮切换为只读查询，避免每次查看进度都建立新任务。
 * 获取结果的过程中若已批准销毁、权限变化或任务不再可见，刷新可办理范围，不因读取故障丢掉任务号。
 */
async function recheck(item: Archive) {
  if (locked.value || !mayReadArchive(item)) return
  const current = lifetime
  const key = checkKey(item)
  const task = pendingChecks.value.get(key)
  clearNotices()
  sending.value = true
  try {
    const result = await recheckArchive(item, props.accountId,
      AbortSignal.any([current.signal, AbortSignal.timeout(15_000)]), task)
    if (current.signal.aborted) return
    const title = '《' + item.name + '》第 ' + item.versionNumber + ' 版'
    if (result.status === 'PENDING') {
      rememberCheck(key, result.id)
      receipt.value = title + '正在等待复检。稍后点击“查看复检结果”。'
      return
    }
    rememberCheck(key)
    if (result.status === 'VERIFIED') {
      receipt.value = title + '与保存时一致，仍处于归档状态。复检完成于 ' + show(result.finishedAt!) + '。'
    } else if (result.status === 'FAILED') {
      warning.value = title + '与保存时不一致，已停止下载。请联系管理员修复原件后再复检。'
    } else if (result.status === 'UNAVAILABLE') {
      warning.value = title + '暂时无法核对。请联系管理员检查原件，稍后重试。'
    } else {
      warning.value = title + '的复检已停止。请核对最新归档记录。'
      sending.value = false
      await load(page.value, true)
    }
  } catch (failure) {
    if (current.signal.aborted) return
    if (failure instanceof ApiError && failure.status === 401) { emit('expired'); return }
    if (failure instanceof ApiError && [403,404,409].includes(failure.status)) {
      warning.value = '档案或权限已变化，无法继续复检。请核对最新归档记录。'
      sending.value = false
      await load(page.value, true)
    } else if (failure instanceof SessionRestored) warning.value = '登录已恢复。请重新核对原件，再发起复检。'
    else warning.value = task ? '暂时无法核对复检结果，请稍后再查看。' : '暂时无法确认复检是否已提交，请稍后重试。'
  } finally {
    if (!current.signal.aborted) sending.value = false
  }
}

/** 响应只有在当前账号页面仍有效时才交给浏览器。收到字节并不表示客户端已经落盘。 */
async function retrieve(item: Archive) {
  if (locked.value) return
  const current = lifetime
  clearNotices()
  sending.value = true
  try {
    const blob = await downloadArchive(item, AbortSignal.any([current.signal, AbortSignal.timeout(60_000)]))
    if (current.signal.aborted) return
    const url = URL.createObjectURL(blob)
    try {
      const link = document.createElement('a')
      link.href = url
      link.download = item.name
      link.click()
      receipt.value = '已请求浏览器下载《' + item.name + '》第 ' + item.versionNumber + ' 版。'
    } finally { window.setTimeout(() => URL.revokeObjectURL(url), 1000) }
  } catch (failure) {
    if (current.signal.aborted) return
    if (failure instanceof ApiError && failure.status === 401) { emit('expired'); return }
    if (failure instanceof ApiError && [403, 404, 409].includes(failure.status)) {
      warning.value = '档案或权限已变化，无法取回。请核对最新归档记录。'
      sending.value = false
      await load(page.value, true)
    } else if (failure instanceof ApiError && failure.code === 'FILE_INTEGRITY_FAILED') {
      warning.value = '文件与保存时不一致，已停止下载。请联系管理员修复原件，再点击“复检原件”。'
    } else warning.value = '暂时无法取回原件，请稍后重试。'
  } finally {
    if (!current.signal.aborted) sending.value = false
  }
}

/** 回执丢失只读本人记录，不推断已成功，也不能自动重新提交。重试时沿用已批准单的清理轮次。 */
async function submit(retry?: Disposal) {
  const proposal = active.value
  const tracker = tracking.value
  if (!tracker || tracker.checking || sending.value || (retry ? retry.id !== retryId.value || retry.status !== 'FAILED'
    || !retry.operationId || tracker.forRetry(retry) :
    !proposal || !reason.value.trim())) return
  const current = lifetime
  const signal = AbortSignal.any([current.signal, AbortSignal.timeout(25_000)])
  sending.value = true
  clearNotices()
  try {
    const { fileId, versionId } = retry ?? proposal!.item
    const target = { id: retry ? retry.operationId! : proposal!.operationId, applicantId: props.accountId,
      fileId, versionId, retryId: retry?.id }
    const row = await tracker.execute(target, async () => {
      const result = retry ? await retryDisposal(retry, signal)
        : await submitDisposal(proposal!.item, props.accountId, reason.value, proposal!.operationId, signal)
      signal.throwIfAborted()
      return result
    })
    if (current.signal.aborted) return
    if (row) receipt.value = '《' + row.name + '》' + disposalStates[row.status] + '。'
  } catch (failure) {
    if (current.signal.aborted) return
    if (failure instanceof ApiError && failure.status === 401) { emit('expired'); return }
    if (failure instanceof SessionRestored) {
      warning.value = '登录已恢复。请重新核对文件和销毁范围，再确认提交。'
      return
    }
    if (failure instanceof ApiError && [400, 422].includes(failure.status)) {
      warning.value = '未提交，请核对文件范围和填写内容。'
      return
    }
    warning.value = failure instanceof ApiError && [403, 404, 409].includes(failure.status)
      ? '状态或权限已变化，请核对当前记录。'
      : '暂时无法确认结果。请先核对申请记录，确认前不要重复提交。'
  } finally {
    if (!current.signal.aborted) sending.value = false
  }
  if (current.signal.aborted) return
  showingHistory.value = true
  if (proposal) filterFile.value = proposal.item.fileId
  await load(retry ? page.value : 1, true)
  if (!current.signal.aborted) area.value?.focus()
}

watch(() => props.accountId, () => {
  lifetime.abort()
  lifetime = new AbortController()
  filterFile.value = undefined
  pendingChecks.value.clear()
  memoryOnly.value = false
  sending.value = showingHistory.value = false
  void load(1)
}, { immediate: true })
onBeforeUnmount(() => lifetime.abort())
</script>

<template>
  <header class="page-intro">
    <h1>已归档</h1>
    <p>文件已停止共享。你可以取回归档时的最新版。全部版本清理完成后才会释放空间。</p>
  </header>
  <section ref="area" tabindex="-1" class="panel workflow-panel archives" aria-label="我的归档记录">
    <div class="workflow-actions sections">
      <div class="switch" role="group" aria-label="归档记录类型">
        <button type="button" :aria-pressed="!showingHistory" :disabled="locked" @click="changeTab(false)">归档文件</button>
        <button type="button" :aria-pressed="showingHistory" :disabled="locked" @click="changeTab(true)">我的销毁申请</button>
      </div>
      <button type="button" class="icon-action" aria-label="刷新归档记录" title="刷新归档记录"
        :disabled="loading || locked" @click="load(page)"><WorkspaceGlyph name="refresh" /></button>
    </div>
    <div v-if="filterFile" class="workflow-actions sections">
      <span class="muted">仅显示这份文件的申请</span>
      <button type="button" class="secondary-button" :disabled="locked" @click="changeTab(true)">查看全部</button>
    </div>
    <p v-if="warning" role="alert" class="notice">{{ warning }}</p>
    <p v-if="receipt" role="status" class="success-notice">{{ receipt }}</p>
    <DisposalReceipts :key="accountId" ref="tracking" :actor="accountId" scope="SUBMITTED"
      :busy="loading || sending || !!active || !!retryId" @checked="checked" @expired="emit('expired')" />
    <p v-if="memoryOnly && pendingChecks.size" class="notice" role="alert">浏览器无法保留复检编号。请留在本页查看结果。</p>
    <p v-if="sending" role="status">正在办理，请稍候…</p>
    <p v-if="loading" role="status">正在读取归档记录…</p>
    <p v-else-if="error || history.error.value" role="alert" class="notice">未能读取归档记录，请稍后刷新。</p>
    <template v-else-if="showingHistory">
      <template v-if="records?.items.length">
        <p class="muted">以下时间均为上海时间。</p>
        <ul class="workflow-list">
          <li v-for="row in records.items" :key="row.id">
            <div class="identification">
              <strong>{{ row.name }}</strong>
              <small>全部 {{ row.versionCount }} 个版本 · {{ byteCount(row.totalBytes) }} · {{ securityLevelNames[row.securityLevel] }}</small>
              <small>申请于 {{ show(row.requestedAt) }}</small>
            </div>
            <div class="progress">
              <strong :class="{ caution: row.status === 'FAILED' }">{{ disposalStates[row.status] }}</strong>
              <small v-if="row.rejectionReason">驳回原因　{{ row.rejectionReason }}</small>
              <small v-else-if="row.completedAt">清理完成于 {{ show(row.completedAt) }}</small>
              <small v-else-if="row.decidedAt">已清理 {{ row.clearedCount }} / {{ row.versionCount }} 个版本，不能再取回。</small>
              <small v-else>审批前仍可取回原件。</small>
            </div>
            <details><summary>申请详情</summary>
              <p>归档于 {{ show(row.archivedAt) }}，最新版为第 {{ row.versionNumber }} 版。</p>
              <p>申请原因　{{ row.reason }}</p>
              <p v-if="row.decidedAt">审批于 {{ show(row.decidedAt) }}</p>
              <small>申请编号　{{ row.id }}</small>
            </details>
            <template v-if="row.status === 'FAILED' && !tracking?.forRetry(row)">
              <form v-if="retryId === row.id" class="decision" @submit.prevent="submit(row)">
                <p>继续清理这份文件的剩余原件？清理完成前仍会占用空间。</p>
                <div class="workflow-actions">
                  <button id="cancel-retry" type="button" class="secondary-button" :disabled="sending" @click="cancel('retry-' + row.id)">取消</button>
                  <button class="secondary-button danger" :disabled="sending">确认重试</button>
                </div>
              </form>
              <button v-else :id="'retry-' + row.id" type="button" class="secondary-button" :disabled="locked"
                @click="clearNotices(); retryId = row.id; focus('cancel-retry')">重试清理</button>
            </template>
          </li>
        </ul>
        <PaginationControls class="pages" :page="records.page" :total="records.total" :size="records.size" :busy="locked" @change="load" />
      </template>
      <p v-else role="status">还没有销毁申请。</p>
    </template>
    <template v-else-if="data?.items.length">
      <p class="muted">以下时间均为上海时间。</p>
      <ul class="workflow-list">
        <li v-for="item in data.items" :key="item.fileId">
          <div class="identification">
            <strong>{{ item.name }}</strong>
            <small>版本 {{ item.versionNumber }} · {{ securityLevelNames[item.securityLevel] }}
              · 共 {{ item.versionCount }} 个版本，{{ byteCount(item.totalBytes) }}
            </small>
          </div>
          <div class="times">
            <small>保留到期 <time :datetime="item.retentionUntil">{{ show(item.retentionUntil) }}</time></small>
            <small>完成归档 <time :datetime="item.archivedAt">{{ show(item.archivedAt) }}</time></small>
          </div>
          <template v-if="item.destructionStatus !== undefined">
            <div class="workflow-actions item-actions">
              <template v-if="mayReadArchive(item)">
                <button type="button" class="secondary-button" :disabled="locked" @click="retrieve(item)">取回原件</button>
                <button type="button" class="secondary-button" :disabled="locked" @click="recheck(item)">
                  {{ pendingChecks.has(checkKey(item)) ? '查看复检结果' : '复检原件' }}
                </button>
              </template>
              <template v-if="!item.destructionStatus">
                <button v-if="!tracking?.forFile(item) || tracking.forFile(item)?.empty && !tracking.forFile(item)?.item.retryId"
                  :id="'apply-' + item.fileId" type="button" class="secondary-button"
                  :disabled="locked" @click="begin(item)">{{ tracking?.forFile(item) ? '重新核对申请' : '申请销毁' }}</button>
                <small v-else>销毁申请待核对</small>
              </template>
              <template v-else>
                <small>{{ disposalStates[item.destructionStatus] }}</small>
                <button type="button" class="secondary-button" :disabled="locked" @click="changeTab(true, item.fileId)">查看申请</button>
              </template>
            </div>
            <form v-if="active?.item.fileId === item.fileId" :aria-label="'申请销毁' + item.name" class="decision" @submit.prevent="submit()">
              <h3>申请销毁这份文件的全部 {{ item.versionCount }} 个版本？</h3>
              <p>负责人批准后将立即停止取件，并永久清理所有版本，共 {{ byteCount(item.totalBytes) }}。已下载的副本和外部备份不受影响。</p>
              <label>申请原因
                <textarea id="destruction-reason" v-model="reason" rows="2" maxlength="300" required
                  :disabled="sending" placeholder="请勿填写文件正文或口令"></textarea>
              </label>
              <div class="workflow-actions">
                <button type="button" class="secondary-button" :disabled="sending" @click="cancel('apply-' + item.fileId)">取消</button>
                <button class="secondary-button danger" :disabled="sending || !reason.trim()">提交销毁申请</button>
              </div>
            </form>
          </template>
          <small v-else>未能核对版本范围，请刷新后再操作。</small>
        </li>
      </ul>
      <PaginationControls class="pages" :page="data.page" :total="data.total" :size="data.size" :busy="locked" @change="load" />
    </template>
    <p v-else role="status">还没有到期归档的文件。</p>
  </section>
</template>

<style scoped>
.archives, .archives li > * { min-width: 0; overflow-wrap: anywhere; }
.archives button, summary { min-height: 44px; }
.sections { justify-content: space-between; gap: 4px; }
.switch { display: flex; flex-wrap: wrap; gap: 4px; }
.switch button { padding-inline: 10px; border: 0; border-radius: 8px; background: none; color: var(--muted); cursor: pointer; }
.switch button[aria-pressed="true"] { background: var(--raised); color: var(--text); font-weight: 600; }
.archives .workflow-list li { gap: 8px 18px; }
.identification { flex: 1 1 14rem; }
.progress { flex: 1 1 11rem; }
.times { flex: 0 1 auto; }
.archives small { display: block; margin-top: 4px; }
details { flex-basis: 100%; }
summary { width: fit-content; padding-block: 10px; color: var(--muted); cursor: pointer; }
.decision { flex-basis: 100%; background: var(--field); padding: 14px; border-radius: 10px; display: grid; gap: 12px; }
.decision h3 { margin: 0; font-size: 1rem; }
.decision label { display: grid; gap: 6px; min-width: 0; }
.decision textarea { width: 100%; min-width: 0; resize: vertical; padding: 10px; border-radius: 8px; border: 1px solid var(--control-border); background: var(--surface); color: var(--text); }
.archives .danger:not(:disabled), .caution { color: var(--danger); }
@media (max-width: 560px) {
  .archives .times { flex-basis: 100%; }
  .switch button { padding-inline: 6px; font-size: .9rem; }
  .item-actions { width: 100%; }
  .item-actions button { flex: 1 1 auto; white-space: normal; }
  .archives .pages { display: grid; grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr); gap: 6px; }
  .pages :deep([role="status"]) { grid-column: 1 / -1; }
  .pages :deep(button) { min-height: 44px; padding-inline: 6px; }
  .pages :deep(span) { font-size: .8rem; }
}
</style>
