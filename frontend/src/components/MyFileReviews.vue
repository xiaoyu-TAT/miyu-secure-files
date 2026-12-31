<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { listFileReviews, withdrawFileReview } from '../api/shareReviews'
import type { FileReview } from '../api/shareReviews'
import { ApiError, securityLevelNames } from '../api/workflow'
import type { Page } from '../api/workflow'
import { displayTime, memberLabel, requestStateText } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'
import WorkspaceGlyph from './WorkspaceGlyph.vue'

/** 以申请人身份查看机密分享与降级记录。审批人待办和普通文件访问申请分别有独立入口。 */
const props = withDefaults(defineProps<{ accountId: string; showShares?: boolean; recent?: boolean }>(), { showShares: true })
const emit = defineEmits<{ sessionExpired: []; noticesChanged: [] }>()
const { data: result, read, clear, busy, error } = useWorkspaceRead<Page<FileReview>>(() => emit('sessionExpired'))
const page = ref(1)
const size = 5
const sending = ref(false)
const confirming = ref('')
const receipt = ref('')
const warning = ref('')
const heading = ref<HTMLHeadingElement>()
const feedback = ref<HTMLElement>()
const lifetime = new AbortController()
onBeforeUnmount(() => lifetime.abort())

const closeReasons: Record<string, string> = {
  VERSION_CHANGED: '文件已换版，请核对新版后重新申请。',
  LEVEL_CHANGED: '文件密级已改变，请按当前密级重新办理。',
  LEVEL_RAISED: '文件密级已提高，请核对新版后重新申请。',
  FILE_TRASHED: '文件已移入回收站。',
  FILE_ARCHIVED: '文件已归档。',
  CREATOR_PERMISSION_LOST: '你已失去这次分享需要的权限。',
  STATE_CONFLICT: '文件或人员权限已改变，请重新核对。',
}

/** 服务端只提供本人发起的单据。若收到其他身份的记录，整页停止展示，不能从中选中撤回对象。 */
async function mine(at: number, signal: AbortSignal) {
  // 不在前端只筛当前页。近期处理的旧申请可能排在全部记录的最后一页。
  const data = await listFileReviews(props.recent ? 'RECENT' : 'MINE', at, size, signal)
  if (data.items.some(row => row.applicant.id !== props.accountId)) throw new Error('账号已变化，请重新登录后核对申请。')
  return data
}

/** 换页或手动刷新都丢弃原确认。撤回后自动刷新时保留这次操作的明确回执。 */
async function refresh(at = page.value, afterWithdraw = false, focus = true) {
  if (busy.value || sending.value) return
  confirming.value = ''
  if (!afterWithdraw) receipt.value = warning.value = ''
  // 换页失败后重试用户刚指定的那一页，避免退回上次成功页而找不到目标记录。
  page.value = at
  const response = await read(async signal => {
    const data = await mine(at, signal)
    const last = Math.max(1, Math.ceil(data.total / size))
    return at > last ? mine(last, signal) : data
  })
  if (lifetime.signal.aborted) return
  if (response) page.value = response.page
  await nextTick()
  if (focus || error.value) (feedback.value ?? heading.value)?.focus()
}
// 从当前页提醒进入时刷新首屏，不打断正在核对的申请撤回。
function refreshReminder() {
  if (!confirming.value) void refresh(1, false, false)
}
defineExpose({ refreshReminder })
onMounted(refreshReminder)

/** 确认与取消时保持键盘位置。第一步将焦点移到取消，防止按住回车直接提交。 */
async function confirm(row: FileReview, show: boolean) {
  if (busy.value || sending.value) return
  confirming.value = show ? row.id : ''
  receipt.value = warning.value = ''
  await nextTick()
  if (!lifetime.signal.aborted) document.getElementById((show ? 'keep-' : 'withdraw-') + row.id)?.focus()
}

