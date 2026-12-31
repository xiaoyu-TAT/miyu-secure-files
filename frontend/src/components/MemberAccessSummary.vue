<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, ApiError, errorMessage, revokeShare } from '../api/workflow'
import type { Acl, User } from '../api/workflow'
import { memberLabel, permissionText } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'

/** 只接收服务端按文件、成员和当前管理者筛出的访问记录。换人时由父组件重新挂载，清空确认与旧结果。 */
interface Invitation {
  shareId: string
  permission: 'PREVIEW' | 'DOWNLOAD'
  expiresAt: string
  canRedeem: boolean
  ticketUntil: string | null
}
interface Summary {
  subjectId: string
  scope: 'OWN_INVITATIONS_ONLY'
  directGrants: Acl[]
  invitations: Invitation[]
}
const props = defineProps<{ fileId: string; member: User; busy: boolean; readOnly?: boolean }>()
const emit = defineEmits<{ close: []; sessionExpired: []; revokeGrant: [item: Acl]; writing: [active: boolean] }>()
const { data, read, error, busy: loading } = useWorkspaceRead<Summary>(() => emit('sessionExpired'))
const confirming = ref('')
const notice = ref('')
const failure = ref('')
const clock = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium' })
const format = (date: string | number) => clock.format(new Date(date))
const invitationLabel = (item: Invitation) => item.permission === 'DOWNLOAD' ? '下载邀请' : '预览邀请'

/**
 * 邀请次数与凭证是两种不同维度。同一份邀请既可能还可领取，也可能已有有效凭证；
 * ticketUntil 只表示该成员最晚有效期，不能据此推断凭证总数或其他收件人的资格。
 */
const totals = computed(() => {
  const summary = data.value
  if (!summary || summary.subjectId !== props.member.id || summary.scope !== 'OWN_INVITATIONS_ONLY'
    || !Array.isArray(summary.directGrants) || !Array.isArray(summary.invitations)) return
  return {
    direct: summary.directGrants.length,
    invitations: summary.invitations.length,
    available: summary.invitations.filter(item => item.canRedeem).length,
    issued: summary.invitations.filter(item => item.ticketUntil).length,
  }
})

/** 查看与下载可以来自两笔不同授权，能直接下载的截止时间取两项覆盖的交集。页面只解释已有资格。 */
const direct = computed(() => {
  const rows = data.value?.directGrants ?? []
  const until = (action: string) => Math.max(...rows.filter(row => row.permissions.includes(action))
    .map(row => Date.parse(row.expiresAt)))
  const view = until('VIEW')
  const download = until('DOWNLOAD')
  if (!Number.isFinite(view)) {
    if (Number.isFinite(download)) return '仅余下载授权，缺少查看权，当前无法直接下载。'
    return rows.length ? '现有授权未包含查看权。' : '暂无有效的直接授权。'
  }
  if (!Number.isFinite(download)) return '可直接查看至 ' + format(view)
  return '可直接查看至 ' + format(view) + '，下载至 ' + format(Math.min(view, download))
})

function refresh() {
  confirming.value = ''
  const endpoint = '/files/' + encodeURIComponent(props.fileId) + '/access-summary?subjectId=' + encodeURIComponent(props.member.id)
  return read(signal => api<Summary>(endpoint, { signal }))
}
onMounted(refresh)

/** 总是指明该名收件人，只撤回其个人邀请。结果不明时重新读取，避免重复发送操作。 */
async function withdraw(item: Invitation) {
  if (props.busy || !props.member.id || confirming.value !== item.shareId) return
  emit('writing', true)
  notice.value = failure.value = ''
  try {
    await revokeShare(item.shareId, props.member.id, AbortSignal.timeout(15_000))
    notice.value = '已撤销这份邀请。其他收件人的邀请和该成员的直接授权不受影响。'
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 401) return emit('sessionExpired')
    failure.value = cause instanceof ApiError && cause.status < 500 && cause.status !== 408 && cause.code !== 'HTTP_ERROR'
      ? errorMessage(cause) : '撤销结果待核对。请查看刷新后的邀请。'
  } finally { emit('writing', false) }
  await refresh()
}
</script>

