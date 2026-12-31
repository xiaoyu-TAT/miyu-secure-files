<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { api, ApiError, errorMessage, isBusinessId, revokeShare } from '../api/workflow'
import type { Page, Share, ShareStatus, User } from '../api/workflow'
import ReceivedInvitations from './ReceivedInvitations.vue'
import MyFileReviews from './MyFileReviews.vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import MemberAccessSummary from './MemberAccessSummary.vue'
import { displayTime, memberLabel } from './workflowLabels'

/** 分享工作台按登录账号与当前地址挂载。三个入口分别读取本人发出的分享、可领取的邀请和申请记录。 */
defineProps<{ accountId: string }>()
const emit = defineEmits<{ sessionExpired: []; noticesChanged: [] }>()
const route = useRoute()
const tab = route.query.tab === 'received' || route.query.tab === 'reviews' ? route.query.tab : 'sent'
const tabs = [
  { id: 'sent', title: '我发出的分享', to: '/shares' },
  { id: 'received', title: '收到的邀请', to: '/shares?tab=received' },
  { id: 'reviews', title: '申请记录', to: '/shares?tab=reviews' },
]
// 以下只处理本人发出的邀请。列表按服务端观察时点筛选，撤销前再取详情，避免用旧状态确认收件人。
const receivedPage = ref<InstanceType<typeof ReceivedInvitations>>()
const reviewPage = ref<InstanceType<typeof MyFileReviews>>()

/** 已在目标页时，工作台提醒不会产生新路由。通知当前列表刷新，凭证页和撤回确认不受影响。 */
function refreshReminder() {
  receivedPage.value?.refreshReminder()
  reviewPage.value?.refreshReminder()
}
defineExpose({ refreshReminder })

const list = ref<Page<Share>>()
const filter = ref<ShareStatus | ''>('')
const selected = ref<Share>()
const inspected = ref<User>()
const names = ref<Record<string, string>>({})
const page = ref(1)
const busy = ref(false)
const error = ref('')
const status = ref('')
const heading = ref<HTMLHeadingElement>()
const listTitle = ref<HTMLHeadingElement>()
const alert = ref<HTMLElement>()
// 二次确认期间保留原操作对象，防止切换详情后误撤销另一条分享。
const pending = ref<{
  shareId: string;     // 等待确认的分享记录编号
  inviteeId?: string   // 若指定，操作范围缩小到这位受邀人
}>()
const request = new AbortController()
const size = 20
const stateLabels: Record<ShareStatus, string> = {
  ACTIVE: '有效', EXPIRED: '已到期', REVOKED: '已撤销', EXHAUSTED: '领取次数已用尽', UNAVAILABLE: '当前不可用',
}
const activeRecipients = computed(() => selected.value?.invitations.filter(invitee => !invitee.revokedAt).length ?? 0)
const canRevoke = computed(() => selected.value && !['REVOKED', 'EXPIRED'].includes(selected.value.status))
// 只在目录更新时重算一次重名项，避免每个收件人和折叠详情分别遍历整份目录。
const ambiguous = computed(() => {
  const seen = new Set<string>()
  const duplicate = new Set<string>()
  for (const name of Object.values(names.value)) {
    if (seen.has(name)) duplicate.add(name)
    seen.add(name)
  }
  return duplicate
})
function needsId(id: string) {
  return !names.value[id] || ambiguous.value.has(names.value[id])
}

/** 目录只提供部分成员。摘要可用短号帮助区分，确认撤销和技术详情始终保留完整编号。 */
function recipient(id: string, compact = false) {
  const name = names.value[id]
  const reference = compact ? '尾号 ' + id.slice(-8) : id
  if (!name) return '成员 ' + reference
  return needsId(id) ? name + '（' + reference + '）' : name
}

