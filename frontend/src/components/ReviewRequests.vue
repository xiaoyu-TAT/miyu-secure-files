<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { api, ApiError, errorMessage, submitJson, workspaceSummary } from '../api/workflow'
import type { AccessRequest, Capabilities, Page, WorkspaceSummary } from '../api/workflow'
import PaginationControls from './PaginationControls.vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import { useWorkspaceRead } from './workspaceRead'
import GrantTerm from './GrantTerm.vue'
import type { Term } from './workflowLabels'
import { deadlineFor, memberLabel, displayRatio, displayTime, grantStateText, permissionText, requestStateText } from './workflowLabels'

/**
 * 审批入口始终使用 REVIEW 范围。概览保留可直接处理的待审队列，
 * 侧栏与图例通过同一组状态参数进入明细。读取历史无需文件内容权限。
 */
type Status = keyof typeof labels
const labels = { PENDING: '待审申请', APPROVED: '已批准', REJECTED: '已驳回', WITHDRAWN: '已撤回', CLOSED: '已关闭' }
const emit = defineEmits<{ sessionExpired: [], decided: [] }>()
const props = defineProps<{
  accountId: string  // 当前审批人的账号编号，用于在页面阻止自审，服务端仍会复核
}>()
const route = useRoute()
const filter = computed(() => {
  const status = route.query.status
  if (status === 'PENDING' || status === 'APPROVED' || status === 'REJECTED' || status === 'WITHDRAWN' || status === 'CLOSED') return status
})
const status = computed(() => filter.value ?? 'PENDING')
const expanded = ref(false)
const pending = computed(() => status.value === 'PENDING')
const size = 20
const page = ref(1)
const actionLabels = { VIEW: '仅查看', DOWNLOAD: '仅补下载', VIEW_DOWNLOAD: '查看及下载' }
const emptyFilter = () => ({ q: '', action: '' as keyof typeof actionLabels | '', duration: '', sort: 'NEWEST' })
const draft = ref(emptyFilter())
const applied = ref(emptyFilter())
const openFilters = ref(false)
const filterText = computed(() => {
  const value = applied.value
  return [
    value.q && '“' + value.q + '”',
    value.action && actionLabels[value.action],
    value.duration && (pending.value ? '已等至少 ' + value.duration + ' 小时' : value.duration + ' 天内到期'),
    value.sort === 'OLDEST' && '最早提交优先',
  ].filter(Boolean).join(' · ')
})

/** 按提交的条件分页，折叠时只显示已生效的筛选。关键词和草稿仅留在当前页面，避免进入地址和浏览历史。 */
function toggleFilters() {
  if (!openFilters.value) draft.value = { ...applied.value }
  openFilters.value = !openFilters.value
  if (openFilters.value) void nextTick(() => document.getElementById('review-search')?.focus())
}
async function applyFilters(reset = false) {
  if (busy.value || loading.value) return
  applied.value = reset ? emptyFilter() : { ...draft.value, q: draft.value.q.trim() }
  draft.value = { ...applied.value }
  openFilters.value = false
  startReject('')
  message.value = ''
  receipt.value = undefined
  await load(1)
  if (active) document.getElementById('review-title')?.focus()
}
const approving = ref('')
const term = ref<Term>('default')
const custom = ref('')
const rejecting = ref('')
const reason = ref('')
const message = ref('')
const busy = ref(false)
const days = ref<number>()
const receipt = ref<AccessRequest>()
// 区分本次成功提交与他人已先处理的结果，后者只能展示回读到的结论。
const previouslyDecided = ref(false)

/** 同名申请可由已披露的成员号和申请号区分。读屏以可见动作开头，避免连读整段用途。 */
function reviewAction(action: string, item: AccessRequest) {
  return action + '，' + (item.fileName ?? '文件') + '，' + memberLabel(item.applicant) + '，申请 ' + item.id.slice(-8)
}

/** 取消不改变队列，回到该行的原操作。已处理的行消失后先读相邻标题，避免回车误批下一笔。 */
async function cancelDecision(id: string) {
  const target = (approving.value ? 'term-' : 'reject-') + id
  startReject('')
  await nextTick()
  document.getElementById(target)?.focus()
}
async function focusAfterDecision(index: number) {
  await nextTick()
  const items = queue.value?.items ?? []
  const adjacent = items[Math.min(index, items.length - 1)]
  document.getElementById(adjacent ? 'request-heading-' + adjacent.id : 'review-title')?.focus()
}
const expire = () => emit('sessionExpired')
const { data: queue, busy: loading, error: loadError, read: readQueue } = useWorkspaceRead<Page<AccessRequest>>(expire)
const { data: history, error: chartError, read: readHistory, clear: clearHistory } =
  useWorkspaceRead<WorkspaceSummary>(expire)

