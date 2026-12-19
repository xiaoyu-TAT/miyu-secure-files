<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { api, ApiError, errorMessage, revokeShare } from '../api/workflow'
import type { Page, Share, ShareStatus, User } from '../api/workflow'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import { displayTime, memberLabel } from './workflowLabels'

/** 只管理本人创建的分享。列表按服务端观察时点筛选，撤销前再取详情，避免用旧状态确认收件人。 */
const emit = defineEmits<{ sessionExpired: [] }>()
const list = ref<Page<Share>>()
const filter = ref<ShareStatus | ''>('')
const selected = ref<Share>()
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

/** 目录只提供部分成员。未命中或姓名重复时，使用已获准查看的邀请编号区分对象。 */
function recipient(id: string) {
  const name = names.value[id]
  if (!name) return '成员 ' + id
  return Object.values(names.value).filter(item => item === name).length > 1 ? name + '（' + id + '）' : name
}

/** 摘取前两位受邀人和撤销状态形成列表摘要，人数较多时补充总人数。 */
function audience(share: Share) {
  const names = share.invitations.slice(0, 2).map(invitee =>
    recipient(invitee.inviteeId) + (invitee.revokedAt ? '（邀请已撤销）' : ''))
  return names.join('、') + (share.invitations.length > 2 ? '等 ' + share.invitations.length + ' 人' : '')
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
  void run(() => load())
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

/** 再次点击已打开的记录时返回列表，否则读取最新状态并同步相应列表行。 */
function detail(share: Share) {
  if (selected.value?.id === share.id) return backToList()
  return run(async () => {
    dismiss()
    const fresh = await api<Share>(`/shares/${share.id}`, { signal: request.signal })
    // 详情会重新计算到期、权限变化等状态。避免同屏的列表和详情展示不同结论。
    if (filter.value && filter.value !== fresh.status) await load()
    else if (list.value) list.value.items = list.value.items.map(item => item.id === fresh.id ? fresh : item)
    selected.value = fresh
    await nextTick()
    heading.value?.focus()
  })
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
  return run(async () => {
    await revokeShare(shareId, inviteeId)
    if (request.signal.aborted) return
    // 撤销成功后丢弃旧操作，回读失败仍保留服务端已确认的回执。重试只读取，不重放撤销。
    dismiss()
    status.value = inviteeId ? '已撤销' + recipient(inviteeId) + '的邀请。' : '整条分享已撤销。'
    await load()
    selected.value = await api<Share>(`/shares/${shareId}`, { signal: request.signal })
    await nextTick()
    heading.value?.focus()
  })
}
</script>

<template>
  <header class="page-intro share-heading">
    <h1>我的分享</h1>
    <button class="secondary-button" :disabled="busy" @click="turn(page)"><WorkspaceGlyph name="refresh" />刷新记录</button>
    <p>管理我创建的分享，核对收件人、领取次数和访问期限。</p>
  </header>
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
    <p>分享编号 <code>{{ selected.id }}</code></p>
    <p v-if="selected.revocationReason === 'VERSION_CHANGED'">原文件已换版，此分享已终止。如需交付新版本，请重新分享。</p>
    <p v-if="selected.revocationReason === 'FILE_TRASHED'">原文件移入回收站时已终止此分享。</p>
    <p v-if="selected.revocationReason === 'CREATOR_PERMISSION_LOST'">创建者已失去分享所需权限。</p>
    <p v-if="selected.status === 'EXHAUSTED'">已领取的收件人仍可在凭证有效期内使用分享。</p>
    <ul class="workflow-list" aria-label="受邀收件人">
      <li v-for="invitee in selected.invitations" :key="invitee.inviteeId">
        <span>{{ recipient(invitee.inviteeId) }} · {{ invitee.revokedAt ? '邀请已撤销' : '受邀' }}</span>
        <button v-if="!invitee.revokedAt && canRevoke && !pending" class="secondary-button"
          :aria-label="'撤销此人邀请，' + recipient(invitee.inviteeId)" :disabled="busy"
          @click="pending = { shareId: selected.id, inviteeId: invitee.inviteeId }">撤销此人邀请</button>
        <div v-if="pending?.inviteeId === invitee.inviteeId" class="revoke-confirm">
          <p>仅收回{{ recipient(invitee.inviteeId) }}通过这条分享领取和访问的权限。其他邀请和文件直接授权仍按各自的权限判断。</p>
          <div class="workflow-actions">
            <button class="secondary-button" :disabled="busy" @click="pending = undefined">取消</button>
            <button class="secondary-button" :disabled="busy" @click="confirmRevocation">确认撤销邀请</button>
          </div>
        </div>
      </li>
    </ul>
    <button v-if="canRevoke && !pending" class="secondary-button revoke-share" :disabled="busy"
      @click="pending = { shareId: selected.id }">撤销整条分享</button>
    <div v-if="pending && !pending.inviteeId" class="revoke-confirm">
      <p>撤销后，本条分享中 {{ activeRecipients }} 位尚未撤销邀请的收件人将无法再领取或使用已领凭证。其他分享和文件直接授权仍按各自的权限判断。</p>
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
    <ul v-if="list?.items.length" class="workflow-list records">
      <li v-for="share in list.items" :key="share.id" :class="{ current: selected?.id === share.id }">
        <div class="share-summary">
          <strong>{{ share.fileName }}</strong>
          <small>收件人　{{ audience(share) }}</small>
          <details v-if="list.items.some(other => other.id !== share.id && other.fileName === share.fileName)">
            <summary>分享编号</summary><code>{{ share.id }}</code>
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

<style scoped>
.share-list, .share-detail { overflow-wrap: anywhere; font-size: .875rem; font-variant-numeric: tabular-nums; }
.share-heading, .share-facts { display: flex; flex-wrap: wrap; align-items: center; gap: 12px 20px; }
.share-heading { justify-content: space-between; }
.page-intro.share-heading { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 0 12px; }
.page-intro.share-heading p { grid-column: 1; }
.page-intro.share-heading button { grid-row: 1 / 3; grid-column: 2; }
.share-heading label { display: flex; align-items: center; gap: 10px; white-space: nowrap; }
.share-heading select { width: auto; max-width: 100%; }
.share-heading small { font-size: .82rem; color: var(--muted); font-weight: 400; margin-left: 8px; }
.records li { display: grid; grid-template-columns: minmax(0, 1fr) 7rem 14.5rem auto; gap: 16px; padding-block: 16px; }
.records li.current .share-summary:first-child strong { color: var(--accent); }
.share-summary { display: grid; gap: 4px; min-width: 0; }
.share-summary strong { font-size: .93rem; font-weight: 560; }
.share-summary details { color: var(--muted); font-size: .8rem; }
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
@media (max-width: 650px) {
  .page-intro.share-heading button { grid-row: 1; }
  .page-intro.share-heading p { grid-column: 1 / -1; }
}
@media (max-width: 480px) {
  .share-list .share-heading label { width: 100%; }
  .share-heading select { flex: 1; }
  .records li { grid-template-columns: minmax(0, 1fr) auto; gap: 8px 12px; }
  .records .share-summary:first-child { grid-column: 1 / -1; }
  .records .share-summary:nth-child(2) { text-align: start; }
  .records .share-summary:nth-child(3) { grid-column: 1 / -1; }
  .records li button { grid-column: 2; grid-row: 2; }
}
</style>