<template>
  <section class="member-access" aria-label="成员访问详情">
    <div class="panel-heading">
      <h3>{{ memberLabel(member) }} 的访问方式</h3>
      <div class="workflow-actions">
        <button class="secondary-button" :disabled="busy || loading" @click="refresh">刷新访问方式</button>
        <button class="secondary-button" :disabled="busy" @click="emit('close')">收起</button>
      </div>
    </div>
    <p class="muted">其他人发出的邀请不在查阅范围内。每次预览或下载都会重新检查权限。</p>
    <p v-if="loading" role="status">正在核对访问方式…</p>
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <p v-if="notice" class="success-notice" role="status">{{ notice }}</p>
    <p v-if="failure" class="notice" role="alert">{{ failure }}</p>
    <p v-if="data && !totals" class="notice" role="alert">本次返回的成员或查阅范围不符，请重新核对。</p>
    <template v-if="data && totals">
      <p role="status" class="summary">
        <span>有效直接授权 {{ totals.direct }} 笔</span>
        <span>你发出的有效邀请 {{ totals.invitations }} 份</span>
        <span>其中 {{ totals.available }} 份可领取，{{ totals.issued }} 份已领取且仍有效。</span>
      </p>
      <strong>直接授权</strong>
      <p>{{ direct }}</p>
      <ul v-if="data.directGrants.length" class="workflow-list" aria-label="有效直接授权">
        <li v-for="grant in data.directGrants" :key="grant.id">
          <div class="entry">
            <span>{{ permissionText(grant.permissions) }} · {{ grant.accessRequestId ? '主管批准' : '直接授予' }}</span>
            <small>截止 <time :datetime="grant.expiresAt">{{ format(grant.expiresAt) }}</time>（上海时间）</small>
            <details><summary>技术详情</summary><small>授权编号 <code>{{ grant.id }}</code></small></details>
          </div>
          <div v-if="!readOnly && confirming === grant.id" class="workflow-actions">
            <p>撤销这笔{{ permissionText(grant.permissions) }}授权？其他直接授权和收到的邀请仍单独生效。</p>
            <button class="secondary-button" :disabled="busy" @click="confirming = ''">取消</button>
            <button class="secondary-button" :disabled="busy" @click="emit('revokeGrant', grant)">确认撤销这笔授权</button>
          </div>
          <button v-else-if="!readOnly" class="secondary-button" :disabled="busy" @click="confirming = grant.id">撤销这笔授权</button>
        </li>
      </ul>
      <strong>我发出的邀请</strong>
      <p v-if="!data.invitations.length">{{ readOnly ? '你发给这位成员的邀请中，没有仍然有效的邀请。' : '暂无你可撤销的有效邀请。' }}</p>
      <ul v-else class="workflow-list" aria-label="我的有效邀请">
        <li v-for="item in data.invitations" :key="item.shareId">
          <div class="entry">
            <span>{{ invitationLabel(item) }} · {{ item.canRedeem ? '可领取' : '不能再领取' }}</span>
            <span v-if="item.ticketUntil">已领取，最晚可用至 <time :datetime="item.ticketUntil">{{ format(item.ticketUntil) }}</time></span>
            <small>邀请截止 <time :datetime="item.expiresAt">{{ format(item.expiresAt) }}</time>（上海时间）</small>
            <details><summary>技术详情</summary><small>分享编号 <code>{{ item.shareId }}</code></small></details>
          </div>
          <div v-if="!readOnly && confirming === item.shareId" class="workflow-actions">
            <p>撤销该成员的这份{{ invitationLabel(item) }}？对方即使已领取，也不能再通过这份邀请打开文件。</p>
            <button class="secondary-button" :disabled="busy" @click="confirming = ''">取消</button>
            <button class="secondary-button" :disabled="busy" @click="withdraw(item)">确认撤销这份邀请</button>
          </div>
          <button v-else-if="!readOnly" class="secondary-button" :disabled="busy" @click="confirming = item.shareId">撤销这份邀请</button>
        </li>
      </ul>
    </template>
  </section>
</template>

<style scoped>
.member-access, .entry { display: grid; grid-template-columns: minmax(0, 1fr); gap: 6px; min-width: 0; overflow-wrap: anywhere; }
.member-access { padding: 14px; border: 1px solid var(--border); border-radius: 12px; }
.panel-heading, .summary { display: flex; align-items: center; gap: 8px 16px; flex-wrap: wrap; }
.panel-heading { justify-content: space-between; }
.member-access .summary { gap: 2px 16px; color: var(--text); font-variant-numeric: tabular-nums; }
.member-access h3, .member-access p { margin: 0; }
.member-access strong { margin-top: 8px; }
.entry { flex: 1 1 20rem; }
.entry summary { padding-block: 6px; color: var(--link); font-size: .83rem; }
.entry code { user-select: all; }
@media (max-width: 520px) {
  .member-access { padding: 12px; }
  .workflow-actions { width: 100%; }
  .workflow-actions button { flex: 1 1 auto; }
  .member-access button, .entry summary { min-height: 44px; }
  .entry summary { padding-block: 11px; }
}
</style>
