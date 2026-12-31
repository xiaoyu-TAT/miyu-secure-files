<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError, api, errorMessage, inspectShare, isBusinessId, readShare, redeemShare } from '../api/workflow'
import DocumentPreview from './DocumentPreview.vue'
import { displayTime } from './workflowLabels'
import type { InvitationNotice } from '../api/shareReviews'
import type { Capabilities, ShareAccess, ShareEntry } from '../api/workflow'

/** 收件页先核验邀请，再由本人领取凭证，最后分别请求预览页或附件。普通文件授权不在此处复用。 */
const props = defineProps<{
  linkToken?: string         // 仅供原始链接入口使用，取自邀请地址片段
  invitation?: InvitationNotice // 仅供站内列表使用，不能从地址栏传入分享编号
}>()
const emit = defineEmits<{ sessionExpired: []; noticesChanged: [] }>()
// 上层按账号和入口重新挂载本组件。固定这次领取的对象，防止旧请求把凭证交给另一条邀请。
// 站内编号不是秘密，也不能拼成可转发的 /s 地址。服务端仍逐次核对登录账号和授权。
const locator = props.invitation
  ? (!props.linkToken && isBusinessId(props.invitation.shareId) ? 'inbox.' + props.invitation.shareId : '')
  : (props.linkToken && !props.linkToken.startsWith('inbox.') ? props.linkToken : '')
const entry = ref<ShareEntry>()
const access = ref<ShareAccess>()
const attachmentOnly = ref<string[]>([])
const password = ref('')
const passwordField = ref<HTMLInputElement>()
const retryButton = ref<HTMLButtonElement>()
const recheckNotice = ref<HTMLElement>()
const previewTrigger = ref<HTMLButtonElement>()
const claimState = ref<HTMLElement>()
const preview = ref('')
const page = ref(1)
const total = ref(1)
const busy = ref(false)
const message = ref('')
const status = ref('')
let active = true
const retryable = ref(false)
// 请求中断后，核对只能读到整条邀请的余量。其他人也可能已经领取，不能据此推断本人上次是否扣次。
const unconfirmed = ref(false)
const lifetime = new AbortController()
const claimEnd = ref(0)
let expiryTimer: number | undefined

/**
 * 本次访问、邀请和文件保留期分别计时。领取前的检查给出当时可领取的最晚时刻，
 * 之后所有者仍可更改保留期。即便有剩余次数，也不能仅凭旧快照承诺还能再领。
 * 本次访问结束就移除领取表单。用户主动只读核对成功后，才决定是否再领一次。
 */
function endClaim(endedOnTime: boolean) {
  const claim = access.value
  const invitation = entry.value
  window.clearTimeout(expiryTimer)
  clearPreview()
  access.value = undefined
  status.value = ''
  password.value = ''
  entry.value = undefined
  if (invitation?.remainingClaims === 0) {
    message.value = '本次访问已结束，领取次数已用尽。请联系分享人核对。'
    return
  }
  // 只比较两次服务端回执，不根据浏览器时钟推断已撤销或已归档。
  const atLimit = endedOnTime && invitation?.expiresAt && claim?.validUntil &&
    Date.parse(claim.validUntil) >= Date.parse(invitation.expiresAt)
  const reason = atLimit ? '已到上次核对的领取截止时间。' : endedOnTime ? '本次访问已到期。' : '本次访问已失效。'
  message.value = reason + '请重新检查邀请，确认是否还能领取。检查不扣次数。'
  retryable.value = true
}

/** 浏览器恢复可见时也核对截止时间。仅清理本地状态，不自动兑换。 */
function checkDeadline() {
  if (access.value && Date.now() >= claimEnd.value) endClaim(true)
}

/** 换页、失权和离开时释放临时预览地址，避免继续保留旧图片。 */
function clearPreview() {
  if (preview.value) URL.revokeObjectURL(preview.value)
  preview.value = ''
}

function closePreview() {
  clearPreview()
  previewTrigger.value?.focus()
}

