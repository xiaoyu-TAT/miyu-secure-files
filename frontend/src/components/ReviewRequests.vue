<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { api, ApiError, errorMessage, workspaceSummary } from '../api/workflow'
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
const deadlineError = ref('')
// 改选快捷期限后，自定日期输入框会被移除。只撤下这一项校验提示，接口返回的错误仍留在原申请旁。
watch([approving, term, custom], () => { deadlineError.value = '' })
const rejecting = ref('')
const reason = ref('')
const message = ref('')
// 长队列的错误留在出错申请旁。冲突后该行已消失时才回到队列提示，不能归到相邻申请上。
const problemFor = ref('')
// 审批请求和后续核对共享一次操作。若主管切换队列，取消本页等待，已经发出的决定仍可能在服务端生效。
const workingId = ref('')
const busy = computed(() => !!workingId.value)
let operation: AbortController | undefined
type Source = 'submitted' | 'previous' | 'checked'
// 仅保存当前账号尚待核对的申请编号。在工作台中切换筛选、状态或翻页，不能重新启用同一行的旧操作。
const unchecked = ref(new Map<string, Exclude<Source, 'submitted'>>())
const days = ref<number>()
const receipt = ref<AccessRequest>()
const receiptSource = ref<Source>('submitted')
const receiptNear = ref('')
// 原下载的截止时间可能与本次选定的查看期限相差不到一分钟。显示到秒，提交仍原样回传完整时间戳。
const deadlineFormat = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium',
})
function displayDeadline(value: string) {
  return deadlineFormat.format(new Date(value))
}
/** 仅申请下载时，待审期间查看权可能已到期。两项一起申请时仍按服务端给出的缺失动作处理。 */
function missingView(item: AccessRequest) {
  return item.permissions.length === 1 && item.permissions[0] === 'DOWNLOAD' && !item.coveredPermissions?.includes('VIEW')
}
function canApprove(item: AccessRequest) {
  return !!item.proposedPermissions?.length && !missingView(item)
}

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
  const request = operation
  const items = queue.value?.items ?? []
  const adjacent = items[Math.min(index, items.length - 1)]
  // 回执单独保留一份。长队列中在相邻标题前显示简短结果和跳转，读屏焦点仍落在不可操作的标题。
  receiptNear.value = receipt.value && index > 0 && items.length > 1 ? adjacent?.id ?? '' : ''
  await nextTick()
  if (!active || operation !== request) return
  const heading = document.getElementById(adjacent ? 'request-heading-' + adjacent.id : 'review-title')
  heading?.focus()
  if (receipt.value) {
    const notice = document.getElementById(receiptNear.value ? 'nearby-result' : 'decision-receipt')
    notice?.scrollIntoView({ block: 'nearest' })
  }
}
function openReceipt() {
  document.getElementById('decision-receipt')?.focus()
}
const expire = () => emit('sessionExpired')
const { data: queue, busy: loading, error: loadError, read: readQueue } = useWorkspaceRead<Page<AccessRequest>>(expire)
const rowProblem = computed(() => message.value && queue.value?.items.some(row => row.id === problemFor.value)
  ? problemFor.value : '')
const { data: history, error: chartError, read: readHistory, clear: clearHistory } =
  useWorkspaceRead<WorkspaceSummary>(expire)

let active = true
function stopWaiting() {
  operation?.abort()
  operation = undefined
  workingId.value = ''
}
onBeforeUnmount(() => { active = false; stopWaiting() })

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
  stopWaiting()
  if (route.name !== 'admin') return
  message.value = ''
  receipt.value = undefined
  startReject('')
  applied.value = emptyFilter()
  draft.value = emptyFilter()
  openFilters.value = false
  void refresh(1)
}
watch(() => props.accountId, () => { unchecked.value.clear(); refreshReminder() })
watch(() => route.fullPath, refreshReminder, { immediate: true })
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
  message.value = ''
  problemFor.value = ''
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