/** 摘取前两位受邀人和撤销状态形成列表摘要，人数较多时补充总人数。 */
function audience(share: Share) {
  const names = share.invitations.slice(0, 2).map(invitee =>
    recipient(invitee.inviteeId, true) + (invitee.revokedAt ? '（邀请已撤销）' : ''))
  return names.join('、') + (share.invitations.length > 2 ? '等 ' + share.invitations.length + ' 人' : '')
}
// 只展开摘要中无法按姓名和成员号区分的人员，不额外查询目录或其他分享人的邀请。
function identifiers(share: Share) {
  return share.invitations.slice(0, 2).filter(item => needsId(item.inviteeId))
}

/** 同时只处理一次管理操作。页面已卸载则忽略请求取消，其他失败将焦点移到提示处。 */
async function run(task: () => Promise<void>) {
  if (busy.value) return
  error.value = ''
  status.value = ''
  busy.value = true
  try { await task() }
  catch (failure) {
    if (request.signal.aborted) return
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    else {
      error.value = errorMessage(failure)
      await nextTick()
      alert.value?.focus()
    }
  } finally { busy.value = false }
}

/** 全部状态省略 status。仅在撤销或到期使末页消失时补读最后有效页，不为各状态重复拉取列表。 */
async function load(next = page.value) {
  page.value = next
  list.value = undefined
  const query = filter.value ? '&status=' + filter.value : ''
  const fetchPage = (at: number) => api<Page<Share>>(`/shares?size=${size}&page=${at}${query}`, { signal: request.signal })
  const result = await fetchPage(next)
  const last = Math.max(1, Math.ceil(result.total / size))
  list.value = next > last ? await fetchPage(last) : result
  page.value = list.value.page
}