/** 撤回只作用于同一页、本人、待审批的原单。超时或并发审批时不能继续显示先前的撤回确认。 */
async function withdraw(row: FileReview) {
  if (busy.value || sending.value || row.id !== confirming.value || row.applicant.id !== props.accountId
    || row.status !== 'PENDING' || !result.value?.items.includes(row)) return
  sending.value = true
  try {
    await withdrawFileReview(row.id, AbortSignal.any([lifetime.signal, AbortSignal.timeout(15_000)]))
    if (lifetime.signal.aborted) return
    receipt.value = row.kind === 'SHARE' ? '分享申请已撤回，没有发出邀请。' : '降级申请已撤回，文件密级未因这次申请改变。'
    emit('noticesChanged')
  } catch (cause) {
    if (lifetime.signal.aborted) return
    if (cause instanceof ApiError && cause.status === 401) return emit('sessionExpired')
    warning.value = cause instanceof ApiError && [403, 404, 409].includes(cause.status)
      ? '无法撤回这份申请，权限或审批状态已改变。请刷新记录核对。'
      : '暂时无法确认是否已撤回。请先刷新记录，核对申请状态。'
    clear()
    confirming.value = ''
    await nextTick()
    feedback.value?.focus()
    return
  } finally {
    sending.value = false
  }
  await refresh(page.value, true)
}
</script>

<template>
  <section class="panel workflow-panel reviews" aria-labelledby="my-reviews-title">
    <div class="bar">
      <h2 id="my-reviews-title" ref="heading" tabindex="-1">分享与密级申请 <small v-if="result">共 {{ result.total }} 条</small></h2>
      <button class="secondary-button" :disabled="busy || sending" @click="refresh()" aria-label="刷新记录">
        <WorkspaceGlyph name="refresh" /><span>刷新<span class="wide">记录</span></span>
      </button>
    </div>
    <p v-if="recent" class="review-filter">近 7 天的处理结果 · 按处理时间排序
      <RouterLink :to="{ query: { tab: 'reviews' } }">查看全部申请</RouterLink>
    </p>
    <div v-if="error || receipt || warning" ref="feedback" tabindex="-1">
      <p v-if="receipt" class="success-notice" role="status">{{ receipt }}</p>
      <p v-if="warning || error" class="notice" role="alert">{{ warning || error }}</p>
    </div>
    <p v-if="busy" role="status">正在读取申请…</p>
    <template v-else-if="result?.items.length">
      <p v-if="!recent">这里只显示你提交的分享和降级申请。待审批时可以撤回。时间均为上海时间。</p>
      <p v-else>只显示你发起的分享和降级申请。时间均为上海时间。</p>
      <ul class="workflow-list">
        <li v-for="row in result.items" :key="row.id">
          <div class="facts">
            <div class="summary">
              <strong>{{ row.fileName }} · 第 {{ row.versionNumber }} 版</strong>
              <span class="state" :data-state="row.status">{{ row.status === 'EXPIRED' ? '已到期' : requestStateText(row.status) }}</span>
            </div>
            <template v-if="row.kind === 'SHARE'">
              <span>机密分享 · {{ row.permission === 'DOWNLOAD' ? '允许下载' : '仅预览' }} · {{ row.passwordRequired ? '需口令' : '无需口令' }}</span>
              <p>收件人　{{ row.invitees.map(memberLabel).join('、') }}</p>
              <p v-if="row.expiresAt">截止 {{ displayTime(row.expiresAt) }} · {{ row.maxAccessCount ? '共可领取 ' + row.maxAccessCount + ' 次' : '不限领取次数' }}</p>
            </template>
            <span v-else-if="row.targetLevel">降级申请 · 从{{ securityLevelNames[row.securityLevel] }}降至{{ securityLevelNames[row.targetLevel] }}</span>
            <p v-if="row.status === 'REJECTED'" class="reason">驳回原因　{{ row.comment }}</p>
            <p v-else-if="row.status === 'CLOSED'">{{ closeReasons[row.comment ?? ''] ?? '申请条件已变化，原申请已关闭。' }}</p>
            <p v-else-if="row.status === 'EXPIRED'">审批前已过分享截止时间，未发出邀请。</p>
            <p v-else-if="row.kind === 'SHARE' && row.status === 'PENDING'">批准后才会发出站内邀请。</p>
            <p v-else-if="row.kind === 'SHARE' && row.status === 'APPROVED'">批准时已发出邀请。
              <RouterLink v-if="showShares && row.shareId" :to="{ name: 'shares', query: { manage: row.shareId } }">查看或撤销已发出的分享</RouterLink>
            </p>
            <small>提交于 {{ displayTime(row.createdAt) }}<template v-if="row.decidedAt"> · 处理于 {{ displayTime(row.decidedAt) }}</template></small>
            <details>
              <summary>申请详情</summary>
              <p>{{ row.kind === 'SHARE' ? '分享用途' : '降级理由' }}　{{ row.reason }}</p>
              <p v-if="row.kind === 'SHARE'">{{ row.watermark ? '预览时添加水印' : '预览时不加水印' }}</p>
              <p v-if="row.status === 'APPROVED' && row.comment">审批意见　{{ row.comment }}</p>
              <small>申请编号 <code>{{ row.id }}</code></small>
              <small v-if="row.shareId">分享编号 <code>{{ row.shareId }}</code></small>
            </details>
          </div>
          <button v-if="row.status === 'PENDING' && !confirming" class="secondary-button" :id="'withdraw-' + row.id"
            :disabled="sending" :aria-label="'撤回申请，' + row.fileName + '，第 ' + row.versionNumber + ' 版'"
            @click="confirm(row, true)">撤回申请</button>
          <div v-if="confirming === row.id" class="confirm">
            <p>{{ row.kind === 'SHARE' ? '撤回这次分享申请？撤回后不会向以上收件人发出邀请。' : '撤回这次降级申请？撤回后这次申请不再调整密级。' }}</p>
            <div class="workflow-actions">
              <button class="secondary-button" :id="'keep-' + row.id" :disabled="sending" @click="confirm(row, false)">取消</button>
              <button class="secondary-button" :disabled="sending" @click="withdraw(row)">确认撤回申请</button>
            </div>
          </div>
        </li>
      </ul>
      <div v-if="result.total > size" class="workflow-actions" aria-label="申请记录分页">
        <span>第 {{ page }} / {{ Math.ceil(result.total / size) }} 页</span>
        <button class="secondary-button" :disabled="sending || page === 1" @click="refresh(page - 1)">上一页</button>
        <button class="secondary-button" :disabled="sending || page * size >= result.total" @click="refresh(page + 1)">下一页</button>
      </div>
    </template>
    <p v-else-if="result && recent">近 7 天没有新的处理结果。</p>
    <p v-else-if="result">还没有申请。可从文件详情提交机密分享或降低密级的申请。</p>
  </section>