let active = true
onBeforeUnmount(() => { active = false })

/** 按状态、页码和页大小查询审批范围内的记录，与个人申请使用不同的可见范围。 */
function requestPage(state: Status, at: number, limit: number, signal: AbortSignal) {
  const params = new URLSearchParams({ scope: 'REVIEW', status: state, page: String(at), size: String(limit) })
  const value = applied.value
  if (value.q) params.set('q', value.q)
  if (value.action) params.set('action', value.action)
  if (value.sort === 'OLDEST') params.set('sort', value.sort)
  if (state === 'PENDING' && value.duration) params.set('waitingHours', value.duration)
  if (state === 'APPROVED' && value.duration) params.set('expiresWithinDays', value.duration)
  return api<Page<AccessRequest>>('/access-requests?' + params, { signal })
}

/** 统计取自同一快照。队列只展示当前页，任何一边失败均不能把另一边的分母改为零。 */
function loadDistribution() {
  return readHistory(signal => workspaceSummary('REVIEW', signal))
}
const distribution = computed(() => {
  if (filter.value || !history.value) return
  const { counts, total } = history.value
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
function refreshReminder() {
  if (route.name !== 'admin') return
  message.value = ''
  receipt.value = undefined
  startReject('')
  applied.value = emptyFilter()
  draft.value = emptyFilter()
  openFilters.value = false
  void refresh(1)
}
watch(filter, refreshReminder, { immediate: true })
defineExpose({ refreshReminder })

onMounted(() => {
  // 旧实例可缺少此能力，只展示服务器默认期限。分享期限属于另一项业务。
  void api<Capabilities>('/file-capabilities').then(result => {
    if (active) days.value = result.approvalDefaultDays
  }).catch(error => { if (active && error instanceof ApiError && error.status === 401) expire() })
})

/** 将驳回理由绑定到目标申请，切换到另一张或取消时清空上次输入。 */
function startReject(id: string) {
  approving.value = ''
  rejecting.value = id
  reason.value = ''
  if (id) void nextTick(() => document.getElementById('review-reason')?.focus())
}

/** 只有当前选中的这笔可以使用自定期限。切换申请后丢弃上笔的时间与风险确认。 */
function startApproval(id: string) {
  startReject('')
  approving.value = id
  term.value = 'default'
  custom.value = ''
  void nextTick(() => document.querySelector<HTMLSelectElement>('#approval-options select')?.focus())
}

/** 仅在返回 REQUEST_DECIDED 时回读同一笔决定。保留已提交的回执，即使刷新队列失败也可核对。 */
async function decide(item: AccessRequest, decision: 'APPROVE' | 'REJECT') {
  // 只对仍在待审队列且由他人提交的申请执行决定。驳回理由必须属于当前正在操作的申请。
  if (busy.value || loading.value || !pending.value || item.status !== 'PENDING' || item.applicant.id === props.accountId) return
  if (decision === 'REJECT' && (rejecting.value !== item.id || !reason.value.trim())) return
  let expiry: string | undefined
  if (decision === 'APPROVE') {
    if (item.downloadRestoresUntil && approving.value !== item.id) { startApproval(item.id); return }
    if (approving.value === item.id) {
      try { expiry = deadlineFor(term.value, custom.value) }
      catch (error) { message.value = error instanceof Error ? error.message : '请检查截止时间。'; return }
    }
  }
  const scopeAtSubmit = route.fullPath
  const index = queue.value?.items.findIndex(row => row.id === item.id) ?? -1
  if (index < 0) return
  busy.value = true
  message.value = ''
  receipt.value = undefined
  const path = '/access-requests/' + encodeURIComponent(item.id)
  try {
    let final: AccessRequest
    let already = false
    try {
      final = await submitJson<AccessRequest>(path + '/decisions',
        decision === 'APPROVE' ? { decision, expiresAt: expiry,
          confirmDownloadUntil: item.downloadRestoresUntil ?? undefined } : { decision, reason: reason.value.trim() })
    } catch (error) {
      if (!(error instanceof ApiError && error.code === 'REQUEST_DECIDED') || !active) throw error
      already = true
      final = await api<AccessRequest>(path)
    }
    if (!active || route.fullPath !== scopeAtSubmit) return
    // 包括已被其他人处理的冲突，重新获取实际可审数，不在前端自行减一。
    emit('decided')
    // 决定已提交时可能从侧栏进入历史。刷新当前列表，不把待审提示插入另一个状态的记录中。
    if (pending.value) {
      receipt.value = final
      previouslyDecided.value = already
    }
    startReject('')
    await refresh()
    if (active && route.fullPath === scopeAtSubmit) await focusAfterDecision(index)
  } catch (error) {
    if (!active || route.fullPath !== scopeAtSubmit) return
    if (error instanceof ApiError && error.status === 401) expire()
    else {
      if (error instanceof ApiError && error.status === 409) {
        startReject('')
        await refresh()
        if (active && route.fullPath === scopeAtSubmit) await focusAfterDecision(index)
      }
      message.value = errorMessage(error)
    }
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
    <p v-else-if="!pending">保留原申请和结束原因，已结束的申请无需批复。</p>
    <p v-else>核对申请用途、操作范围和授权期限后，逐笔处理文件访问申请。</p>
  </header>

  <section v-if="!filter" class="panel workflow-panel distribution" :class="{ expanded }" aria-label="申请状态分布">
    <button v-if="distribution" class="compact-summary" type="button" :aria-expanded="expanded"
      aria-controls="review-breakdown" @click="expanded = !expanded">
      <WorkspaceGlyph name="chevron-right" />申请分布
      <span>{{ number.format(distribution.rows[0].count) }} 份待审 · 共 {{ number.format(distribution.total) }} 份</span>
    </button>
    <div class="review-head" :class="{ 'full-heading': !!distribution }">
      <h2 id="distribution-title">申请状态分布</h2>
      <span v-if="distribution">共 {{ number.format(distribution.total) }} 份申请</span>
    </div>
    <div v-if="chartError" class="notice" role="alert">
      申请统计读取失败。{{ chartError }}
      <button class="secondary-button" @click="loadDistribution">重试统计</button>
    </div>
    <template v-else-if="distribution">
      <div v-if="distribution.total" class="distribution-bar" aria-hidden="true">
        <span v-for="row in distribution.rows" :key="row.key" :class="row.key" :style="{ flexGrow: row.count }"></span>
      </div>
      <div id="review-breakdown" class="distribution-links">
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
      <h2 id="review-title" tabindex="-1">{{ !filter ? '待审申请' : pending ? '待处理队列' : '审批记录' }}</h2>
      <span v-if="queue" class="queue-count" role="status">{{ filterText ? '匹配 ' : '共 ' }}{{ number.format(queue.total) }} 份</span>
      <button type="button" class="secondary-button filter-trigger" :aria-expanded="openFilters" aria-controls="review-filters"
        :disabled="busy" @click="toggleFilters"><WorkspaceGlyph name="search" />{{ openFilters ? '收起筛选' : '筛选与排序' }}</button>
    </div>
    <form v-show="openFilters" id="review-filters" class="inline-form review-filters" aria-label="筛选审批申请" @submit.prevent="applyFilters()">
      <label class="keyword">查找申请
        <input id="review-search" v-model="draft.q" type="search" maxlength="180" placeholder="申请人、成员号、文件名或申请编号" />
      </label>
      <label>申请动作
        <select v-model="draft.action">
          <option value="">全部动作</option>
          <option v-for="(label, key) in actionLabels" :key="key" :value="key">{{ label }}</option>
        </select>
      </label>
      <label v-if="pending">等待时间
        <select v-model="draft.duration">
          <option value="">不限时长</option>
          <option v-for="hours in [24, 72, 168]" :key="hours" :value="String(hours)">至少 {{ hours }} 小时</option>
        </select>
      </label>
      <label v-else-if="status === 'APPROVED'">本笔授权到期
        <select v-model="draft.duration">
          <option value="">不限期限</option>
          <option v-for="count in [1, 3, 7]" :key="count" :value="String(count)">{{ count }} 天内到期</option>
        </select>
      </label>
      <label>提交顺序
        <select v-model="draft.sort">
          <option value="NEWEST">最近提交优先</option>
          <option value="OLDEST">最早提交优先</option>
        </select>
      </label>
      <div class="workflow-actions">
        <button type="submit" class="primary-button" :disabled="busy || loading">应用筛选</button>
        <button type="button" class="secondary-button" :disabled="busy || loading" @click="applyFilters(true)">重置</button>
      </div>
    </form>
    <p v-if="filterText && !openFilters" class="applied-filter">
      <span>当前筛选　{{ filterText }}</span>
      <button type="button" class="secondary-button" :disabled="busy || loading" @click="applyFilters(true)">清除筛选</button>
    </p>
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
          <div class="application" :id="'review-' + item.id">
            <h3 :id="'request-heading-' + item.id" tabindex="-1">{{ item.fileName ?? '文件' }}</h3>
            <p>{{ memberLabel(item.applicant) }}申请<strong>{{ permissionText(item.permissions) }}</strong>
              <time v-if="item.createdAt" :datetime="item.createdAt">{{ displayTime(item.createdAt) }}</time>
            </p>
            <details v-if="!pending && item.reason && item.reason.length > 100">
              <summary>申请理由 · {{ item.reason.slice(0, 50) }}…</summary>
              <p>{{ item.reason }}</p>
            </details>
            <!-- 批复前完整展示理由。仅历史记录允许折叠，无需展开即可看到整笔批复。 -->
            <p v-else>申请理由 · {{ item.reason }}</p>
            <small v-if="item.previewAvailable === false">仅可下载附件，仅查看时只能打开详情。</small>
            <p v-if="item.downloadRestoresUntil" class="notice">批准后可恢复下载，原下载授权至 {{ displayTime(item.downloadRestoresUntil) }}。须同时具备查看权。</p>
            <small v-if="item.coveredPermissions?.length">已有{{ permissionText(item.coveredPermissions) }}权限，只补未获得的动作。</small>
            <details><summary>核对申请编号与文件编号</summary>
              <p>申请编号 {{ item.id }}</p><p>文件编号 {{ item.fileId }}</p>
            </details>
          </div>
          <div v-if="item.status !== 'PENDING'" class="decision">
            <strong :class="item.status">{{ requestStateText(item.status) }}</strong>
            <p v-if="item.grantStatus">此项授权{{ grantStateText(item.grantStatus) }}</p>
            <p v-if="item.expiresAt">授权截止 {{ displayTime(item.expiresAt) }}</p>
            <p v-if="item.decisionReason">{{ item.status === 'REJECTED' ? '驳回理由' : '处理说明' }} · {{ item.decisionReason }}</p>
            <p v-if="item.decidedBy || item.decidedAt">
              <span v-if="item.decidedBy">审批人 {{ item.decidedBy.name }}</span>
              <time v-if="item.decidedAt" :datetime="item.decidedAt">{{ displayTime(item.decidedAt) }}</time>
            </p>
          </div>
          <p v-else-if="item.applicant.id === props.accountId">本人申请由其他管理员处理。</p>
          <div v-else-if="pending" class="workflow-actions" :class="{ 'reject-form': rejecting === item.id }">
            <div v-if="approving === item.id" id="approval-options" class="approval-options">
              <GrantTerm v-model:term="term" v-model:custom="custom" :days="days" :disabled="busy" />
              <div class="workflow-actions">
                <button class="primary-button" :disabled="busy || loading" @click="decide(item, 'APPROVE')">
                  {{ item.downloadRestoresUntil ? '确认批准并恢复下载' : '确认批准' }}
                </button>
                <button class="secondary-button" :disabled="busy" @click="cancelDecision(item.id)">取消</button>
              </div>
            </div>
            <template v-else-if="rejecting === item.id">
              <label>驳回理由<input id="review-reason" v-model="reason" maxlength="500" :disabled="busy" /></label>
              <button class="secondary-button" :disabled="busy || loading || !reason.trim()" @click="decide(item, 'REJECT')">确认驳回</button>
              <button class="secondary-button" :disabled="busy" @click="cancelDecision(item.id)">取消</button>
            </template>
            <template v-else>
              <span v-if="!days">按服务端默认期限授权</span>
              <button v-if="!item.downloadRestoresUntil" class="primary-button" :disabled="busy || loading"
                :aria-label="reviewAction(days ? '批准 ' + days + ' 天' : '批准', item)" @click="decide(item, 'APPROVE')">{{ days ? '批准 ' + days + ' 天' : '批准' }}</button>
              <button :class="item.downloadRestoresUntil ? 'primary-button' : 'secondary-button'" :disabled="busy || loading"
                :id="'term-' + item.id" :aria-label="reviewAction(item.downloadRestoresUntil ? '核对批准影响' : '其他期限', item)" @click="startApproval(item.id)">{{ item.downloadRestoresUntil ? '核对批准影响' : '其他期限' }}</button>
              <button class="secondary-button" :disabled="busy || loading" :id="'reject-' + item.id" :aria-label="reviewAction('驳回', item)" @click="startReject(item.id)">驳回</button>
            </template>
          </div>
        </li>
      </ul>
      <div v-else-if="filterText" class="empty-review">
        <WorkspaceGlyph name="search" />
        <strong>没有符合条件的申请。</strong>
        <p>调整或清除筛选条件，查看其他申请。</p>
      </div>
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
.queue-count { flex: 1; }
.review-head .filter-trigger { margin-left: auto; }
.review-panel .review-filters { display: grid; grid-template-columns: minmax(14rem, 2fr) repeat(3, minmax(8.5rem,1fr)) auto;
  padding-top: 14px; border-top: 1px solid var(--border); }
.review-filters label { min-width: 0; }
.applied-filter { display: flex; gap: 12px; align-items: center; justify-content: space-between; }
.applied-filter button { flex-shrink: 0; }
@media (max-width: 1220px) {
  .review-panel .review-filters { grid-template-columns: repeat(3, minmax(0,1fr)); }
  .review-filters .keyword { grid-column: 1 / -1; }
  .review-filters .workflow-actions { grid-column: 1 / -1; }
}
@media (max-width: 600px) {
  .review-panel .review-filters { grid-template-columns: repeat(2,minmax(0,1fr)); }
  .review-filters label:last-of-type { grid-column: 1 / -1; }
  .review-head .filter-trigger { padding-inline: 9px; }
}
.approval-options { display: grid; gap: 12px; min-width: 0; }
.review-list .workflow-actions { min-width: 0; flex-wrap: wrap; }
.review-head { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; }
.page-intro.review-head { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 0 12px; }
.page-intro.review-head p { grid-column: 1; }
.page-intro.review-head button { grid-row: 1 / 3; grid-column: 2; }
.review-head span, time, .review-list .workflow-actions span { color: var(--muted); font-size: .82rem; }
.review-list :is(span, strong) + time { margin-left: 10px; display: inline-block; }
.distribution, .review-panel { font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.PENDING { --state: var(--amber); }
.APPROVED { --state: var(--accent, var(--success)); }
.WITHDRAWN { --state: var(--muted); }
.CLOSED { --state: var(--link); }
.REJECTED { --state: var(--danger); }
.distribution-bar { display: flex; height: 12px; overflow: hidden; border-radius: 4px; }
.distribution-bar span { flex-basis: 0; background: var(--state); }
.distribution-links { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 172px), 1fr)); gap: 12px; }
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
button.compact-summary { display: none; }
@media (max-width: 1070px) {
  .distribution-links { grid-template-columns: repeat(2, minmax(0,1fr)); gap: 0; }
  .distribution-links small { min-width: 4rem; text-align: end; }
}
@media (max-width: 1030px) {
  .live-content .panel.distribution { gap: 8px; padding: 6px 16px; }
  .compact-summary span { color: var(--muted); font-size: .84rem; margin-left: auto; }
  button.compact-summary { display: flex; gap: 8px; align-items: center; min-height: 44px; border: 0; padding: 0; background: none;
    text-align: start; color: var(--text); cursor: pointer; font-weight: 570; }
  .compact-summary[aria-expanded=true] .workspace-glyph { transform: rotate(90deg); }
  .full-heading, .distribution:not(.expanded) :is(.distribution-bar,.distribution-links) { display: none; }
}
@media (max-width: 650px) {
  .distribution-links { grid-template-columns: minmax(0,1fr); }
  .page-intro.review-head button { grid-row: 1; }
  .page-intro.review-head p { grid-column: 1 / -1; }
  .review-list li { flex-direction: column; align-items: stretch; }
  .application, .decision, .reject-form { flex: auto; }
  .review-list summary { padding-block: 6px; }
}
</style>
