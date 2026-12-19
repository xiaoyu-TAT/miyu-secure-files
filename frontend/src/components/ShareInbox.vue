<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError, api, errorMessage, inspectShare, readShare, redeemShare } from '../api/workflow'
import { displayTime } from './workflowLabels'
import type { Capabilities, ShareAccess, ShareEntry } from '../api/workflow'

/** 收件页先核验邀请，再由本人领取凭证，最后分别请求预览页或附件。普通文件授权不在此处复用。 */
const props = defineProps<{
  linkToken: string  // 从邀请地址片段取得的标识，用于检查邀请和领取访问凭证
}>()
const emit = defineEmits<{ sessionExpired: [] }>()
const entry = ref<ShareEntry>()
const access = ref<ShareAccess>()
const attachmentOnly = ref<string[]>([])
const password = ref('')
const preview = ref('')
const page = ref(1)
const total = ref(1)
const busy = ref(false)
const message = ref('')
const status = ref('')
let active = true
const retryable = ref(false)
const claimEnd = ref(0)
let expiryTimer: number | undefined

/** 临时凭证与邀请是两个期限。额度为零时不能再领取，提示用户联系分享人，避免死按钮。 */
function endClaim(endedOnTime: boolean) {
  const claim = access.value
  const invitation = entry.value
  window.clearTimeout(expiryTimer)
  clearPreview()
  access.value = undefined
  status.value = ''
  password.value = ''
  if (endedOnTime && invitation?.expiresAt && claim?.validUntil &&
      Date.parse(claim.validUntil) >= Date.parse(invitation.expiresAt)) {
    entry.value = undefined
    message.value = '分享邀请已到期。请联系分享人重新创建邀请。'
  } else if (invitation?.remainingClaims === 0) {
    entry.value = undefined
    message.value = '本次访问已结束，领取次数已用尽。请联系分享人重新创建邀请。'
  } else {
    // 异常退出也可能源自会话变动。原邀请是否仍能使用由服务再次验证，不能自动替用户扣次。
    message.value = endedOnTime ? '本次访问已到期。需要继续时请重新领取。' : '本次访问凭证已失效。需要继续时请重新领取。'
  }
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

onBeforeUnmount(() => {
  active = false
  window.clearTimeout(expiryTimer)
  document.removeEventListener('visibilitychange', checkDeadline)
  clearPreview()
})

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
      if (error instanceof ApiError && ['SHARE_UNAVAILABLE', 'SHARE_INVITATION_REVOKED',
        'SHARE_AUDIENCE_DENIED'].includes(error.code)) {
        access.value = undefined
        window.clearTimeout(expiryTimer)
        entry.value = undefined
      }
      message.value = errorMessage(error)
    }
  } finally { busy.value = false }
}

// 打开页面只读邀请状态和格式限制。把正式领取留给用户确认，避免刷新页面消耗领取次数。
function inspect() {
  if (!props.linkToken) {
    message.value = '邀请入口不完整，请使用分享人发送的完整链接。'
    return
  }
  return run(async () => {
    retryable.value = false
    try {
      const [inspected, limits] = await Promise.all([inspectShare(props.linkToken), api<Capabilities>('/file-capabilities')])
      if (!active) return
      entry.value = inspected
      attachmentOnly.value = limits.attachmentOnlyExtensions
    } catch (error) {
      retryable.value = !(error instanceof ApiError) || error.status >= 500
      throw error
    }
  })
}
onMounted(() => {
  document.addEventListener('visibilitychange', checkDeadline)
  void inspect()
})

/** 由用户明确发起领取，成功后保存短期凭证。无论结果如何都清空输入的分享口令。 */
function open() {
  return run(async () => {
    try {
      const claimed = await redeemShare(props.linkToken, password.value)
      if (!active) return
      access.value = claimed
      if (entry.value) entry.value.remainingClaims = claimed.remainingClaims
      window.clearTimeout(expiryTimer)
      // 绝对时间只用于展示。本次有效秒数由服务器计算，不受本机时区不同的影响。
      claimEnd.value = Date.now() + claimed.expiresIn * 1000
      expiryTimer = window.setTimeout(checkDeadline, claimed.expiresIn * 1000 + 20)
    }
    finally { password.value = '' }
  })
}

/** 指定预览或下载并提交本轮凭证。预览采用接口返回的实际页码，附件下载单独创建并回收临时地址。 */
function read(mode: 'preview' | 'download', requested = 1) {
  checkDeadline()
  if (!access.value) return
  const { accessTicket, fileName } = access.value
  return run(async () => {
    const result = await readShare(props.linkToken, accessTicket, mode, requested)
    checkDeadline()
    if (!active || !access.value || access.value.accessTicket !== accessTicket) return
    if (mode === 'preview') {
      clearPreview()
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
  <header class="page-intro"><h1>{{ access?.fileName ?? '接收文件分享' }}</h1></header>
  <section class="panel workflow-panel" aria-label="受邀分享">
    <p v-if="busy" role="status">正在验证分享…</p>
    <p v-if="message" class="notice" role="alert">{{ message }}</p>
    <p v-if="status" class="success-notice" role="status">{{ status }}</p>
    <button v-if="retryable" class="secondary-button" :disabled="busy" @click="inspect">重新检查邀请</button>
    <p v-if="entry?.expiresAt" class="muted">邀请截止 {{ displayTime(entry.expiresAt) }}（上海时间）</p>
    <p v-if="entry?.remainingClaims != null" class="muted">上次核对时剩余 {{ entry.remainingClaims }} 次领取机会，所有收件人共用。</p>
    <form v-if="entry && !access" @submit.prevent="open">
      <p>每次成功领取占用一次领取机会。口令错误、预览和下载均不消耗领取次数。</p>
      <label v-if="entry.passwordRequired">分享口令<input v-model="password" type="password" autocomplete="off" maxlength="64" required /></label>
      <button class="primary-button" :disabled="busy || entry.remainingClaims === 0">领取访问权限</button>
    </form>
    <template v-if="access">
      <p v-if="access.validUntil">本次访问可用至 {{ displayTime(access.validUntil) }}（上海时间）。已领取的凭证不受次数用尽影响。</p>
      <p>{{ access.permission === 'DOWNLOAD' ? '允许下载' : '仅预览' }}</p>
      <div class="workflow-actions">
        <button v-if="!attachmentOnly.includes(access.fileName.split('.').at(-1)?.toLowerCase() ?? '')"
          class="secondary-button" :disabled="busy" @click="read('preview')">预览分享文件</button>
        <p v-else class="muted">此格式仅提供附件下载。</p>
        <button v-if="access.permission === 'DOWNLOAD'" class="primary-button" :disabled="busy"
          @click="read('download')">下载分享文件</button>
      </div>
      <img v-if="preview" :src="preview" class="preview-image" alt="分享文件预览" />
      <div v-if="preview && total > 1" class="workflow-actions" aria-label="分享预览分页">
        <button class="secondary-button" :disabled="busy || page <= 1" @click="read('preview', page - 1)">上一页</button>
        <span>第 {{ page }} / {{ total }} 页</span>
        <button class="secondary-button" :disabled="busy || page >= total" @click="read('preview', page + 1)">下一页</button>
      </div>
    </template>
  </section>
</template>