onBeforeUnmount(() => {
  active = false
  lifetime.abort()
  password.value = ''
  access.value = entry.value = undefined
  window.clearTimeout(expiryTimer)
  document.removeEventListener('visibilitychange', checkDeadline)
  clearPreview()
})

/** 服务端核实的邀请终态与本地一次访问结束分开。只在明确到期或耗尽时建议重新创建。 */
function stopInvitation(error: ApiError) {
  emit('noticesChanged')
  access.value = entry.value = undefined
  window.clearTimeout(expiryTimer)
  password.value = ''
  unconfirmed.value = retryable.value = false
  if (error.status === 410 && error.code === 'SHARE_UNAVAILABLE') {
    // 保留期刚到时归档任务可能尚未完成。只有服务端明确确认归档，才展示这一原因。
    if (error.details?.status === 'REVOKED' && error.details.reasonCode === 'FILE_ARCHIVED') {
      return '文件已归档，无法再领取或打开。'
    }
    if (error.details?.status === 'UNAVAILABLE') return '目前无法领取或打开，请联系分享人核对文件状态。'
    if (error.details?.status === 'EXPIRED') return '分享已到期。请联系分享人重新创建邀请。'
    if (error.details?.status === 'EXHAUSTED') return '分享领取次数已用尽。请联系分享人重新创建邀请。'
  }
  return errorMessage(error)
}

/** 区分企业登录失效与短期凭证失效。前者回到登录页，后者由收件人决定是否重新领取。 */
async function run(task: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  message.value = ''
  status.value = ''
  try { await task() }
  catch (error) {
    if (!active) return
    if (error instanceof ApiError && error.status === 401 && error.code !== 'INVALID_SHARE_TICKET') {
      emit('sessionExpired')
    } else if (error instanceof ApiError && error.code === 'INVALID_SHARE_TICKET') {
      if (access.value) endClaim(false)
    } else {
      // 失权时清除上一次预览。分享凭证只存在于当前已登录收件页的内存中。
      clearPreview()
      if (error instanceof ApiError && (error.status === 404 || ['SHARE_UNAVAILABLE', 'SHARE_INVITATION_REVOKED',
        'SHARE_AUDIENCE_DENIED'].includes(error.code))) message.value = stopInvitation(error)
      else message.value = error instanceof ApiError ? errorMessage(error) : '暂时无法读取分享，请检查连接后重试。'
    }
  } finally { busy.value = false }
}

/** 无限制时余量为空。接口允许旧响应省略时间和余量，给出时须能安全展示。 */
function validTerms(claims?: number | null, until?: string) {
  return (claims == null || (Number.isSafeInteger(claims) && claims >= 0))
    && (until === undefined || (typeof until === 'string' && Number.isFinite(Date.parse(until))))
}

/** 领取成功才会签发最长五分钟的凭证。回执不完整时不渲染文件名、不开放读取，也不重发领取请求。 */
function usableClaim(result: ShareAccess) {
  return result && typeof result.accessTicket === 'string' && !!result.accessTicket.trim()
    && typeof result.fileName === 'string' && !!result.fileName.trim()
    && Number.isInteger(result.expiresIn) && result.expiresIn >= 1 && result.expiresIn <= 300
    && (result.permission === 'PREVIEW' || result.permission === 'DOWNLOAD') && typeof result.watermark === 'boolean'
    && validTerms(result.remainingClaims, result.validUntil)
}

