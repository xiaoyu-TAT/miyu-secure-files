<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import { listInvitations } from '../api/shareReviews'
import type { InvitationNotice } from '../api/shareReviews'
import type { Page } from '../api/workflow'
import ShareInbox from './ShareInbox.vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import { displayTime } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'

/**
 * 只读本人仍可领取的邀请。列表缺少文件名是有意的，先凭人员、时间和邀请尾号核对。
 * 点击查看时只检查邀请条件。真正领取、预览与下载均由 ShareInbox 逐次请求。
 */
const emit = defineEmits<{ sessionExpired: []; noticesChanged: [] }>()
const { data: result, read, busy, error } = useWorkspaceRead<Page<InvitationNotice>>(() => emit('sessionExpired'))
const selected = ref<InvitationNotice>()
const page = ref(1)
const size = 5
const heading = ref<HTMLHeadingElement>()
const detail = ref<HTMLElement>()
const failure = ref<HTMLElement>()

/** 过期、撤销或用完次数后，该条记录可能刚好从末页消失。按服务端总数补读一次。 */
async function refresh(at = page.value, returnTo?: string) {
  if (busy.value || selected.value) return
  // 换页失败后重试用户刚指定的那一页，避免退回上次成功页而找不到目标记录。
  page.value = at
  const response = await read(async signal => {
    const data = await listInvitations(at, size, signal)
    const last = Math.max(1, Math.ceil(data.total / size))
    return at > last ? listInvitations(last, size, signal) : data
  })
  if (!response) {
    if (error.value) await nextTick(() => failure.value?.focus())
    return
  }
  page.value = response.page
  if (returnTo !== undefined) {
    await nextTick()
    const anchor = document.getElementById('invitation-' + returnTo) ?? heading.value
    anchor?.focus()
  }
}
// 同页提醒只刷新列表，不能在用户取件时销毁已经领取的访问凭证。
function refreshReminder() {
  if (!selected.value) void refresh(1)
}
defineExpose({ refreshReminder })
onMounted(refreshReminder)

async function inspect(invitation: InvitationNotice) {
  selected.value = invitation
  await nextTick()
  detail.value?.focus()
}

/** 退出领取页会卸载凭证持有组件。返回后按最新情况读取，不能沿用领取前的剩余次数。 */
function close() {
  const id = selected.value?.shareId
  selected.value = undefined
  void refresh(page.value, id)
}
</script>

<template>
  <template v-if="selected">
    <div class="opened" ref="detail" tabindex="-1">
      <button type="button" class="secondary-button" @click="close">返回收到的邀请</button>
      <p>{{ selected.senderName }} · {{ selected.senderCode }} 发来的邀请</p>
    </div>
    <ShareInbox :key="selected.shareId" :invitation="selected" @session-expired="emit('sessionExpired')"
      @notices-changed="emit('noticesChanged')" />
  </template>
  <section v-else class="panel workflow-panel received" aria-labelledby="received-title">
    <div class="bar">
      <h2 id="received-title" tabindex="-1" ref="heading">收到的邀请 <small v-if="result">共 {{ result.total }} 条</small></h2>
      <button type="button" class="secondary-button" :disabled="busy" @click="refresh()" aria-label="刷新邀请">
        <WorkspaceGlyph name="refresh" /><span>刷新<span class="wide">邀请</span></span>
      </button>
    </div>
    <p v-if="busy" role="status">正在读取邀请…</p>
    <p v-else-if="error" ref="failure" role="alert" tabindex="-1" class="notice">{{ error }}
      <button class="secondary-button" @click="refresh()">重新读取邀请</button>
    </p>
    <template v-else-if="result?.items.length">
      <p>请先核对分享人和截止时间。查看邀请不扣次数，领取后才能看到文件名。时间均为上海时间。</p>
      <ul class="workflow-list">
        <li v-for="item in result.items" :key="item.shareId">
          <div class="fields">
            <strong>{{ item.senderName }} · {{ item.senderCode }}</strong>
            <small>发送于 <time :datetime="item.createdAt">{{ displayTime(item.createdAt) }}</time></small>
            <small>邀请尾号 {{ item.shareId.slice(-8) }}</small>
          </div>
          <div class="fields">
            <span>{{ item.permission === 'DOWNLOAD' ? '允许下载' : '仅预览' }} · {{ item.passwordRequired ? '需口令' : '无需口令' }}</span>
            <small>截止 <time :datetime="item.expiresAt">{{ displayTime(item.expiresAt) }}</time></small>
          </div>
          <button type="button" class="secondary-button" :id="'invitation-' + item.shareId"
            :aria-label="'查看邀请，' + item.senderName + '，尾号 ' + item.shareId.slice(-8)" @click="inspect(item)">查看邀请</button>
        </li>
      </ul>
      <div v-if="result.total > size" class="workflow-actions" aria-label="收到的邀请分页">
        <span>第 {{ page }} / {{ Math.ceil(result.total / size) }} 页</span>
        <button class="secondary-button" :disabled="page === 1" @click="refresh(page - 1, '')">上一页</button>
        <button class="secondary-button" :disabled="page * size >= result.total" @click="refresh(page + 1, '')">下一页</button>
      </div>
    </template>
    <p v-else>目前没有可领取的邀请。若对方已提交分享申请，请等待负责人批准。</p>
  </section>
</template>

<style scoped>
.received { min-width: 0; grid-template-columns: minmax(0, 1fr); overflow-wrap: anywhere; }
.bar, .opened { display: flex; gap: 8px 14px; flex-wrap: wrap; align-items: center; }
.bar { justify-content: space-between; }
.opened p { color: var(--muted); font-size: .9rem; overflow-wrap: anywhere; }
.received h2 small { font-size: .8rem; font-weight: 400; color: var(--muted); margin-left: 6px; }
.received li { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) auto; gap: 10px 12px; padding-block: 16px; }
.fields { display: grid; min-width: 0; gap: 5px; }
.fields span { color: var(--accent); }
.fields small { font-variant-numeric: tabular-nums; line-height: 1.5; }
.received .workflow-actions span { color: var(--muted); margin-right: auto; }
@media (max-width: 880px) {
  .received li { grid-template-columns: minmax(0, 1fr) auto; }
  .received li button { grid-row: 1 / 3; grid-column: 2; }
}
@media (max-width: 520px) {
  .bar .wide { display: none; }
  .received button, .opened button { min-height: 44px; }
  .received li { grid-template-columns: minmax(0, 1fr); }
  .received li button { grid-row: auto; grid-column: auto; }
  .received .workflow-actions span { flex-basis: 100%; }
  .received .workflow-actions button { flex: 1; }
}
</style>