/** 核对历史和写入回执都要匹配原申请。不能只凭文件名、最近一条申请或当前操作者猜测结果。 */
function matchesRequest(item: AccessRequest, result: AccessRequest) {
  if (!result || result.id !== item.id || result.fileId !== item.fileId || result.applicant?.id !== item.applicant.id ||
      !Array.isArray(result.permissions) || result.permissions.length !== item.permissions.length ||
      !item.permissions.every(action => result.permissions.includes(action))) return false
  if (result.status === 'PENDING') return Array.isArray(result.proposedPermissions)
  if (!result.decidedAt || !Number.isFinite(Date.parse(result.decidedAt))) return false
  if (result.status === 'CLOSED' || result.status === 'WITHDRAWN') return true
  if (!result.decidedBy?.id || !Array.isArray(result.grantedPermissions)) return false
  if (result.status === 'REJECTED') return !!result.decisionReason?.trim() && !result.grantedPermissions.length
  return result.status === 'APPROVED' && !!result.aclId && !!result.expiresAt && Number.isFinite(Date.parse(result.expiresAt)) &&
    !!result.grantStatus && ['ACTIVE', 'REVOKED', 'EXPIRED'].includes(result.grantStatus) &&
    result.grantedPermissions.length > 0 && result.grantedPermissions.every(action => item.permissions.includes(action))
}

/** 期限和恢复下载确认只在当前这次点击时构建。核对结果时不再调用此入口，也不保留可重发的审批正文。 */
async function decide(item: AccessRequest, decision: 'APPROVE' | 'REJECT') {
  // 只对仍在待审队列且由他人提交的申请执行决定。驳回理由必须属于当前正在操作的申请。
  if (busy.value || loading.value || !pending.value || item.status !== 'PENDING' || item.applicant.id === props.accountId ||
      unchecked.value.has(item.id)) return
  if (decision === 'REJECT' && (rejecting.value !== item.id || !reason.value.trim())) return
  problemFor.value = item.id
  let expiry: string | undefined
  if (decision === 'APPROVE') {
    // 只确认这一行上刚展示过的动作。服务端若返回新范围，保留待审状态并要求再次点击。
    if (!canApprove(item)) { message.value = '请刷新队列，核对本次要开通的权限。'; return }
    if (item.downloadRestoresUntil && approving.value !== item.id) { startApproval(item.id); return }
    if (approving.value === item.id) {
      try { expiry = deadlineFor(term.value, custom.value) }
      catch (error) {
        deadlineError.value = term.value === 'custom' && !custom.value ? '请填写截止时间。'
          : error instanceof Error ? error.message : '请检查截止时间。'
        await nextTick()
        document.querySelector<HTMLInputElement>('#approval-options input')?.focus()
        return
      }
    }
  }
  return resolveDecision(item, decision === 'APPROVE'
    ? { decision, expiresAt: expiry, expectedGrantPermissions: item.proposedPermissions,
      confirmDownloadUntil: item.downloadRestoresUntil ?? undefined }
    : { decision, reason: reason.value.trim() })
}

type Decision = { decision: 'APPROVE', expiresAt?: string, expectedGrantPermissions: string[], confirmDownloadUntil?: string }
  | { decision: 'REJECT', reason: string }

/**
 * 写请求只有一个入口。断线、超时、服务异常或无效回执后，只读一次相同编号的申请详情。
 * 即使回读中的审批人碰巧是本人，也只能展示记录内容，不能据此声称本次请求已成功。
 */
