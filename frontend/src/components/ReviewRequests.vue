<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { api, ApiError, errorMessage, submitJson } from '../api/workflow'
import type { AccessRequest, Capabilities, Page } from '../api/workflow'
import PaginationControls from './PaginationControls.vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import { useWorkspaceRead } from './workspaceRead'
import { displayRatio, displayTime, grantStateText, permissionText, requestStateText } from './workflowLabels'

/**
 * 审批入口始终使用 REVIEW 范围。概览保留可直接处理的待审队列，
 * 侧栏与图例通过同一组状态参数进入明细。读取历史无需文件内容权限。
 */
type Status = 'PENDING' | 'APPROVED' | 'REJECTED'
const labels = { PENDING: '待审申请', APPROVED: '已批准', REJECTED: '已驳回' }
const emit = defineEmits<{ sessionExpired: [] }>()
const props = defineProps<{
  accountId: string  // 当前审批人的账号编号，用于在页面阻止自审，服务端仍会复核
}>()
const route = useRoute()
const filter = computed(() => {
  const status = route.query.status
  if (status === 'PENDING' || status === 'APPROVED' || status === 'REJECTED') return status
})
const status = computed(() => filter.value ?? 'PENDING')
const pending = computed(() => status.value === 'PENDING')
const size = 20
const page = ref(1)
const rejecting = ref('')
const reason = ref('')
const message = ref('')
const busy = ref(false)
const days = ref<number>()
const receipt = ref<AccessRequest>()
// 区分本次成功提交与他人已先处理的结果，后者只能展示回读到的结论。
const previouslyDecided = ref(false)
const expire = () => emit('sessionExpired')
const { data: queue, busy: loading, error: loadError, read: readQueue } = useWorkspaceRead<Page<AccessRequest>>(expire)
const { data: history, error: chartError, read: readHistory, clear: clearHistory } =
  useWorkspaceRead<{
    approved: number;  // 已批准申请总数，包含授权已到期的历史申请
    rejected: number   // 已驳回申请总数
  }>(expire)

let active = true
onBeforeUnmount(() => { active = false })

/** 按状态、页码和页大小查询审批范围内的记录，与个人申请使用不同的可见范围。 */
function requestPage(state: Status, at: number, limit: number, signal: AbortSignal) {
  return api<Page<AccessRequest>>(`/access-requests?scope=REVIEW&status=${state}&page=${at}&size=${limit}`, { signal })
}

/** 待审总数直接取自队列。历史只需总数，各取最小分页，不把首屏记录数当成全部申请。 */
function loadDistribution() {
  return readHistory(async signal => {
    const [approved, rejected] = await Promise.all([
      requestPage('APPROVED', 1, 1, signal), requestPage('REJECTED', 1, 1, signal),
    ])
    return { approved: approved.total, rejected: rejected.total }
  })
}
const distribution = computed(() => {
  if (filter.value || !queue.value || !history.value) return
  const counts = { PENDING: queue.value.total, APPROVED: history.value.approved, REJECTED: history.value.rejected }
  const total = counts.PENDING + counts.APPROVED + counts.REJECTED
  const rows = (Object.keys(labels) as Status[]).map(key => ({
    key, name: labels[key], count: counts[key], ratio: total ? counts[key] / total : 0,
  }))
  return { total, rows }
})
const number = new Intl.NumberFormat('zh-CN')

/** 队列与统计独立读取，历史统计失败仍能审批。末页最后一笔被处理后退回有效页。 */
async function load(at = page.value) {
  page.value = at
  const state = status.value
  const result = await readQueue(async signal => {
    const current = await requestPage(state, at, size, signal)
    const last = Math.max(1, Math.ceil(current.total / size))
    return at > last ? requestPage(state, last, size, signal) : current
  })
  if (!result) return
  page.value = result.page
  if (!result.items.some(item => item.id === rejecting.value)) startReject('')
}

/** 概览需要同时刷新历史分布，单一状态的明细只取当前列表，切换时取消旧统计。 */
function refresh(at = page.value) {
  if (!filter.value) void loadDistribution()
  else clearHistory()
  return load(at)
}

