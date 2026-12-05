<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { api, ApiError, errorMessage, revokeShare } from '../api/workflow'
import type { Page, Share, ShareStatus, User } from '../api/workflow'

const emit = defineEmits<{ sessionExpired: [] }>()
const entries = ref<Share[]>([])
const selected = ref<Share>()
const names = ref<Record<string, string>>({})
const page = ref(1)
const total = ref(0)
const busy = ref(false)
const error = ref('')
const status = ref('')
const size = 20
const stateLabels: Record<ShareStatus, string> = {
  ACTIVE: '有效', EXPIRED: '已到期', REVOKED: '已撤销', EXHAUSTED: '额度已用尽', UNAVAILABLE: '当前不可用',
}

async function run(task: () => Promise<void>) {
  error.value = ''
  status.value = ''
  busy.value = true
  try { await task() }
  catch (failure) {
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    else error.value = errorMessage(failure)
  } finally { busy.value = false }
}

async function load(next = page.value) {
  const result = await api<Page<Share>>(`/shares?size=${size}&page=${next}`)
  entries.value = result.items
  page.value = result.page
  total.value = result.total
}

onMounted(() => run(async () => {
  const [members] = await Promise.all([api<User[]>('/directory/users'), load()])
  names.value = Object.fromEntries(members.map((member) => [member.id, member.name]))
}))

function detail(share: Share) {
  return run(async () => { selected.value = await api<Share>(`/shares/${share.id}`) })
}

function revoke(inviteeId?: string) {
  return run(async () => {
    const share = selected.value
    if (!share) return
    // 两个撤销动作只改变分享或该邀请。刷新服务端状态后再呈现成功反馈。
    await revokeShare(share.id, inviteeId)
    await load()
    selected.value = await api<Share>(`/shares/${share.id}`)
    status.value = inviteeId ? '该收件人的邀请已撤销。' : '整条分享已撤销。'
  })
}
</script>

<template>
  <header class="page-intro"><h1>我的分享</h1></header>
  <section class="panel workflow-panel" aria-label="分享记录">
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <p v-if="status" class="success-notice" role="status">{{ status }}</p>
    <ul v-if="entries.length" class="workflow-list">
      <li v-for="share in entries" :key="share.id">
        <span>{{ share.fileName }} · {{ stateLabels[share.status] }}</span>
        <button class="secondary-button" :disabled="busy" @click="detail(share)">管理分享</button>
      </li>
    </ul>
    <p v-else>{{ busy ? '正在读取分享…' : '暂无分享。' }}</p>
    <div v-if="total > size" class="workflow-actions" aria-label="分享列表分页">
      <button class="secondary-button" :disabled="busy || page === 1" @click="run(() => load(page - 1))">上一页</button>
      <button class="secondary-button" :disabled="busy || page * size >= total" @click="run(() => load(page + 1))">下一页</button>
    </div>
  </section>
  <section v-if="selected" class="panel workflow-panel" aria-labelledby="share-detail-title">
    <h2 id="share-detail-title">{{ selected.fileName }}</h2>
    <p>分享编号 <code>{{ selected.id }}</code></p>
    <p>{{ selected.permission === 'DOWNLOAD' ? '允许下载' : '仅预览' }} · {{ stateLabels[selected.status] }}</p>
    <p v-if="selected.revocationReason === 'CREATOR_PERMISSION_LOST'">创建者已失去分享所需权限。</p>
    <p>截止时间 {{ new Date(selected.expiresAt).toLocaleString('zh-CN') }} · 已兑换 {{ selected.usedAccessCount }} / {{ selected.maxAccessCount ?? '不限' }}</p>
    <ul class="workflow-list" aria-label="受邀收件人">
      <li v-for="invitee in selected.invitations" :key="invitee.inviteeId">
        <span>{{ names[invitee.inviteeId] ?? invitee.inviteeId }} · {{ invitee.revokedAt ? '已撤销' : '受邀' }}</span>
        <button v-if="!invitee.revokedAt && selected.status !== 'REVOKED'" class="secondary-button" :disabled="busy"
          @click="revoke(invitee.inviteeId)">撤销此人邀请</button>
      </li>
    </ul>
    <button v-if="selected.status !== 'REVOKED'" class="secondary-button" :disabled="busy"
      @click="revoke()">撤销整条分享</button>
  </section>
</template>