async function resolveDecision(item: AccessRequest, input?: Decision) {
  if (busy.value || loading.value || !pending.value || (!input && !unchecked.value.has(item.id))) return
  const index = queue.value?.items.findIndex(row => row.id === item.id) ?? -1
  if (index < 0) return
  const current = operation = new AbortController()
  const signal = () => AbortSignal.any([current.signal, AbortSignal.timeout(15_000)])
  workingId.value = item.id
  message.value = ''
  receipt.value = undefined
  receiptNear.value = ''
  const path = '/access-requests/' + encodeURIComponent(item.id)
  try {
    let final: AccessRequest | undefined
    if (input) {
      // 等待中若切走，回到这一行仍需先核对。仅明确的业务拒绝能直接解除限制。
      unchecked.value.set(item.id, 'checked')
      try {
        const result = await api<AccessRequest>(path + '/decisions', {
          method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(input), signal: signal(),
        })
        if (matchesRequest(item, result) && result.decidedBy?.id === props.accountId &&
            (input.decision === 'REJECT' ? result.status === 'REJECTED' && result.decisionReason === input.reason
              : result.status === 'APPROVED' && result.grantedPermissions.length === input.expectedGrantPermissions.length &&
                input.expectedGrantPermissions.every(action => result.grantedPermissions.includes(action)))) final = result
      } catch (error) {
        if (current !== operation) return
        if (error instanceof ApiError && error.code === 'REQUEST_DECIDED') unchecked.value.set(item.id, 'previous')
        else if (error instanceof ApiError && error.status < 500 && error.status !== 408) {
          unchecked.value.delete(item.id)
          throw error
        }
      }
    }
    if (current !== operation) return
    const source = final ? 'submitted' : unchecked.value.get(item.id) ?? 'checked'
    startReject('')
    if (!final) {
      final = await api<AccessRequest>(path, { signal: signal() })
      if (current !== operation) return
      if (!matchesRequest(item, final) || (source === 'previous' && final.status === 'PENDING')) {
        throw new Error('暂时无法核对这笔申请。')
      }
    }
    unchecked.value.delete(item.id)
    if (final.status !== 'PENDING') {
      // 包括别人已处理、已撤回和已关闭的情况。队列刷新失败时仍能核对这张回执。
      emit('decided')
      receipt.value = final
      receiptSource.value = source
    }
    await refresh()
    if (current !== operation) return
    if (final.status === 'PENDING') {
      // 在服务端读到待审只代表核对时点的状态。用新列表的权限和顺序，绝不重用旧期限、确认或驳回理由。
      const actual = queue.value?.items.findIndex(row => row.id === item.id) ?? -1
      problemFor.value = item.id
      message.value = actual < 0 ? '当前列表未显示这笔申请，请核对审批记录。' : '核对时仍待审批。请按最新条件重新决定。'
      await focusAfterDecision(actual < 0 ? index : actual)
    } else await focusAfterDecision(index)
  } catch (error) {
    if (current !== operation) return
    if (error instanceof ApiError && error.status === 401) expire()
    else if (unchecked.value.has(item.id)) {
      // 网络错误不是业务结论。此行只提供只读核对，其余申请仍可单独处理。
      await focusAfterDecision(index)
    } else {
      if (error instanceof ApiError && error.status === 409) {
        startReject('')
        await refresh()
        if (current !== operation) return
        // 申请可能已换序，优先按原编号回到需要重审的行。仅在该行已离开本页时选择相邻标题。
        const actual = queue.value?.items.findIndex(row => row.id === item.id) ?? -1
        await focusAfterDecision(actual < 0 ? index : actual)
        if (current !== operation) return
      }
      problemFor.value = item.id
      if (error instanceof ApiError && error.code === 'GRANT_SCOPE_CHANGED') {
        message.value = '本次可开通的权限已变化。请重新核对后再批准。'
      } else if (error instanceof ApiError && error.code === 'DOWNLOAD_CONFIRMATION_REQUIRED') {
        message.value = '原下载授权已变化。请重新核对下载期限后再批准。'
      } else message.value = errorMessage(error)
    }
  } finally { if (current === operation) stopWaiting() }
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
    <p v-else>批准只开通缺少的权限，已有权限不续期。
      <RouterLink v-if="!filter" to="/admin?tab=file-reviews">处理分享与密级审批</RouterLink>
    </p>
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
      <label>申请权限
        <select v-model="draft.action">
          <option value="">全部权限</option>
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
    <!-- 即使批复已被别人抢先提交，也只按回读结果列出本笔新增和截止。已覆盖权限与独立分享不在此列。 -->
    <div v-if="receipt" id="decision-receipt" class="success-notice receipt" role="status" tabindex="-1">
      <strong>{{ receiptSource === 'previous' ? '这笔申请此前已处理。' : receiptSource === 'checked' ? '已核对申请记录。' : '' }}{{ requestStateText(receipt.status) }} · {{ receipt.fileName ?? '文件' }}</strong>
      <p>{{ memberLabel(receipt.applicant) }} · 申请{{ permissionText(receipt.permissions) }}</p>
      <strong v-if="receipt.grantedPermissions?.length">实际新增{{ permissionText(receipt.grantedPermissions) }}</strong>
      <p v-if="receipt.expiresAt">本笔授权截止 {{ displayDeadline(receipt.expiresAt) }}（上海时间）</p>
      <p v-if="receipt.grantStatus">核对时此项授权{{ grantStateText(receipt.grantStatus) }}</p>
      <p v-if="receiptSource !== 'submitted' && receipt.decidedBy">审批人 {{ memberLabel(receipt.decidedBy) }}</p>
      <p v-if="receipt.decisionReason">{{ receipt.status === 'REJECTED' ? '驳回理由' : '处理说明' }} · {{ receipt.decisionReason }}</p>
      <details><summary>核对处理结果</summary>
        <p>申请编号 {{ receipt.id }}</p>
        <p v-if="receiptSource === 'submitted' && receipt.decidedBy">审批人 {{ memberLabel(receipt.decidedBy) }}</p>
        <p v-if="receipt.decidedAt">决定时间 {{ displayTime(receipt.decidedAt) }}</p>
      </details>
    </div>
    <p v-if="message && !rowProblem" class="notice" role="alert">{{ message }}</p>
    <p v-if="loadError" class="notice" role="alert">{{ pending ? '队列' : '审批记录' }}读取失败。{{ loadError }}
      <button class="secondary-button" @click="refresh()">重试</button>
    </p>
    <p v-else-if="loading" role="status">正在读取{{ labels[status] }}{{ pending ? '' : '记录' }}…</p>
    <template v-else-if="queue">
      <ul v-if="queue.items.length" class="review-list">
        <li v-for="item in queue.items" :key="item.id">
          <div v-if="receipt && receiptNear === item.id" id="nearby-result" class="receipt-jump">
            <span>{{ receiptSource === 'submitted' ? '上一笔申请' : '上一笔记录' }}{{ requestStateText(receipt.status) }}<template v-if="receipt.grantedPermissions?.length"> · 新增{{ permissionText(receipt.grantedPermissions) }}</template></span>
            <button class="secondary-button" type="button" @click="openReceipt">查看回执</button>
          </div>
          <div class="application" :id="'review-' + item.id">
            <h3 :id="'request-heading-' + item.id" tabindex="-1">{{ item.fileName ?? '文件' }}</h3>
            <p class="applicant"><span>申请人 · {{ memberLabel(item.applicant) }}</span>
              <time v-if="item.createdAt" :datetime="item.createdAt">{{ displayTime(item.createdAt) }}</time>
            </p>
            <details v-if="!pending && item.reason && item.reason.length > 100">
              <summary>申请理由 · {{ item.reason.slice(0, 50) }}…</summary>
              <p>{{ item.reason }}</p>
            </details>
            <!-- 批复前完整展示理由。仅历史记录允许折叠，无需展开即可看到整笔批复。 -->
            <p v-else>申请理由 · {{ item.reason }}</p>
            <!-- 申请、其他直接授权和本次新增分别来自三个字段。历史记录不返回当时的其他授权，不能据空数组推断为“无”。 -->
            <div class="scope-summary" :id="'scope-' + item.id">
              <p>申请<strong>{{ permissionText(item.permissions) }}</strong></p>
              <!-- 结果尚未核对时，只保留原申请。旧队列的已有权限和拟开通动作可能已经失效。 -->
              <template v-if="item.status === 'PENDING' && !unchecked.has(item.id)">
                <p v-if="item.coveredPermissions?.length">已有<strong>{{ permissionText(item.coveredPermissions) }}</strong>{{ item.downloadRestoresUntil ? '授权，暂不可用' : '' }}</p>
                <p v-else-if="item.coveredPermissions">暂无直接授权</p>
                <p v-else>已有权限待核对</p>
                <p v-if="missingView(item)" class="unavailable">本笔只申请下载，尚未确认有效的查看权限。请在查看权限生效后刷新队列，或驳回申请。</p>
                <p v-else-if="item.proposedPermissions?.length" class="proposed">本次将开通<strong>{{ permissionText(item.proposedPermissions) }}</strong></p>
                <p v-else class="unavailable">暂无可开通的权限，请刷新核对。</p>
              </template>
            </div>
            <p class="scope-note" v-if="item.previewAvailable === false">此附件不能在线预览。仅有查看权限时只能看文件详情。</p>
            <p class="scope-note" v-if="item.status === 'PENDING' && !unchecked.has(item.id) && item.coveredPermissions?.includes('VIEW') && item.proposedPermissions?.includes('DOWNLOAD')">
              查看期限不变。两项权限都有效时才能下载。
            </p>
            <!-- 补查看可能使原下载授权重新可用。确认前常显原截止，并将说明关联到两个确认步骤。 -->
            <p v-if="item.downloadRestoresUntil && !unchecked.has(item.id)" :id="'restore-' + item.id" class="notice">
              批准后可恢复下载。原下载授权至 {{ displayDeadline(item.downloadRestoresUntil) }}（上海时间）。查看和下载权限必须同时有效，以先到期的为准。
            </p>
            <details class="request-ids"><summary>核对申请编号与文件编号</summary>
              <p>申请编号 {{ item.id }}</p><p>文件编号 {{ item.fileId }}</p>
            </details>
            <p v-if="rowProblem === item.id" class="notice" role="alert">{{ message }}</p>
          </div>
          <div v-if="item.status !== 'PENDING'" class="decision">
            <strong :class="item.status">{{ requestStateText(item.status) }}</strong>
            <p v-if="item.grantedPermissions?.length">实际新增{{ permissionText(item.grantedPermissions) }}</p>
            <p v-if="item.grantStatus">此项授权{{ grantStateText(item.grantStatus) }}</p>
            <p v-if="item.expiresAt">本笔授权截止 {{ displayDeadline(item.expiresAt) }}（上海时间）</p>
            <p v-if="item.decisionReason">{{ item.status === 'REJECTED' ? '驳回理由' : '处理说明' }} · {{ item.decisionReason }}</p>
            <p v-if="item.decidedBy || item.decidedAt">
              <span v-if="item.decidedBy">审批人 {{ item.decidedBy.name }}</span>
              <time v-if="item.decidedAt" :datetime="item.decidedAt">{{ displayTime(item.decidedAt) }}</time>
            </p>
          </div>
          <p v-else-if="item.applicant.id === props.accountId">本人申请由其他管理员处理。</p>
          <div v-else-if="pending && unchecked.has(item.id)" class="review-recheck">
            <p v-if="workingId === item.id" role="status">正在确认审批结果…</p>
            <template v-else>
              <p class="notice" role="alert">未能确认审批结果。请核对这笔申请，核对时不会重复提交。</p>
              <button class="secondary-button" type="button" :disabled="busy || loading"
                :aria-label="reviewAction('核对审批结果', item)" @click="resolveDecision(item)">核对审批结果</button>
            </template>
          </div>
          <div v-else-if="pending" class="workflow-actions review-actions" :class="{ 'reject-form': rejecting === item.id }">
            <div v-if="approving === item.id" id="approval-options" class="approval-options">
              <GrantTerm v-model:term="term" v-model:custom="custom" :days="days" :disabled="busy" />
              <p v-if="deadlineError" class="notice" role="alert">{{ deadlineError }}</p>
              <div class="workflow-actions">
                <button class="primary-button" :disabled="busy || loading || !canApprove(item)"
                  :aria-describedby="'scope-' + item.id + (item.downloadRestoresUntil ? ' restore-' + item.id : '')" @click="decide(item, 'APPROVE')">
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
              <button v-if="!item.downloadRestoresUntil" class="primary-button" :disabled="busy || loading || !canApprove(item)"
                :aria-describedby="'scope-' + item.id" :aria-label="reviewAction(days ? '批准 ' + days + ' 天' : '批准', item)" @click="decide(item, 'APPROVE')">{{ days ? '批准 ' + days + ' 天' : '批准' }}</button>
              <button :class="item.downloadRestoresUntil ? 'primary-button' : 'secondary-button'" :disabled="busy || loading || !canApprove(item)"
                :id="'term-' + item.id" :aria-describedby="'scope-' + item.id + (item.downloadRestoresUntil ? ' restore-' + item.id : '')"
                :aria-label="reviewAction(item.downloadRestoresUntil ? '核对批准影响' : '其他期限', item)" @click="startApproval(item.id)">{{ item.downloadRestoresUntil ? '核对批准影响' : '其他期限' }}</button>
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
.queue-count { flex: 1 0 max-content; }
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
/* 最窄设备上“至少 168 小时”等选项加上箭头会超过半行。排序和期限各占整行。 */
@media (max-width: 360px) {
  .review-panel .review-filters { grid-template-columns: minmax(0,1fr); }
}
.approval-options { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; min-width: 0; }
.review-list .workflow-actions { min-width: 0; flex-wrap: wrap; }
.review-head { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; }
.page-intro.review-head { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 0 12px; }
.page-intro.review-head p { grid-column: 1; }
/* 提示后的入口要能单独点击。窄屏整句换行，避免把链接拆成两截。 */
.page-intro.review-head p a {
  display: inline-flex; align-items: center; min-height: 32px; color: var(--link);
  text-decoration: underline; text-underline-offset: 3px; max-width: 100%;
}
@media (max-width: 730px) {
  .page-intro.review-head p a { min-height: 44px; }
}
.page-intro.review-head button { grid-row: 1 / 3; grid-column: 2; }
.review-head span, time, .review-list .workflow-actions span { color: var(--muted); font-size: .82rem; }
.applicant { display: flex; align-items: baseline; gap: 0 12px; flex-wrap: wrap; }
.decision time { display: inline-block; }
.decision span + time { margin-left: 10px; }
.receipt { display: grid; gap: 4px; }
.review-recheck { display: grid; gap: 8px; flex: 1 1 16rem; justify-items: start; }
.receipt-jump { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 6px;
  flex-basis: 100%; border-left: 3px solid var(--accent); padding: 8px 12px; background: var(--raised); border-radius: 6px; }
.receipt, .receipt-jump { scroll-margin-block: 16px; }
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
.application { flex: 1 1 22rem; min-width: 0; }
.application strong { color: var(--text); margin-left: 4px; font-weight: 550; }
.scope-summary { display: flex; align-items: baseline; flex-wrap: wrap; gap: 3px 18px; margin-block: 8px 4px; }
.scope-summary .proposed, .proposed strong { color: var(--accent); }
.scope-summary .unavailable { color: var(--amber); }
.scope-note { font-size: .82rem; }
.application .notice { margin-top: 8px; }
.review-panel summary { width: fit-content; color: var(--link); font-size: .82rem; padding-block: 6px; cursor: pointer; }
.application details { font-size: .82rem; }
.request-ids p, .receipt details p:first-of-type { user-select: all; }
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
/* 主管可以直接从图例进入历史队列。矮桌面压缩统计区留白，保留直达各状态的链接和点击高度。 */
@media (min-width: 1031px) and (max-height: 760px) {
  .live-content .panel.distribution { gap: 6px; padding: 10px 16px 6px; }
  .distribution-bar { height: 6px; }
  .distribution-links { grid-template-columns: repeat(auto-fit, minmax(min(100%, 166px), 1fr)); gap: 4px; }
  .distribution-links a { padding-inline: 4px; gap: 5px; }
  .distribution-links small { min-width: 0; }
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
  .application, .decision, .reject-form, .receipt-jump, .review-recheck { flex: auto; }
  .receipt-jump, .review-recheck { margin-block: 6px 12px; }
  .receipt-jump button, .review-recheck button { min-height: 44px; }
  .review-list li { gap: 4px; }
  .review-panel summary { min-height: 44px; padding-block: 11px; }
  .review-list .review-actions { gap: 8px; }
  .review-actions > button { padding-inline: 10px; }
  .approval-options { flex: 1; }
  .scope-summary { gap: 3px 14px; }
  .scope-summary .proposed { flex-basis: 100%; }
}
@media (max-width: 360px) {
  .review-panel .review-head { gap: 6px; }
  .filter-trigger .workspace-glyph { display: none; }
}
</style>