</template>

<style scoped>
.review-filter { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 14px; }
.review-filter a { display: inline-flex; align-items: center; min-height: 44px; }
.reviews { min-width: 0; grid-template-columns: minmax(0, 1fr); overflow-wrap: anywhere; }
.bar, .summary { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 14px; justify-content: space-between; }
.bar h2 small { font-size: .8rem; color: var(--muted); font-weight: 400; margin-left: 6px; }
.reviews li { align-items: flex-start; gap: 14px; padding-block: 16px; }
.facts { flex: 1 1 20rem; min-width: 0; display: grid; gap: 5px; line-height: 1.5; }
.facts p { font-size: .86rem; }
.state { color: var(--muted); }
.state[data-state='PENDING'] { color: var(--amber); }
.state[data-state='APPROVED'] { color: var(--accent); }
.state[data-state='REJECTED'], .facts .reason { color: var(--danger); }
.reviews summary { color: var(--link); padding-block: 8px; font-size: .84rem; }
.reviews code { user-select: all; }
.reviews details small { display: block; margin-top: 6px; }
.confirm { width: 100%; border: 1px solid var(--amber); border-radius: 8px; padding: 12px; display: grid; gap: 10px; }
.reviews .workflow-actions span { color: var(--muted); margin-right: auto; }
@media (max-width: 520px) {
  .bar .wide { display: none; }
  .bar { column-gap: 6px; }
  .reviews button, .reviews summary, .reviews a { min-height: 44px; }
  .reviews summary { padding-block: 12px; }
  .reviews a { display: flex; align-items: center; }
  .reviews .workflow-actions span { flex-basis: 100%; }
  .reviews li > button { width: 100%; }
  .reviews .workflow-actions button { flex: 1; }
}
</style>