// Vue Router 会复用同一路由组件。切换视图时清掉旧草稿和回执，读取器会取消上一轮请求。
watch(filter, () => {
  if (route.name !== 'admin') return
  message.value = ''
  receipt.value = undefined
  startReject('')
  void refresh(1)
}, { immediate: true })

onMounted(() => {
  // 旧实例可缺少此能力，只展示服务器默认期限。分享期限属于另一项业务。
  void api<Capabilities>('/file-capabilities').then(result => {
    if (active) days.value = result.approvalDefaultDays
  }).catch(error => { if (active && error instanceof ApiError && error.status === 401) expire() })
})

/** 将驳回理由绑定到目标申请，切换到另一张或取消时清空上次输入。 */
function startReject(id: string) {
  rejecting.value = id
  reason.value = ''
  if (id) void nextTick(() => document.getElementById('review-reason')?.focus())
}

/** 仅在返回 REQUEST_DECIDED 时回读同一笔决定。保留已提交的回执，即使刷新队列失败也可核对。 */
async function decide(item: AccessRequest, decision: 'APPROVE' | 'REJECT') {
  // 只对仍在待审队列且由他人提交的申请执行决定。驳回理由必须属于当前正在操作的申请。
  if (busy.value || loading.value || !pending.value || item.status !== 'PENDING' || item.applicant.id === props.accountId) return
  if (decision === 'REJECT' && (rejecting.value !== item.id || !reason.value.trim())) return
  busy.value = true
  message.value = ''
  receipt.value = undefined
  const path = '/access-requests/' + encodeURIComponent(item.id)
  try {
    let final: AccessRequest
    let already = false
    try {
      final = await submitJson<AccessRequest>(path + '/decisions',
        decision === 'APPROVE' ? { decision } : { decision, reason: reason.value.trim() })
    } catch (error) {
      if (!(error instanceof ApiError && error.code === 'REQUEST_DECIDED') || !active) throw error
      already = true
      final = await api<AccessRequest>(path)
    }
    if (!active) return
    // 决定已提交时可能从侧栏进入历史。刷新当前列表，不把待审提示插入另一个状态的记录中。
    if (pending.value) {
      receipt.value = final
      previouslyDecided.value = already
    }
    startReject('')
    await refresh()
  } catch (error) {
    if (!active) return
    if (error instanceof ApiError && error.status === 401) expire()
    else message.value = errorMessage(error)
  } finally { if (active) busy.value = false }
}
</script>