// 打开页面只读邀请状态和格式限制。把正式领取留给用户确认，避免刷新页面消耗领取次数。
async function inspect() {
  if (!locator) {
    message.value = '邀请入口不完整，请使用分享人发送的完整链接。'
    return
  }
  const checking = unconfirmed.value
  await run(async () => {
    retryable.value = false
    try {
      const signal = AbortSignal.any([lifetime.signal, AbortSignal.timeout(15_000)])
      const [inspected, limits] = await Promise.all([inspectShare(locator, signal), api<Capabilities>('/file-capabilities', { signal })])
      if (!active) return
      if (inspected?.status !== 'ACTIVE' || inspected.audience !== 'INVITED' || typeof inspected.passwordRequired !== 'boolean'
        || !validTerms(inspected.remainingClaims, inspected.expiresAt) || !Array.isArray(limits?.attachmentOnlyExtensions)) {
        throw new Error('邀请信息不完整')
      }
      attachmentOnly.value = limits.attachmentOnlyExtensions
      entry.value = inspected
      if (inspected.remainingClaims === 0) unconfirmed.value = false
    } catch (error) {
      // 待核对时，临时查询失败不能让用户只剩一个无法操作的提示。明确失效时由 stopInvitation 关闭入口。
      retryable.value = unconfirmed.value || !(error instanceof ApiError) || error.status >= 500 || [408, 429].includes(error.status)
      throw error
    }
  })
  // 核对按钮会消失。先读清结果，避免键盘连续按下回车时把核对动作变成再次扣次的领取。
  if (checking && active) await nextTick(() => (retryButton.value ?? recheckNotice.value)?.focus())
}
onMounted(() => {
  document.addEventListener('visibilitychange', checkDeadline)
  void inspect()
})

/** 由用户明确发起领取，成功后保存短期凭证。无论结果如何都清空输入的分享口令。 */
async function open() {
  if (!entry.value || entry.value.remainingClaims === 0 || access.value) return
  await run(async () => {
    try {
      const claimed = await redeemShare(locator, password.value,
        AbortSignal.any([lifetime.signal, AbortSignal.timeout(15_000)]))
      if (!active) return
      if (!usableClaim(claimed) || (props.invitation && props.invitation.permission !== claimed.permission)) {
        throw new Error('领取回执不完整')
      }
      unconfirmed.value = false
      access.value = claimed
      emit('noticesChanged')
      if (entry.value) entry.value.remainingClaims = claimed.remainingClaims
      window.clearTimeout(expiryTimer)
      // 绝对时间只用于展示。本次有效秒数由服务器计算，不受本机时区不同的影响。
      claimEnd.value = Date.now() + claimed.expiresIn * 1000
      expiryTimer = window.setTimeout(checkDeadline, claimed.expiresIn * 1000 + 20)
    } catch (cause) {
      if (!active) return
      // 明确的口令错误不会扣次。登录失效、邀请终止等业务拒绝由 run 统一处理。
      if (cause instanceof ApiError && cause.status === 403 && cause.code === 'SHARE_PASSWORD_INVALID') {
        message.value = '分享口令有误。本次未扣领取次数，请核对口令后重试。'
        return
      }
      if (cause instanceof ApiError && (cause.status === 401 ||
        (cause.status < 500 && cause.status !== 408 && cause.code !== 'HTTP_ERROR'))) throw cause
      // 写入可能先于响应丢失。丢弃上次读取的共享余量，下一步只能核对邀请，不推断是否已经扣次。
      entry.value = undefined
      unconfirmed.value = retryable.value = true
      emit('noticesChanged')
    } finally { password.value = '' }
  })
  // 成功时领取按钮已移除，焦点移到本次范围与到期时间，避免按住回车立即下载。
  if (active) await nextTick(() => (claimState.value ?? retryButton.value ?? passwordField.value)?.focus())
}

/** 指定预览或下载并提交本轮凭证。预览采用接口返回的实际页码，附件下载单独创建并回收临时地址。 */
function read(mode: 'preview' | 'download', requested = 1) {
  checkDeadline()
  if (!access.value) return
  const { accessTicket, fileName } = access.value
  return run(async () => {
    // 翻页及手动重新预览时先收起旧图，过期、断线或迟到响应都不能留下上一页。
    if (mode === 'preview') clearPreview()
    const result = await readShare(locator, accessTicket, mode, requested, lifetime.signal)
    checkDeadline()
    if (!active || !access.value || access.value.accessTicket !== accessTicket) return
    if (mode === 'preview') {
      preview.value = URL.createObjectURL(result.blob)
      page.value = result.page
      total.value = result.total
    } else {
      const url = URL.createObjectURL(result.blob)
      const link = document.createElement('a')
      link.href = url
      link.download = fileName
      link.click()
      window.setTimeout(() => URL.revokeObjectURL(url), 1000)
      status.value = '附件下载已开始。'
    }
  })
}
</script>

