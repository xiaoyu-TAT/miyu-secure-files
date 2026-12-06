<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { api, ApiError, errorMessage, revokeShare } from '../api/workflow'
import type { Page, Share, ShareStatus, User } from '../api/workflow'

/** 管理当前创建者的分享。所有撤销都绑定已选分享，单人撤销另带对应的收件人编号。 */
const emit = defineEmits<{ sessionExpired: [] }>()
const entries = ref<Share[]>([])
const selected = ref<Share>()
const names = ref<Record<string, string>>({})
const page = ref(1)
const total = ref(0)
const busy = ref(false)
const error = ref('')
const status = ref('')
const heading = ref<HTMLHeadingElement>()
const pending = ref<{ shareId: string; inviteeId?: string }>()
const request = new AbortController()
const size = 20
const stateLabels: Record<ShareStatus, string> = {
  ACTIVE: '有效', EXPIRED: '已到期', REVOKED: '已撤销', EXHAUSTED: '领取次数已用尽', UNAVAILABLE: '当前不可用',
}
const activeRecipients = computed(() => selected.value?.invitations.filter(invitee => !invitee.revokedAt).length ?? 0)
const canRevoke = computed(() => selected.value && !['REVOKED', 'EXPIRED'].includes(selected.value.status))
const date = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'short', timeZone: 'Asia/Shanghai' })

/** 目录只提供部分成员。未命中或姓名重复时，使用已获准查看的邀请编号区分对象。 */
function recipient(id: string) {
  const name = names.value[id]
  if (!name) return '成员 ' + id
  return Object.values(names.value).filter(item => item === name).length > 1 ? name + '（' + id + '）' : name
}

function audience(share: Share) {
  return share.invitations.map(invitee => recipient(invitee.inviteeId) + (invitee.revokedAt ? '（邀请已撤销）' : '')).join('、')
}

async function run(task: () => Promise<void>) {
  if (busy.value) return
  error.value = ''
  status.value = ''
  busy.value = true
  try { await task() }
  catch (failure) {
    if (request.signal.aborted) return
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    else error.value = errorMessage(failure)
  } finally { busy.value = false }
}

async function load(next = page.value) {
  const result = await api<Page<Share>>(`/shares?size=${size}&page=${next}`, { signal: request.signal })
  entries.value = result.items
  page.value = result.page
  total.value = result.total
}