<template>
  <header class="page-intro review-head">
    <h1>{{ filter ? labels[filter] : '审批工作台' }}</h1>
    <button class="secondary-button" :disabled="busy || loading" @click="refresh()">
      <WorkspaceGlyph name="refresh" />{{ pending ? '刷新队列' : '刷新记录' }}
    </button>
    <p v-if="status === 'APPROVED'">批准记录保留原决定。请核对每笔授权的当前状态和截止时间。</p>
    <p v-else-if="status === 'REJECTED'">按申请时间查看驳回理由和处理人。</p>
    <p v-else>核对申请用途、操作范围和授权期限后，逐笔处理文件访问申请。</p>
  </header>

  <section v-if="!filter && !loadError" class="panel workflow-panel distribution" aria-labelledby="distribution-title">
    <div class="review-head">
      <h2 id="distribution-title">申请状态分布</h2>
      <span v-if="distribution">共 {{ number.format(distribution.total) }} 份申请</span>
    </div>
    <div v-if="chartError" class="notice" role="alert">
      历史统计读取失败。{{ chartError }}
      <button class="secondary-button" @click="loadDistribution">重试统计</button>
    </div>
    <template v-else-if="distribution">
      <div v-if="distribution.total" class="distribution-bar" aria-hidden="true">
        <span v-for="row in distribution.rows" :key="row.key" :class="row.key" :style="{ flexGrow: row.count }"></span>
      </div>
      <div class="distribution-links">
        <RouterLink v-for="row in distribution.rows" :key="row.key" :to="{ name: 'admin', query: { status: row.key } }"
          :class="row.key" :aria-label="'查看' + row.name + '，' + row.count + ' 份'">
          <span class="legend"><i aria-hidden="true"></i>{{ row.name }}</span>
          <strong>{{ number.format(row.count) }}</strong>
          <small v-if="distribution.total">{{ displayRatio(row.ratio) }}</small>
          <WorkspaceGlyph name="chevron-right" />
        </RouterLink>
      </div>
    </template>
    <p v-else role="status">正在汇总申请状态…</p>
  </section>

  <section class="panel workflow-panel review-panel" aria-labelledby="review-title">
    <div class="review-head">
      <h2 id="review-title">{{ !filter ? '待审申请' : pending ? '待处理队列' : '审批记录' }}</h2>
      <span v-if="queue && queue.total">{{ number.format(queue.total) }} 份 · 按申请时间从新到旧</span>
    </div>
    <div v-if="receipt" class="success-notice" role="status">
      {{ previouslyDecided ? '这笔申请此前已处理。' : '已处理申请。' }}{{ receipt.applicant.name }} · {{ receipt.fileName ?? '文件' }} · {{ permissionText(receipt.permissions) }} · {{ requestStateText(receipt.status) }}
      <details><summary>核对处理结果</summary>
        <p>申请编号 {{ receipt.id }}</p>
        <p v-if="receipt.decidedBy">审批人 {{ receipt.decidedBy.name }}</p>
        <p v-if="receipt.decidedAt">决定时间 {{ displayTime(receipt.decidedAt) }}</p>
        <p v-if="receipt.grantStatus">此项授权{{ grantStateText(receipt.grantStatus) }}</p>
        <p v-if="receipt.expiresAt">授权截止 {{ displayTime(receipt.expiresAt) }}</p>
        <p v-if="receipt.decisionReason">驳回理由 {{ receipt.decisionReason }}</p>
      </details>
    </div>
    <p v-if="message" class="notice" role="alert">{{ message }}</p>
    <p v-if="loadError" class="notice" role="alert">{{ pending ? '队列' : '审批记录' }}读取失败。{{ loadError }}
      <button class="secondary-button" @click="refresh()">重试</button>
    </p>
    <p v-else-if="loading" role="status">正在读取{{ labels[status] }}{{ pending ? '' : '记录' }}…</p>
    <template v-else-if="queue">
      <ul v-if="queue.items.length" class="review-list">
        <li v-for="item in queue.items" :key="item.id">
          <div class="application">
            <h3>{{ item.fileName ?? '文件' }}</h3>
            <p>{{ item.applicant.name }}申请<strong>{{ permissionText(item.permissions) }}</strong>
              <time v-if="item.createdAt" :datetime="item.createdAt">{{ displayTime(item.createdAt) }}</time>
            </p>
            <p>申请理由 · {{ item.reason }}</p>
            <details><summary>核对申请编号与文件编号</summary>
              <p>申请编号 {{ item.id }}</p><p>文件编号 {{ item.fileId }}</p>
            </details>
          </div>
          <div v-if="item.status !== 'PENDING'" class="decision">
            <strong :class="item.status">{{ requestStateText(item.status) }}</strong>
            <p v-if="item.grantStatus">此项授权{{ grantStateText(item.grantStatus) }}</p>
            <p v-if="item.expiresAt">授权截止 {{ displayTime(item.expiresAt) }}</p>
            <p v-if="item.decisionReason">驳回理由 · {{ item.decisionReason }}</p>
            <p v-if="item.decidedBy || item.decidedAt">
              <span v-if="item.decidedBy">审批人 {{ item.decidedBy.name }}</span>
              <time v-if="item.decidedAt" :datetime="item.decidedAt">{{ displayTime(item.decidedAt) }}</time>
            </p>
          </div>
          <p v-else-if="item.applicant.id === props.accountId">本人申请由其他管理员处理。</p>
          <div v-else-if="pending" class="workflow-actions" :class="{ 'reject-form': rejecting === item.id }">
            <template v-if="rejecting === item.id">
              <label>驳回理由<input id="review-reason" v-model="reason" maxlength="500" :disabled="busy" /></label>
              <button class="secondary-button" :disabled="busy || loading || !reason.trim()" @click="decide(item, 'REJECT')">确认驳回</button>
              <button class="secondary-button" :disabled="busy" @click="startReject('')">取消</button>
            </template>
            <template v-else>
              <span v-if="!days">按服务端默认期限授权</span>
              <button class="primary-button" :disabled="busy || loading" @click="decide(item, 'APPROVE')">{{ days ? `批准 ${days} 天` : '批准' }}</button>
              <button class="secondary-button" :disabled="busy || loading" @click="startReject(item.id)">驳回</button>
            </template>
          </div>
        </li>
      </ul>
      <div v-else class="empty-review">
        <WorkspaceGlyph name="APPROVALS" />
        <strong>{{ pending ? '暂无待审申请。' : '暂无' + labels[status] + '的申请。' }}</strong>
        <p v-if="pending">收到新的访问申请后，刷新队列即可处理。</p>
        <RouterLink v-if="filter" class="secondary-button" to="/admin">返回审批概览</RouterLink>
        <div v-else class="workflow-actions">
          <RouterLink class="secondary-button" to="/admin?status=APPROVED">查看已批准申请</RouterLink>
          <RouterLink class="secondary-button" to="/admin?status=REJECTED">查看已驳回申请</RouterLink>
        </div>
      </div>
      <PaginationControls v-if="queue.total" :page="queue.page" :size="queue.size" :total="queue.total" :busy="busy || loading" @change="load" />
    </template>
  </section>