<template>
  <header v-if="!invitation" class="page-intro"><h1>{{ access?.fileName ?? '接收文件分享' }}</h1></header>
  <section class="panel workflow-panel claim-panel" aria-label="受邀分享">
    <h2 v-if="invitation">{{ access?.fileName ?? '领取文件' }}</h2>
    <p v-if="busy" role="status">正在验证分享…</p>
    <p v-if="message" class="notice" role="alert">{{ message }}</p>
    <p v-if="status" class="success-notice" role="status">{{ status }}</p>
    <p v-if="unconfirmed" ref="recheckNotice" tabindex="-1" class="notice" role="alert">{{ entry
      ? '上次领取结果仍未确认。核对只更新邀请信息，再次领取成功会另计一次。'
      : '暂时无法确认是否已领取，可能已用去一次机会。请先核对邀请，核对不扣次数。' }}</p>
    <button v-if="retryable" ref="retryButton" class="secondary-button" :disabled="busy" @click="inspect">
      {{ unconfirmed ? '核对邀请' : '重新检查邀请' }}
    </button>
    <p v-if="access" ref="claimState" tabindex="-1" class="claim-state" role="status">
      <strong>{{ access.permission === 'DOWNLOAD' ? '允许下载' : '仅预览' }}</strong>
      <span v-if="access.validUntil">本次访问可用至 <time :datetime="access.validUntil">{{ displayTime(access.validUntil) }}</time>（上海时间）</span>
    </p>
    <p v-if="entry?.expiresAt" class="muted">领取截止 <time :datetime="entry.expiresAt">{{ displayTime(entry.expiresAt) }}</time>（上海时间）</p>
    <p v-if="entry?.remainingClaims != null" class="muted">上次核对时剩余 {{ entry.remainingClaims }} 次领取机会，所有收件人共用。</p>
    <p v-if="entry?.remainingClaims === 0" class="notice">
      {{ access ? '不能再领取。本次访问在有效期内仍可使用。' : '领取次数已用尽。请联系分享人重新创建邀请。' }}
    </p>
    <form v-if="entry && !access && entry.remainingClaims !== 0" @submit.prevent="open">
      <p>请使用自己的受邀账号。每次领取成功计一次，口令错误、预览和下载不扣次数。</p>
      <p v-if="entry.passwordRequired" class="muted">请向分享人单独索取口令。</p>
      <label v-if="entry.passwordRequired">分享口令<input ref="passwordField" v-model="password" type="password" :disabled="busy"
        autocomplete="off" maxlength="64" required /></label>
      <button class="primary-button" :disabled="busy">领取访问权限</button>
    </form>
    <template v-if="access">
      <p v-if="invitation">离开此页会结束本次访问。再次领取会另计一次。</p>
      <div class="workflow-actions">
        <button v-if="!attachmentOnly.includes(access.fileName.split('.').at(-1)?.toLowerCase() ?? '')"
          ref="previewTrigger" class="secondary-button" :disabled="busy" @click="read('preview')">预览分享文件</button>
        <p v-else class="muted">此格式仅提供附件下载。</p>
        <button v-if="access.permission === 'DOWNLOAD'" class="primary-button" :disabled="busy"
          @click="read('download')">下载分享文件</button>
      </div>
      <DocumentPreview :image="preview" alt="分享文件预览" :page="page" :total="total" :busy="busy"
        @turn="read('preview', $event)" @close="closePreview" />
    </template>
  </section>
</template>

<style scoped>
.claim-panel { min-width: 0; grid-template-columns: minmax(0, 1fr); overflow-wrap: anywhere; }
.claim-state { display: flex; flex-wrap: wrap; align-items: baseline; gap: 4px 14px; }
.claim-state strong { color: var(--text); }
@media (max-width: 520px) {
  .workflow-actions button { flex: 1 1 auto; min-height: 44px; }
}
</style>