onMounted(() => {
  void run(() => load())
  // 姓名仅作补充，目录故障不阻塞查看已有邀请；退出时取消旧会话的两个请求。
  void api<User[]>('/directory/users', { signal: request.signal }).then(members => {
    names.value = Object.fromEntries(members.map(member => [member.id, member.name]))
  }).catch(failure => {
    if (!request.signal.aborted && failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
  })
})
onBeforeUnmount(() => request.abort())

function detail(share: Share) {
  pending.value = undefined
  selected.value = undefined
  return run(async () => {
    selected.value = await api<Share>(`/shares/${share.id}`, { signal: request.signal })
    await nextTick()
    heading.value?.focus()
  })
}

function turn(next: number) {
  selected.value = undefined
  pending.value = undefined
  return run(() => load(next))
}

function confirmRevocation() {
  const target = pending.value
  if (!target || target.shareId !== selected.value?.id || !canRevoke.value) return
  const { shareId, inviteeId } = target
  return run(async () => {
    await revokeShare(shareId, inviteeId)
    // 删除已由服务端确认。随后回读出错时保留回执，并收起旧操作以免重复提交。
    pending.value = undefined
    selected.value = undefined
    status.value = inviteeId ? '已撤销' + recipient(inviteeId) + '的邀请。' : '整条分享已撤销。'
    const [detail] = await Promise.all([api<Share>(`/shares/${shareId}`, { signal: request.signal }), load()])
    selected.value = detail
    await nextTick()
    heading.value?.focus()
  })
}
</script>

<template>
  <header class="page-intro"><h1>我的分享</h1></header>
  <section class="panel workflow-panel" aria-label="分享记录">
    <p v-if="error" class="notice" role="alert">{{ error }}
      <button class="secondary-button" :disabled="busy" @click="run(() => load())">重新读取分享</button>
    </p>
    <p v-if="status" class="success-notice" role="status">{{ status }}</p>
    <ul v-if="entries.length" class="workflow-list">
      <li v-for="share in entries" :key="share.id">
        <div class="share-summary">
          <strong>{{ share.fileName }}</strong>
          <span>收件人　{{ audience(share) }}</span>
          <small>{{ share.permission === 'DOWNLOAD' ? '允许下载' : '仅预览' }} · {{ stateLabels[share.status] }}
            · 截止 {{ date.format(new Date(share.expiresAt)) }}（上海）</small>
          <details v-if="entries.some(other => other.id !== share.id && other.fileName === share.fileName)">
            <summary>分享编号</summary><code>{{ share.id }}</code>
          </details>
        </div>
        <button class="secondary-button" :disabled="busy" @click="detail(share)">管理分享</button>
      </li>
    </ul>
    <p v-else-if="!error">{{ busy ? '正在读取分享…' : '暂无分享。' }}</p>
    <div v-if="total > size" class="workflow-actions" aria-label="分享列表分页">
      <button class="secondary-button" :disabled="busy || page === 1" @click="turn(page - 1)">上一页</button>
      <span>第 {{ page }} / {{ Math.ceil(total / size) }} 页，共 {{ total }} 条</span>
      <button class="secondary-button" :disabled="busy || page * size >= total" @click="turn(page + 1)">下一页</button>
    </div>
  </section>
  <section v-if="selected" class="panel workflow-panel" aria-labelledby="share-detail-title">
    <h2 id="share-detail-title" ref="heading" tabindex="-1">{{ selected.fileName }}</h2>
    <p>分享编号 <code>{{ selected.id }}</code></p>
    <p>{{ selected.permission === 'DOWNLOAD' ? '允许下载' : '仅预览' }} · {{ stateLabels[selected.status] }}</p>
    <p v-if="selected.revocationReason === 'CREATOR_PERMISSION_LOST'">创建者已失去分享所需权限。</p>
    <p>截止 {{ date.format(new Date(selected.expiresAt)) }}（上海） · 已领取 {{ selected.usedAccessCount }} / {{ selected.maxAccessCount ?? '不限' }}</p>
    <p v-if="selected.status === 'EXHAUSTED'">已领取的收件人仍可在凭证有效期内使用分享。</p>
    <ul class="workflow-list" aria-label="受邀收件人">
      <li v-for="invitee in selected.invitations" :key="invitee.inviteeId">
        <span>{{ recipient(invitee.inviteeId) }} · {{ invitee.revokedAt ? '邀请已撤销' : '受邀' }}</span>
        <button v-if="!invitee.revokedAt && canRevoke" class="secondary-button" :disabled="busy"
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
    <button v-if="canRevoke && (!pending || pending.inviteeId)" class="secondary-button" :disabled="busy"
      @click="pending = { shareId: selected.id }">撤销整条分享</button>
    <div v-if="pending && !pending.inviteeId" class="revoke-confirm">
      <p>撤销后，本条分享中 {{ activeRecipients }} 位尚未撤销邀请的收件人将无法再领取或使用已领凭证。其他分享和文件直接授权仍按各自的权限判断。</p>
      <div class="workflow-actions">
        <button class="secondary-button" :disabled="busy" @click="pending = undefined">取消</button>
        <button class="secondary-button" :disabled="busy" @click="confirmRevocation">确认撤销整条分享</button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.share-summary { display: grid; gap: 4px; overflow-wrap: anywhere; }
.revoke-confirm { width: 100%; display: grid; gap: 8px; border-inline-start: 2px solid var(--amber); padding-inline-start: 12px; }
</style>