</template>

<style scoped>
.review-head { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; }
.page-intro.review-head { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 0 12px; }
.page-intro.review-head p { grid-column: 1; }
.page-intro.review-head button { grid-row: 1 / 3; grid-column: 2; }
.review-head span, time, .review-list .workflow-actions span { color: var(--muted); font-size: .82rem; }
.review-list :is(span, strong) + time { margin-left: 10px; display: inline-block; }
.distribution, .review-panel { font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.PENDING { --state: var(--amber); }
.APPROVED { --state: var(--accent, var(--success)); }
.REJECTED { --state: var(--danger); }
.distribution-bar { display: flex; height: 12px; overflow: hidden; border-radius: 4px; }
.distribution-bar span { flex-basis: 0; background: var(--state); }
.distribution-links { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px; }
.distribution-links a, .legend { display: flex; align-items: center; gap: 8px; }
.distribution-links a { padding: 8px; border-radius: 7px; min-height: 44px; font-size: .88rem; transition: background-color 150ms ease; }
.distribution-links a:is(:hover, :focus-visible) { background: var(--raised); }
.legend { flex: none; }
.legend i { width: 9px; height: 9px; border-radius: 3px; background: var(--state); }
.distribution-links strong { margin-left: auto; font-size: 1.16rem; font-weight: 580; }
.distribution-links small, .distribution-links .workspace-glyph { color: var(--muted); }
.distribution-links small { font-size: .8rem; }
.review-list li { display: flex; flex-wrap: wrap; align-items: start; gap: 12px 28px; padding-block: 18px; font-size: .88rem; }
.application { flex: 1 1 20rem; min-width: 0; }
.application strong { color: var(--text); margin-left: 4px; font-weight: 550; }
.application details, .review-panel summary { margin-top: 6px; color: var(--link); font-size: .82rem; }
.decision { flex: 1 1 16rem; min-width: 0; }
.decision strong { color: var(--state); }
.review-list .workflow-actions { margin: 0; }
.review-list .workflow-actions span, .reject-form label { width: 100%; }
.reject-form { flex: 1 1 16rem; }
.empty-review { display: grid; justify-items: center; gap: 8px; padding-block: 24px; text-align: center; font-size: .88rem; }
.empty-review > .workspace-glyph { color: var(--accent); width: 30px; height: 30px; margin-bottom: 4px; }
.empty-review .workflow-actions { justify-content: center; margin-top: 8px; }
@media (max-width: 1070px) {
  .distribution-links { grid-template-columns: minmax(0, 1fr); gap: 0; }
  .distribution-links small { min-width: 4rem; text-align: end; }
}
@media (max-width: 650px) {
  .page-intro.review-head button { grid-row: 1; }
  .page-intro.review-head p { grid-column: 1 / -1; }
  .review-list li { flex-direction: column; align-items: stretch; }
  .application, .decision, .reject-form { flex: auto; }
  .review-list summary { padding-block: 6px; }
}
</style>
