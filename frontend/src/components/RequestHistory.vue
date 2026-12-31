<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { api, requestStates, type AccessRequest, type Page } from '../api/workflow'
import PaginationControls from './PaginationControls.vue'
import RequestProgress from './RequestProgress.vue'
import WorkspaceDistribution from './WorkspaceDistribution.vue'
import { useWorkspaceRead } from './workspaceRead'
import { displayTime, grantStateText, permissionText, requestStateText } from './workflowLabels'

/**
 * 本人已提交的申请及单笔进度。未提交的交接有独立入口和分页，不能混入历史总数。
 * 只把筛选、页码和焦点信息传给工作台，理由、批复及撤回确认只在当前页面存留。
 */
const props = defineProps<{
  accountId: string
  canRequestAccess: boolean
  requestId: string
  initialExpanded: boolean
  initialStatus: string
  initialPage: number
}>()
const emit = defineEmits<{
  sessionExpired: []
  position: [page: number, status: string]
  toggle: [open: boolean]
  remember: [event: MouseEvent]
  ready: []
  open: [id: string]
  close: []
  lookup: []
}>()
const sessionExpired = () => emit('sessionExpired')
const status = ref(props.initialStatus)
let page = props.initialPage
const size = 20
let active = true
onBeforeUnmount(() => { active = false })
const { data: requests, busy: requestsBusy, error: requestsError, read: readRequests } = useWorkspaceRead<Page<AccessRequest>>(sessionExpired)
const { data: record, busy: recordBusy, error: recordError, read: readRecord, clear: clearRecord } = useWorkspaceRead<AccessRequest>(sessionExpired)
const summary = ref<InstanceType<typeof WorkspaceDistribution>>()

/** 返回文件详情的上一页时，要等列表和展开的单笔都稳定后再恢复焦点。 */
function ready() {
  if (active && !requestsBusy.value && !recordBusy.value) emit('ready')
}

// useWorkspaceRead 分别防止列表和单笔内部的旧响应覆盖新响应。两个独立查询间也要记下发起顺序，
// 例如单笔先查出待审，翻页回来时列表可能已经读到批准、过期或撤销。
let readOrder = 0
let listOrder = 0
let recordOrder = 0

/**
 * 两个接口都返回本人申请的完整信息。只同步当前页同一文件的同一笔，不向分页拼入深链接记录。
 * 发起较早的请求可能迟到，不能按响应到达顺序回写。审批结论和本笔授权终止后不会退回
 * 待审批或有效；若并行查询跨过了状态变化，保留已确认的结果，其余字段采用后发的查询。
 */
function mergeRecord() {
  const current = record.value
  const list = requests.value
  if (!current || !list || current.id !== props.requestId) return
  const row = list.items.find(item => item.id === current.id)
  if (!row || row.fileId !== current.fileId) return
  const ended = (item: AccessRequest) => item.grantStatus === 'REVOKED' || item.grantStatus === 'EXPIRED'
  let preferList = listOrder > recordOrder
  if ((row.status === 'PENDING') !== (current.status === 'PENDING')) preferList = row.status !== 'PENDING'
  else if (ended(row) !== ended(current)) preferList = ended(row)
  if (preferList) {
    record.value = row
    return
  }
  if (status.value && current.status !== status.value) return
  requests.value = { ...list, items: list.items.map(row => row.id === current.id ? current : row) }
}

/** 本人记录由服务端按状态分页。末页在审批或撤回后可能消失，按该次总量回到最后有效页。 */
async function findRequests(target = page) {
  const order = ++readOrder
  page = target
  emit('position', page, status.value)
  const params = new URLSearchParams({ scope: 'MINE', size: String(size) })
  if (status.value) params.set('status', status.value)
  const result = await readRequests(async signal => {
    const fetchPage = (n: number) => api<Page<AccessRequest>>('/access-requests?' + params + '&page=' + n, { signal })
    const list = await fetchPage(target)
    const last = Math.max(1, Math.ceil(list.total / size))
    const current = list.page > last ? await fetchPage(last) : list
    if (current.items.some(row => row.applicant?.id !== props.accountId)) throw new Error('请重新核对当前账号。')
    return current
  })
  if (result) {
    listOrder = order
    page = result.page
    emit('position', page, status.value)
    mergeRecord()
  }
  ready()
}