onMounted(() => {
  // 收件人只须看到发件人资料。打开邀请或审批进度时不查询整份目录及发出的其他邀请。
  if (tab !== 'sent') return
  const managementId = route.query.manage
  void run(async () => {
    await load()
    // 从已批申请跳转时按该笔分享编号取详情，避免凭文件名误选。地址只用于定位，服务端仍查发起人。
    if (isBusinessId(managementId) && !request.signal.aborted) await inspectRecord(managementId)
  })
  // 姓名仅作补充，目录故障不阻塞查看已有邀请；退出时取消旧会话的两个请求。
  void api<User[]>('/directory/users', { signal: request.signal }).then(members => {
    names.value = Object.fromEntries(members.map(member => [member.id, memberLabel(member)]))
  }).catch(failure => {
    if (!request.signal.aborted && failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
  })
})
onBeforeUnmount(() => request.abort())

/** 清空当前详情及其待确认的撤销对象，避免切换记录时误用上一条的确认按钮。 */
function dismiss() {
  inspected.value = undefined
  pending.value = undefined
  selected.value = undefined
}

/** 详情在列表前方打开。返回不重查列表，恢复原按钮；若撤销后该行已不符合筛选，回到记录标题。 */
async function backToList() {
  const id = selected.value?.id
  dismiss()
  await nextTick()
  const trigger = document.getElementById('manage-' + id) ?? listTitle.value
  trigger?.focus()
}

/** 读取的目标必须与点击的记录相同。未核实的响应不能进入撤销确认。 */
async function verifiedShare(id: string, fileId?: string) {
  if (!isBusinessId(id)) throw new Error('无法定位这条分享，请刷新记录。')
  const fresh = await api<Share>('/shares/' + id, { signal: request.signal })
  if (fresh?.id !== id || !isBusinessId(fresh.fileId) || (fileId && fresh.fileId !== fileId)
    || !Object.hasOwn(stateLabels, fresh.status) || !Array.isArray(fresh.invitations)
    || fresh.invitations.some(item => !item || !isBusinessId(item.inviteeId))) {
    throw new Error('未能核对这条分享，请刷新记录后再试。')
  }
  return fresh
}

/** 列表与申请记录共用同一个详情入口。详情会重新计算到期、权限变化等状态，同步更新对应列表行。 */
async function inspectRecord(id: string, fileId?: string) {
  dismiss()
  const fresh = await verifiedShare(id, fileId)
  if (filter.value && filter.value !== fresh.status) await load()
  else if (list.value) list.value.items = list.value.items.map(item => item.id === fresh.id ? fresh : item)
  selected.value = fresh
  await nextTick()
  heading.value?.focus()
}

function detail(share: Share) {
  if (selected.value?.id === share.id) return backToList()
  return run(() => inspectRecord(share.id, share.fileId))
}

/** 换页时关闭旧详情，完成读取后把键盘焦点移回记录列表。 */
function turn(next: number) {
  return run(async () => {
    dismiss()
    await load(next)
    await nextTick()
    listTitle.value?.focus()
  })
}

/** 更换服务端状态条件，清除上一项选择并回到第一页。 */
function applyFilter(value: ShareStatus | '') {
  return run(async () => {
    dismiss()
    filter.value = value
    await load(1)
  })
}

/** 核对二次确认仍指向正在查看的分享，再按邀请或整条分享提交撤销，随后重读列表和详情。 */
function confirmRevocation() {
  const target = pending.value
  if (!target || target.shareId !== selected.value?.id || !canRevoke.value) return
  const { shareId, inviteeId } = target
  const fileId = selected.value.fileId
  return run(async () => {
    try {
      await revokeShare(shareId, inviteeId, AbortSignal.any([request.signal, AbortSignal.timeout(15_000)]))
    } catch (cause) {
      if (cause instanceof ApiError && cause.status < 500 && cause.status !== 408 && cause.code !== 'HTTP_ERROR') throw cause
      // 传输中断时邀请可能已经失效。丢弃旧确认，仅允许刷新管理记录再核对。
      dismiss()
      list.value = undefined
      throw new Error('撤销结果尚未确认，请重新读取分享，核对最新邀请状态。')
    }
    if (request.signal.aborted) return
    // 撤销成功后丢弃旧操作，回读失败仍保留服务端已确认的回执。重试只读取，不重放撤销。
    dismiss()
    emit('noticesChanged')
    status.value = inviteeId ? '已撤销' + recipient(inviteeId) + '的邀请。' : '整条分享已撤销。'
    await load()
    selected.value = await verifiedShare(shareId, fileId)
    await nextTick()
    heading.value?.focus()
  })
}
</script>

<template>
  <header class="page-intro share-heading">
    <h1>我的分享</h1>
    <button v-if="tab === 'sent'" class="secondary-button" :disabled="busy" @click="turn(page)"><WorkspaceGlyph name="refresh" />刷新记录</button>
    <nav class="share-tabs" aria-label="分享工作台">
      <RouterLink v-for="item in tabs" :key="item.id" :to="item.to" custom v-slot="{ href, navigate }">
        <a :href="href" :aria-current="tab === item.id ? 'page' : undefined" @click="navigate">{{ item.title }}</a>
      </RouterLink>
    </nav>
  </header>
  <ReceivedInvitations ref="receivedPage" v-if="tab === 'received'" @session-expired="emit('sessionExpired')" @notices-changed="emit('noticesChanged')" />
  <MyFileReviews ref="reviewPage" v-else-if="tab === 'reviews'" :account-id="accountId" :recent="route.query.results === 'recent'" @session-expired="emit('sessionExpired')"
    @notices-changed="emit('noticesChanged')" />
  <template v-else>
  <p v-if="error" ref="alert" tabindex="-1" class="notice" role="alert">{{ error }}
    <button class="secondary-button" :disabled="busy" @click="turn(page)">重新读取分享</button>
  </p>
  <p v-if="status" class="success-notice" role="status">{{ status }}</p>

  <section v-if="selected" class="panel workflow-panel share-detail" aria-labelledby="share-detail-title">
    <div class="share-heading">
      <h2 id="share-detail-title" ref="heading" tabindex="-1">{{ selected.fileName }}</h2>
      <button class="secondary-button" :disabled="busy" @click="backToList">返回分享列表</button>
    </div>
    <p class="share-facts">
      <strong class="share-state" :data-state="selected.status">{{ stateLabels[selected.status] }}</strong>
      <span>{{ selected.permission === 'DOWNLOAD' ? '允许下载' : '仅预览' }}</span>
      <span>已领取 {{ selected.usedAccessCount }} / {{ selected.maxAccessCount ?? '不限' }}</span>
      <span>截止 {{ displayTime(selected.expiresAt) }}（上海）</span>
    </p>
    <p v-if="selected.revocationReason === 'VERSION_CHANGED'">原文件已换版，此分享已终止。如需发送新版，请重新分享。</p>
    <p v-if="selected.revocationReason === 'LEVEL_RAISED'">文件密级已提高。原分享已终止，请核对新版后重新办理。</p>
    <p v-if="selected.revocationReason === 'FILE_ARCHIVED'">文件已归档，此分享已终止。</p>
    <p v-if="selected.revocationReason === 'FILE_TRASHED'">原文件移入回收站时已终止此分享。</p>
    <p v-if="selected.revocationReason === 'CREATOR_PERMISSION_LOST'">创建者已失去分享所需权限。</p>
    <p v-if="selected.status === 'EXHAUSTED'">不能再领取。已领取的收件人在本次访问到期前仍可能打开文件。</p>
    <details><summary>技术详情</summary><p>分享编号 <code>{{ selected.id }}</code></p></details>
    <ul class="workflow-list" aria-label="受邀收件人">
      <li v-for="invitee in selected.invitations" :key="invitee.inviteeId">
        <div class="recipient">
          <span>{{ recipient(invitee.inviteeId, true) }} · {{ invitee.revokedAt ? '邀请已撤销' : '受邀' }}</span>
          <details v-if="needsId(invitee.inviteeId)">
            <summary>技术详情</summary><small>成员账号编号 <code>{{ invitee.inviteeId }}</code></small>
          </details>
        </div>
        <button v-if="(invitee.revokedAt || !canRevoke) && !pending" class="secondary-button" :disabled="busy"
          :aria-label="'核对其余访问方式，' + recipient(invitee.inviteeId)"
          @click="inspected = { id: invitee.inviteeId, name: recipient(invitee.inviteeId) }">核对其余访问方式</button>
        <button v-if="!invitee.revokedAt && canRevoke && !pending" class="secondary-button"
          :aria-label="'撤销此人邀请，' + recipient(invitee.inviteeId)" :disabled="busy"
          @click="pending = { shareId: selected.id, inviteeId: invitee.inviteeId }">撤销此人邀请</button>
        <div v-if="pending?.inviteeId === invitee.inviteeId" class="revoke-confirm">
          <p>撤销{{ recipient(invitee.inviteeId) }}的邀请？对方不能再领取，即使已经领取也不能再用这条分享打开文件。其他邀请和直接授权不受影响。</p>
          <div class="workflow-actions">
            <button class="secondary-button" :disabled="busy" @click="pending = undefined">取消</button>
            <button class="secondary-button" :disabled="busy" @click="confirmRevocation">确认撤销邀请</button>
          </div>
        </div>
      </li>
    </ul>
    <!-- 分享人未必有管理文件授权的资格。只在选定某人时按现有接口复核，避免整条撤销后逐人请求。 -->
    <p v-if="!canRevoke || selected.invitations.some(item => item.revokedAt)" class="muted">
      撤销这条分享不影响其他邀请和直接授权。有权管理文件授权时，可逐人核对直接授权和你发出的其他邀请。
    </p>
    <MemberAccessSummary v-if="inspected" :key="inspected.id" :file-id="selected.fileId" :member="inspected"
      :busy="busy" read-only @close="inspected = undefined" @session-expired="emit('sessionExpired')" />
    <button v-if="canRevoke && !pending" class="secondary-button revoke-share" :disabled="busy"
      @click="pending = { shareId: selected.id }">撤销整条分享</button>
    <div v-if="pending && !pending.inviteeId" class="revoke-confirm">
      <p>撤销后，{{ activeRecipients }} 位尚未撤销邀请的收件人都不能再领取或通过这条分享打开文件。其他分享和直接授权不受影响。</p>
      <div class="workflow-actions">
        <button class="secondary-button" :disabled="busy" @click="pending = undefined">取消</button>
        <button class="secondary-button" :disabled="busy" @click="confirmRevocation">确认撤销整条分享</button>
      </div>
    </div>
  </section>

  <section class="panel workflow-panel share-list" aria-label="分享记录">
    <div class="share-heading">
      <h2 ref="listTitle" tabindex="-1">分享记录 <small v-if="list">共 {{ list.total }} 条</small></h2>
      <label>分享状态
        <select :value="filter" :disabled="busy" @change="applyFilter(($event.target as HTMLSelectElement).value as ShareStatus | '')">
          <option value="">全部状态</option>
          <option v-for="(label, state) in stateLabels" :key="state" :value="state">{{ label }}</option>
        </select>
      </label>
    </div>
    <p class="muted">可在这里撤销邀请。原链接无法补发，收件人可在“收到的邀请”中查找可领取的新邀请。</p>
    <ul v-if="list?.items.length" class="workflow-list records">
      <li v-for="share in list.items" :key="share.id" :class="{ current: selected?.id === share.id }">
        <div class="share-summary">
          <strong>{{ share.fileName }}</strong>
          <small>收件人　{{ audience(share) }}</small>
          <details>
            <summary>技术详情</summary>
            <p>分享编号 <code>{{ share.id }}</code></p>
            <p v-for="item in identifiers(share)" :key="item.inviteeId">成员账号编号 <code>{{ item.inviteeId }}</code></p>
          </details>
        </div>
        <div class="share-summary">
          <strong class="share-state" :data-state="share.status">{{ stateLabels[share.status] }}</strong>
          <small>{{ share.permission === 'DOWNLOAD' ? '允许下载' : '仅预览' }}</small>
        </div>
        <div class="share-summary">
          <span>已领取 {{ share.usedAccessCount }} / {{ share.maxAccessCount ?? '不限' }}</span>
          <small>截止 <time :datetime="share.expiresAt">{{ displayTime(share.expiresAt) }}</time>（上海）</small>
        </div>
        <button :id="'manage-' + share.id" class="secondary-button"
          :aria-label="'管理分享，' + share.fileName + '，分享 ' + share.id.slice(-8)" :disabled="busy" :aria-expanded="selected?.id === share.id"
          @click="detail(share)">管理分享</button>
      </li>
    </ul>
    <div v-else-if="list" class="share-empty">
      <WorkspaceGlyph name="SHARES" />
      <template v-if="filter">
        <strong>没有状态为「{{ stateLabels[filter] }}」的分享。</strong>
        <button class="secondary-button" :disabled="busy" @click="applyFilter('')">查看全部分享</button>
      </template>
      <template v-else>
        <strong>暂无分享。</strong>
        <p>从有分享权限的文件中指定收件人，创建后可在这里管理邀请。</p>
      </template>
    </div>
    <p v-else-if="busy" role="status">正在读取分享…</p>
    <div v-if="list && list.total > size" class="workflow-actions" aria-label="分享列表分页">
      <button class="secondary-button" :disabled="busy || page === 1" @click="turn(page - 1)">上一页</button>
      <span>第 {{ page }} / {{ Math.ceil(list.total / size) }} 页，共 {{ list.total }} 条</span>
      <button class="secondary-button" :disabled="busy || page * size >= list.total" @click="turn(page + 1)">下一页</button>
    </div>
  </section>
  </template>
</template>

<style scoped>
.share-list, .share-detail { overflow-wrap: anywhere; font-size: .875rem; font-variant-numeric: tabular-nums; }
.share-heading, .share-facts { display: flex; flex-wrap: wrap; align-items: center; gap: 12px 20px; }
.share-heading { justify-content: space-between; }
.page-intro.share-heading { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 0 12px; }
.page-intro.share-heading button { grid-row: 1; grid-column: 2; }
.share-tabs {
  display: flex; align-items: center; gap: 24px; grid-column: 1 / -1;
  margin-top: 12px; border-bottom: 1px solid var(--border);
}
.share-tabs a {
  color: var(--muted); font-size: .9rem; padding: 12px 0;
  min-height: 44px; text-decoration: none; border-bottom: 2px solid transparent;
}
.share-tabs a[aria-current='page'] { color: var(--accent); border-bottom-color: currentColor; font-weight: 560; }
.share-tabs a:hover { color: var(--text); }
.share-heading label { display: flex; align-items: center; gap: 10px; white-space: nowrap; }
.share-heading select { width: auto; max-width: 100%; }
.share-heading small { font-size: .82rem; color: var(--muted); font-weight: 400; margin-left: 8px; }
.records li { display: grid; grid-template-columns: minmax(0, 1fr) 7rem 14.5rem auto; gap: 16px; padding-block: 16px; }
.records li.current .share-summary:first-child strong { color: var(--accent); }
.share-summary { display: grid; gap: 4px; min-width: 0; }
.share-summary strong { font-size: .93rem; font-weight: 560; }
.share-summary details { color: var(--muted); font-size: .8rem; }
.recipient { min-width: 0; }
.share-detail summary, .share-summary summary { color: var(--link); padding-block: 6px; font-size: .83rem; }
.share-detail code, .share-summary code { user-select: all; }
.share-state { font-size: .85rem; color: var(--muted); }
.share-state[data-state='ACTIVE'] { color: var(--accent, var(--success)); }
.share-state[data-state='UNAVAILABLE'], .share-state[data-state='EXHAUSTED'] { color: var(--amber); }
.share-state[data-state='REVOKED'], .revoke-share { color: var(--danger); }
.share-empty { display: grid; justify-items: center; gap: 12px; padding-block: 32px; text-align: center; }
.share-empty .workspace-glyph { color: var(--accent); width: 30px; height: 30px; }
.revoke-share { justify-self: start; }
.revoke-confirm { width: 100%; display: grid; gap: 10px; padding: 14px; border: 1px solid var(--amber); border-radius: 8px; }
@media (max-width: 1120px) {
  .records li { grid-template-columns: minmax(0, 1fr) auto; gap: 10px 16px; }
  .records .share-summary:nth-child(2) { text-align: end; }
  .records .share-summary:nth-child(3) { font-size: .8rem; }
  .records li button { justify-self: end; }
}
@media (max-width: 480px) {
  .share-tabs { gap: 6px; justify-content: space-between; flex-wrap: wrap; }
  .share-tabs a { font-size: .84rem; }
  .page-intro.share-heading button { min-height: 44px; }
}
@media (max-width: 480px) {
  .share-list .share-heading label { width: 100%; }
  .share-heading select { flex: 1; }
  .records li { grid-template-columns: minmax(0, 1fr) auto; gap: 8px 12px; }
  .records .share-summary:first-child { grid-column: 1 / -1; }
  .records .share-summary:nth-child(2) { text-align: start; }
  .records .share-summary:nth-child(3) { grid-column: 1 / -1; }
  .records li button { grid-column: 2; grid-row: 2; }
  .share-detail .workflow-actions button { flex: 1 1 auto; }
  .share-detail summary, .share-summary summary { min-height: 44px; padding-block: 11px; }
  .share-detail button, .share-list button { min-height: 44px; }
}
</style>