/** 有审批权限的员工也可能收到他人申请的深链接。此处只接纳本人且与路由编号吻合的一笔。 */
async function findRecord(includeList = false) {
  const id = props.requestId
  if (!id) return clearRecord()
  const order = ++readOrder
  const current = await readRecord(async signal => {
    const row = await api<AccessRequest>('/access-requests/' + encodeURIComponent(id), { signal })
    if (row.applicant?.id !== props.accountId || row.id !== id) throw new Error('这笔申请不可用。')
    return row
  })
  if (!active || id !== props.requestId || (!current && !recordError.value)) return
  if (current) recordOrder = order
  // 刷新时若状态已不再匹配，按原条件重算列表和分页。撤回结果不明确时也重新核对记录。
  if (includeList || (current && status.value && current.status !== status.value)) await findRequests()
  else mergeRecord()
  ready()
}

/** 已经展开同一笔时，路由不会变化，主动重查后仍由工作台将焦点移到进度标题。 */
function openRecord(id: string) {
  if (id === props.requestId && !recordBusy.value) void findRecord()
  emit('open', id)
}

/** 切换筛选关闭单笔进度。图例、下拉框与空结果中的重置按钮都复用相同的分页规则。 */
function filterRequests(value: string) {
  status.value = value
  if (props.requestId) emit('close')
  void findRequests(1)
  void nextTick(() => document.getElementById('mine-title')?.focus())
}

/** 从交接首次提交后定位最新一页。普通提醒重开当前地址时保留原有条件和页码。 */
function refresh(submitted = false) {
  if (submitted) {
    status.value = ''
    void findRequests(1)
  } else if (props.requestId) void findRecord(true)
  else {
    void findRequests()
    void summary.value?.refresh()
  }
}
defineExpose({ refresh })
watch(() => props.requestId, () => { void findRecord() }, { immediate: true })
onMounted(() => { void findRequests() })

/** 无障碍名称以可见动作开头。同名文件追加申请编号末段，完整编号仍在详情中可核对。 */
function requestLabel(action: string, item: AccessRequest) {
  return action + '，' + (item.fileName ?? '文件申请') + '，申请 ' + item.id.slice(-8)
}
</script>

<template>
  <section class="requests-workspace" aria-label="我的申请">
    <WorkspaceDistribution v-if="!requestId" ref="summary" mode="requests" class="panel submission-overview"
      :selected="status" :initial-expanded="initialExpanded" @toggle="emit('toggle', $event)" @select="filterRequests" @session-expired="sessionExpired" />
    <div class="panel workflow-panel">
      <div class="history-heading">
        <h2 id="mine-title" tabindex="-1">申请记录</h2>
        <select class="status-filter" :value="status" aria-label="按申请状态筛选"
          @change="filterRequests(($event.target as HTMLSelectElement).value)">
          <option value="">全部状态</option>
          <option v-for="state in requestStates" :key="state" :value="state">{{ requestStateText(state) }}</option>
        </select>
      </div>
      <RequestProgress v-if="requestId" :key="requestId" :request-id="requestId" :record="record"
        :can-request-access="canRequestAccess" :busy="recordBusy" :error="recordError"
        @close="emit('close')" @refresh="findRecord" @remember="emit('remember', $event)" @session-expired="sessionExpired" />
      <p v-if="requestsBusy" role="status">正在读取申请…</p>
      <div v-else-if="requestsError">
        <p class="notice" role="alert">无法读取申请列表。{{ requestsError }}</p>
        <button class="secondary-button" @click="findRequests()">重试申请列表</button>
      </div>
      <template v-else-if="requests">
        <ul v-if="requests.items.length" class="workflow-list request-list">
          <li v-for="item in requests.items" :key="item.id">
            <div :id="'progress-label-' + item.id">
              <strong>{{ item.fileName ?? '文件申请 ' + item.id.slice(-8) }}</strong>
              <small>申请{{ permissionText(item.permissions) }}<template v-if="item.grantedPermissions?.length"> · 实际新增{{ permissionText(item.grantedPermissions) }}</template></small>
              <small v-if="item.createdAt"><time :datetime="item.createdAt">{{ displayTime(item.createdAt) }}</time> 提交</small>
            </div>
            <div class="request-state">
              <span :data-status="item.status">{{ requestStateText(item.status) }}</span>
              <small v-if="item.status === 'CLOSED' || item.status === 'WITHDRAWN'">{{ item.decisionReason }}</small>
              <small v-if="item.grantStatus">此项授权{{ grantStateText(item.grantStatus) }}<template
                v-if="item.expiresAt && item.grantStatus === 'ACTIVE'">至 <time :datetime="item.expiresAt">{{ displayTime(item.expiresAt) }}</time></template></small>
            </div>
            <div class="workflow-actions">
              <RouterLink v-if="item.status === 'APPROVED' && item.grantStatus === 'ACTIVE'" class="primary-button"
                :aria-label="requestLabel('打开文件', item)" :id="'approved-file-' + item.id"
                :to="{ name: 'file', params: { fileId: item.fileId } }" @click="emit('remember', $event)">打开文件</RouterLink>
              <RouterLink v-else-if="item.grantStatus === 'EXPIRED' || item.grantStatus === 'REVOKED'" class="secondary-button"
                :aria-label="requestLabel('核对当前权限', item)" :id="'approved-file-' + item.id"
                :to="{ name: 'file', params: { fileId: item.fileId } }" @click="emit('remember', $event)">核对当前权限</RouterLink>
              <button class="secondary-button" :id="'progress-' + item.id" :aria-label="requestLabel('查看进度', item)" @click="openRecord(item.id)">查看进度</button>
            </div>
          </li>
        </ul>
        <p v-else-if="status">没有{{ requestStateText(status) }}的申请。<button class="secondary-button" @click="filterRequests('')">查看全部申请</button></p>
        <div v-else class="workflow-actions">
          <p>暂无申请。</p>
          <button v-if="!requestId" class="secondary-button" @click="emit('lookup')">通过编号或链接打开文件</button>
        </div>
        <PaginationControls v-if="requests.total" :page="requests.page" :size="requests.size" :total="requests.total" :busy="requestsBusy" @change="findRequests" />
      </template>
    </div>
  </section>
</template>

<style scoped>
.requests-workspace { display: grid; grid-template-columns: minmax(0, 1fr); gap: 20px; }
.submission-overview { padding: 16px 24px; }
@media (min-width: 1031px) and (min-height: 761px) {
  .submission-overview:has([role="status"]) { min-height: 204px; }
}
.history-heading { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.workflow-panel .status-filter { width: auto; min-width: 8rem; }
.request-list li { display: grid; grid-template-columns: minmax(0,1fr) minmax(12rem, 27%) 14rem; gap: 12px; }
.request-list li > div { min-width: 0; overflow-wrap: anywhere; }
.request-list strong { font-weight: 550; }
.request-list small { margin-top: 4px; display: block; }
.request-list .workflow-actions { justify-content: end; }
.request-list .workflow-actions a { text-decoration: none; }
.request-list .workflow-actions a.primary-button { color: #0d2b24; }
[data-status="APPROVED"] { color: var(--accent); }
[data-status="PENDING"] { color: var(--amber); }
[data-status="REJECTED"] { color: var(--danger); }
@media (max-width: 1030px), (max-height: 760px) {
  .submission-overview { padding: 4px 16px; }
}
@media (max-width: 930px) {
  .request-list li { grid-template-columns: minmax(0, 1fr) auto; }
  .request-list li > div:first-child { grid-column: 1 / -1; }
}
@media (max-width: 730px) {
  /* 手机先读完整的状态和期限，再操作。按钮不与时间争夺同一行的宽度。 */
  .requests-workspace { gap: 16px; }
  .request-list li { grid-template-columns: minmax(0,1fr); gap: 8px; padding-block: 16px; }
  .request-list .workflow-actions { justify-content: start; }
  .request-state { display: flex; flex-wrap: wrap; column-gap: 12px; align-items: baseline; }
  .request-state small { margin: 0; }
  .request-state small:has(time) { flex-basis: 100%; margin-top: 2px; }
  .request-state time { display: inline-block; }
}
</style>
