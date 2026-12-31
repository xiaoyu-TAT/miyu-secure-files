<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { dateInput, displayTime, memberLabel, requestStateText, shanghaiInstant } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'
import { RouterLink } from 'vue-router'
import { api, ApiError, createShare, errorMessage, isBusinessId, revokeShare } from '../api/workflow'
import { createShareReview, listFileReviews } from '../api/shareReviews'
import type { FileReview } from '../api/shareReviews'
import type { Capabilities, FileView, Page, Share, ShareInput, SharePermission, User } from '../api/workflow'

// 公开、内部文件可直接发邀请。机密文件只提交分享申请，审批通过后由服务端通知收件人。
// 与直接授权分开。进入表单时冻结版本与密级，后续状态变化不会自动切换提交入口。
const props = defineProps<{
  accountId: string;   // 用于把本标签页的未决操作与其他登录账号隔开
  file: FileView;      // 待分享文件及本账号当前可用的操作
  showShares: boolean  // 当前账号是否有分享管理入口
}>()
const emit = defineEmits<{ sessionExpired: []; stale: []; noticesChanged: [] }>()
const expire = () => emit('sessionExpired')
const { data: limits, error: policyError, read: readPolicy, clear: clearPolicy } = useWorkspaceRead<Capabilities>(expire)
const { data: members, busy: searching, error: lookupError, read: readMembers, clear: clearMembers } = useWorkspaceRead<User[]>(expire)
const selected = ref<User[]>([])
const choices = computed(() => members.value?.filter(member => member.id !== props.accountId))
const needsReview = computed(() => props.file.securityLevel === 'CONFIDENTIAL')
const originalLevel = ref('')
const reason = ref('')
const requiresPassword = ref(false)
const submitted = ref<FileReview['status']>()
const reviewText = computed(() => submitted.value === 'EXPIRED' ? '已到期' : requestStateText(submitted.value ?? ''))
const query = ref('')
const permission = ref<SharePermission>(props.file.previewAvailable ? 'PREVIEW' : 'DOWNLOAD')
// 创建下载邀请时，创建者需同时拥有查看和下载能力。提交后服务端还会核对最新授权。
const canDownload = computed(() => props.file.permissions.includes('VIEW') && props.file.permissions.includes('DOWNLOAD'))
const expiry = ref(dateInput(new Date(Date.now() + 86400000)))
const maximumExpiry = computed(() => limits.value && dateInput(new Date(Date.now() + limits.value.shareMaxDays * 86400000)))
// 系统日期控件可能显示为月/日/年和上下午。提交前再按上海时间明确显示一次日期，避免跨时区误读。
const expiryText = computed(() => {
  try { return displayTime(shanghaiInstant(expiry.value).toISOString()) }
  catch { return '' }
})
const accessCount = ref<number | ''>('')
const password = ref('')
const watermark = ref(true)
const url = ref('')
const linkField = ref<HTMLInputElement>()
const recipients = ref('')
const error = ref('')
const status = ref('')
const busy = ref(false)
const request = new AbortController()
onBeforeUnmount(() => request.abort())
const version = ref('')
const versionNumber = ref<number | null>(null)
const pending = ref('')
type Channel = 'review' | 'direct' | 'both'
const pendingChannel = ref<Channel>('direct')
const knownId = ref('')
const currentChannel = computed(() => needsReview.value ? 'review' : 'direct')
// 旧标签页只记录了首次入口。重开时密级已变，也要检查另一条路径。
// 由服务端明确指出原申请或邀请编号后，只能核对这一条，不能拿不同类型的编号相互替代。
const lookupChannel = computed<Channel>(() => !knownId.value && pendingChannel.value !== currentChannel.value
  ? 'both' : pendingChannel.value)
const found = ref<Pick<Share, 'id' | 'status'>>()
const absent = ref(false)
const confirming = ref(false)
const delivery = ref<HTMLElement>()
const checkButton = ref<HTMLButtonElement>()
const closed = computed(() => found.value?.status === 'REVOKED' || found.value?.status === 'EXPIRED')

// 只记发起者在此文件上未决的操作编号。重新加载后仍需经服务端按当前会话核对。
// 存储不可用时，本页仍可处理超时。任何情况下都不保存表单、口令、链接或访问凭证。
const suffix = props.accountId + '.' + props.file.id
const keys = {
  both: 'miyu.pendingShareBoth.' + suffix,
  review: 'miyu.pendingShareReview.' + suffix,
  direct: 'miyu.pendingShare.' + suffix,
}
try {
  // 密级可能再次变回原值。用户跨入口重填后，刷新仍需记得这次操作涉及两个入口。
  for (const channel of ['both', 'review', 'direct'] as const) {
    const saved = sessionStorage.getItem(keys[channel])
    if (isBusinessId(saved)) {
      pending.value = saved
      pendingChannel.value = channel
      break
    }
  }
} catch { /* 隐私模式可能不允许标签页存储。 */ }

function remember(operation: string, channel = pendingChannel.value) {
  try {
    // 先写入新标记再清旧标记。仅清除本次操作，不能误删同账号同文件的其他操作。
    if (operation) sessionStorage.setItem(keys[channel], operation)
    for (const key of Object.values(keys)) {
      if ((!operation || key !== keys[channel]) && sessionStorage.getItem(key) === pending.value) {
        sessionStorage.removeItem(key)
      }
    }
  } catch { /* 保留内存中的核对入口。 */ }
  pending.value = operation
  pendingChannel.value = channel
  knownId.value = ''
  found.value = undefined
  absent.value = confirming.value = false
}

/** 防止创建和目录操作重复提交。会话失效通知工作台，其他错误保留在表单旁。 */
async function run(task: () => Promise<void>, failureHint?: string) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await task() }
  catch (failure) {
    if (request.signal.aborted) return
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    else error.value = failureHint ?? errorMessage(failure)
  } finally { busy.value = false }
}

/** 两个资源可独立恢复。目录失败不会丢失已取到的策略，缺少策略时禁止创建。 */
function searchMembers() {
  return readMembers(signal => api<User[]>('/directory/users?q=' + encodeURIComponent(query.value.trim()), { signal }))
}
function loadPolicy() {
  return readPolicy(signal => api<Capabilities>('/file-capabilities', { signal }))
}
const editing = ref(false)
const setupButton = ref<HTMLButtonElement>()
const searchInput = ref<HTMLInputElement>()
const allowed = computed(() => ['PUBLIC', 'INTERNAL', 'CONFIDENTIAL'].includes(props.file.securityLevel)
  && props.file.permissions.includes('SHARE') && props.file.permissions.includes('VIEW')
  && props.file.integrityStatus !== 'FAILED' && (props.file.previewAvailable || canDownload.value))

/** 只在用户选择设置邀请时读取目录和策略。列表的分享快捷入口也调用本方法。 */
function begin(focus = false, retry = false) {
  if (editing.value || !allowed.value || url.value || submitted.value || (pending.value && (!retry || !absent.value))) return
  originalLevel.value = props.file.securityLevel
  // 锁定打开表单时看到的版本。即使外部详情更新，也不能把选中的收件人自动套用到新版。
  version.value = props.file.currentVersionId
  versionNumber.value = props.file.versionNumber
  if (!isBusinessId(version.value) || !versionNumber.value) {
    error.value = '无法核对文件版本，请刷新文件详情。'
    return
  }
  error.value = status.value = ''
  editing.value = true
  expiry.value = dateInput(new Date(Date.now() + 86400000))
  void loadPolicy()
  void searchMembers()
  if (focus) void nextTick(() => searchInput.value?.focus())
}
defineExpose({ begin })

/** 取消和开始下一次交付都要重置收件人、次数与口令，不把上一份邀请的范围带到下一份。 */
function reset(another = false) {
  if (busy.value) return
  clearEditor()
  submitted.value = undefined
  requiresPassword.value = false
  recipients.value = status.value = error.value = url.value = ''
  if (another) begin(true)
  else void nextTick(() => (pending.value ? checkButton.value : setupButton.value)?.focus())
}

/** 只保留核对所需的操作编号。即使提交结果不明，也不保留口令供重发。 */
function clearEditor() {
  editing.value = false
  clearMembers()
  clearPolicy()
  query.value = password.value = reason.value = ''
  selected.value = []
  permission.value = props.file.previewAvailable ? 'PREVIEW' : 'DOWNLOAD'
  watermark.value = true
  accessCount.value = ''
}

/** 按账号编号选择或移除一个收件人，避免姓名相同的账号相互覆盖。 */
function toggle(member: User) {
  selected.value = selected.value.some((item) => item.id === member.id)
    ? selected.value.filter((item) => item.id !== member.id) : [...selected.value, member]
}

/** 核对收件人和截止时间，再按需要附上领取上限与口令。返回后展示本次邀请的交付信息。 */
async function create() {
  if (busy.value) return
  await run(async () => {
    if (!limits.value || lookupError.value || searching.value) return
    const deadline = shanghaiInstant(expiry.value)
    if (!selected.value.length || Number.isNaN(deadline.getTime())) {
      error.value = '请选择收件人并填写有效期。'
      return
    }
    if (!editing.value || !allowed.value || originalLevel.value !== props.file.securityLevel
      || version.value !== props.file.currentVersionId) {
      clearEditor()
      return emit('stale')
    }
    const review = needsReview.value
    const purpose = reason.value.trim()
    if (review && !purpose) {
      error.value = '请说明收件人需要这份文件做什么。'
      return
    }
    if (deadline.getTime() <= Date.now()) {
      error.value = '截止时间已过，请重新选择。'
      return
    }
    // 明确新建才产生新编号。若此前查询为空且操作者决定重新填写，仍使用原编号兜底。
    const retry = !!pending.value
    const operationId = pending.value || crypto.randomUUID()
    // 先记录两个可能的落库位置，再发出重填请求。中途关页时保留的仍只有同一个操作编号。
    remember(operationId, retry ? lookupChannel.value : currentChannel.value)
    const recipientNames = selected.value.map(memberLabel).join('、')
    try {
      const input: ShareInput = { fileId: props.file.id, audience: 'INVITED',
        expectedCurrentVersionId: version.value, operationId,
        inviteeIds: selected.value.map((member) => member.id), permission: permission.value,
        expiresAt: deadline.toISOString(), watermark: watermark.value,
        ...(accessCount.value !== '' ? { maxAccessCount: accessCount.value } : {}),
        ...(password.value ? { password: password.value } : {}) }
      const signal = AbortSignal.any([request.signal, AbortSignal.timeout(15_000)])
      if (review) {
        // 提交申请不会生成可复制的链接，也不能提前把文件交给收件人。
        const row = await createShareReview(input, purpose, signal)
        if (request.signal.aborted) return
        if (row.applicant.id !== props.accountId || row.versionNumber !== versionNumber.value) {
          clearEditor()
          return
        }
        remember('')
        submitted.value = row.status
        emit('noticesChanged')
        requiresPassword.value = !!input.password
        clearEditor()
        return
      }
      const result = await createShare(input, signal)
      if (request.signal.aborted) return
      // 不完整的成功响应也可能已提交。只允许在当前视图交付本文件、同源且格式正确的链接。
      const prefix = location.origin + '/s#'
      if (!isBusinessId(result?.id) || result.fileId !== props.file.id || typeof result.url !== 'string'
        || !result.url.startsWith(prefix) || !/^[A-Za-z0-9_-]{43}$/.test(result.url.slice(prefix.length))) {
        clearEditor()
        return
      }
      remember('')
      url.value = result.url
      recipients.value = recipientNames
      requiresPassword.value = !!input.password
      clearEditor()
      status.value = '指定收件人分享已创建。'
    } catch (cause) {
      if (request.signal.aborted) return
      if (cause instanceof ApiError) {
        if ((cause.status === 409 && ['VERSION_CHANGED', 'STATE_CONFLICT'].includes(cause.code))
          || (cause.status === 422 && cause.code === 'SHARE_REVIEW_REQUIRED')) {
          // 重填时换版只说明这次提交被拒绝。原请求仍可能已创建分享，继续保留核对入口。
          if (!retry) remember('')
          clearEditor()
          return emit('stale')
        }
        if (cause.status === 409 && ['SHARE_ALREADY_CREATED', 'FILE_REVIEW_EXISTS'].includes(cause.code)) {
          // 重填时密级可能已变化。冲突指向原来的申请或分享，只按原类型查询，不切换路径再次提交。
          const isReview = cause.code === 'FILE_REVIEW_EXISTS'
          remember(operationId, isReview ? 'review' : 'direct')
          const id = isReview ? cause.details?.reviewId : cause.details?.shareId
          if (isBusinessId(id)) knownId.value = id
        } else if (cause.code !== 'HTTP_ERROR' && [400, 401, 403, 404, 415, 422].includes(cause.status)) {
          // 本次已明确拒绝。重填时的拒绝不能证明第一次没有提交，继续保留原操作号。
          if (!retry) remember('')
          throw cause
        }
      }
      clearEditor()
    }
  })
  // 创建后表单会被移除。把焦点带到结果和下一步，尤其要让键盘用户能回到只读核对入口。
  await nextTick()
  if (!request.signal.aborted) delivery.value?.focus()
}

/** 只读核对。查询为空时第一次写入仍可能在途，不自动创建，也不凭用户输入的编号撤销。 */
async function checkReceipt() {
  await run(async () => {
    if (!pending.value) return
    confirming.value = absent.value = false
    found.value = undefined
    const operation = pending.value
    const channel = lookupChannel.value
    const signal = AbortSignal.any([request.signal, AbortSignal.timeout(15_000)])
    // 审批通过后产生的邀请与申请共用操作编号。优先显示申请的真实进度，
    // 只有审批记录明确为空且确实跨过入口，才按同一登录人和操作编号继续查直接分享。
    if (channel !== 'direct') {
      const query = await listFileReviews('MINE', 1, 5, signal, operation)
      if (request.signal.aborted || operation !== pending.value) return
      if (query.total !== 0 || knownId.value) {
        const row = query.items[0]
        if (query.total !== 1 || !row || row.kind !== 'SHARE' || row.applicant.id !== props.accountId
          || row.fileId !== props.file.id || (knownId.value && row.id !== knownId.value)) {
          error.value = '无法确认这次操作对应的申请，请稍后再核对。'
          return
        }
        submitted.value = row.status
        requiresPassword.value = row.passwordRequired
        remember('')
        emit('noticesChanged')
        return
      }
      if (channel === 'review') {
        absent.value = true
        return
      }
    }
    // 分享列表由服务端限定创建者。此处再核对文件与记录编号，不能把查询失败或残缺分页当作空记录。
    const page = await api<Page<Share>>('/shares?operationId=' + encodeURIComponent(operation), { signal })
    if (request.signal.aborted || operation !== pending.value) return
    const valid = page?.page === 1 && Number.isSafeInteger(page.size) && page.size > 0 && Array.isArray(page.items)
    if (valid && page.total === 0 && page.items.length === 0 && !knownId.value) {
      absent.value = true
      return
    }
    const match = valid && page.items[0]
    if (!match || page.total !== 1 || page.items.length !== 1 || !isBusinessId(match.id)
      || !['ACTIVE', 'EXPIRED', 'REVOKED', 'EXHAUSTED', 'UNAVAILABLE'].includes(match.status)
      || match.fileId !== props.file.id || (knownId.value && knownId.value !== match.id)) {
      error.value = '无法确认这次操作对应的分享，请稍后再核对。'
      return
    }
    remember(operation, 'direct')
    knownId.value = match.id
    found.value = { id: match.id, status: match.status }
  }, '暂时无法核对分享结果。请稍后再核对，无需重新提交。')
  // 核对后可能由申请入口切换到直发结果，原按钮已离开页面。把焦点移到真实结果。
  if (!request.signal.aborted && (submitted.value || found.value)) await nextTick(() => delivery.value?.focus())
}

/** 只能撤销已按本人操作号、文件和分享编号三者核实的记录。撤销回执不明时回到只读核对。 */
function cancelDelivery() {
  return run(async () => {
    if (!confirming.value || !found.value || closed.value) return
    const id = found.value.id
    confirming.value = false
    found.value = undefined
    try {
      await revokeShare(id, undefined, AbortSignal.any([request.signal, AbortSignal.timeout(15_000)]))
      if (request.signal.aborted) return
      remember('')
      status.value = '这条分享已撤销。如需新链接，请重新核对版本和收件人。'
    } catch (cause) {
      if (cause instanceof ApiError && cause.status === 401) throw cause
      error.value = '撤销结果尚未确认，请重新核对创建结果。'
    }
  })
}

/** 尝试复制当前链接。浏览器拒绝访问剪贴板时保留文本选区，让用户自行复制。 */
async function copyLink() {
  const link = url.value
  if (!link) return
  try {
    await navigator.clipboard.writeText(link)
    if (!request.signal.aborted && url.value === link) status.value = '分享链接已复制。'
  }
  catch {
    // 系统拒绝剪贴板访问时，选中完整链接，保留系统复制菜单和键盘操作。
    if (request.signal.aborted || url.value !== link) return
    linkField.value?.focus()
    linkField.value?.select()
    status.value = '请手动复制已选中的链接。'
  }
}
</script>

<template>
  <section id="share-create" class="panel workflow-panel" aria-labelledby="share-create-title" tabindex="-1">
    <div class="share-header">
      <h2 id="share-create-title">{{ needsReview ? '申请分享机密文件' : '创建指定收件人分享' }}</h2>
      <RouterLink v-if="showShares" :to="{ name: 'shares' }">管理我的分享</RouterLink>
      <button v-if="allowed && !url && !submitted && (!pending || editing)" ref="setupButton" type="button" class="secondary-button"
        :disabled="busy" :aria-expanded="editing" aria-controls="share-settings" @click="editing ? reset() : begin(true)">
        {{ editing ? '取消设置' : needsReview ? '填写分享申请' : '设置限时邀请' }}
      </button>
    </div>
    <div v-if="submitted" ref="delivery" class="share-delivery" :class="submitted === 'APPROVED' ? 'success-notice' : 'notice'" role="status" tabindex="-1">
      <strong>分享申请{{ reviewText }}</strong>
      <p v-if="submitted === 'PENDING'">其他负责人批准后，收件人可在“收到的邀请”中领取。无需转发链接。</p>
      <p v-else-if="submitted === 'APPROVED'">已发出邀请。<template v-if="showShares">请在“我发出的分享”中核对最新状态。</template></p>
      <p v-else>这次申请没有发出邀请。可在申请记录中查看详情。</p>
      <p v-if="requiresPassword && ['PENDING', 'APPROVED'].includes(submitted)">请单独把分享口令告诉收件人。</p>
      <div class="workflow-actions">
        <RouterLink :to="{ name: showShares ? 'shares' : 'employee', query: { tab: 'reviews' } }">查看申请记录</RouterLink>
        <button type="button" class="secondary-button" @click="reset()">完成</button>
      </div>
    </div>
    <div v-else-if="pending && lookupChannel !== 'direct' && !editing" ref="delivery" class="share-delivery notice" role="status" tabindex="-1">
      <template v-if="lookupChannel === 'both'">
        <strong>分享结果待核对</strong>
        <p v-if="absent">暂未查到申请或邀请，原请求可能仍在处理。请稍后再查，也可按当前密级重新设置。</p>
        <p v-else>文件密级有变化。请核对分享申请和已发出的邀请，核对时不会再次提交。</p>
      </template>
      <template v-else>
        <strong>分享申请结果待核对</strong>
        <p v-if="absent">暂未查到申请，原请求可能仍在处理。请稍后再查，也可重新填写，系统会避免重复提交。</p>
        <p v-else>暂时无法确认申请是否已提交。请先核对，避免重复申请。</p>
      </template>
      <div class="workflow-actions">
        <button ref="checkButton" class="secondary-button" :disabled="busy" @click="checkReceipt">
          {{ lookupChannel === 'both' ? '核对分享结果' : '核对申请结果' }}
        </button>
        <button v-if="absent && allowed" class="secondary-button" :disabled="busy" @click="begin(true, true)">
          {{ lookupChannel === 'both' ? '按当前密级重新设置' : '重新填写同一份申请' }}
        </button>
      </div>
    </div>
    <div v-else-if="pending && !editing" ref="delivery" class="share-delivery notice" role="status" tabindex="-1">
      <strong>{{ found ? '已查到这条分享' : '分享创建结果待核对' }}</strong>
      <p v-if="knownId">原链接无法补发。</p>
      <p v-else-if="absent">暂未查到记录，原请求可能仍在处理。可稍后再查，也可重新填写同一份邀请，避免重复创建。</p>
      <p v-else>暂时无法确认分享是否已创建。请先核对，避免重复邀请。</p>
      <p v-if="closed">这条分享{{ found?.status === 'REVOKED' ? '已撤销' : '已到期' }}。完成核对后可以重新设置。</p>
      <p v-else-if="found"><template v-if="found.status === 'ACTIVE'">请收件人先查“收到的邀请”。</template><template v-else>这条分享当前不能再领取。</template>如需新链接，请先撤销这条分享再重新创建。撤销后，所有收件人都不能再领取或通过这条分享打开文件。其他授权不受影响。</p>
      <details v-if="knownId"><summary>技术详情</summary><p>分享编号 <code>{{ knownId }}</code></p></details>
      <div class="workflow-actions">
        <button v-if="closed" class="secondary-button" :disabled="busy" @click="remember('')">完成核对</button>
        <template v-else-if="confirming">
          <button class="secondary-button" :disabled="busy" @click="confirming = false">取消</button>
          <button class="secondary-button" :disabled="busy" @click="cancelDelivery">确认撤销这条分享</button>
        </template>
        <template v-else>
          <button ref="checkButton" class="secondary-button" :disabled="busy" @click="checkReceipt">核对创建结果</button>
          <template v-if="found">
            <button class="secondary-button" :disabled="busy" @click="remember('')">完成核对</button>
            <button class="secondary-button" :disabled="busy" @click="confirming = true">撤销这条分享</button>
          </template>
          <button v-else-if="absent" class="secondary-button" :disabled="busy" @click="begin(true, true)">重新填写同一份邀请</button>
        </template>
      </div>
    </div>
    <p v-else-if="!allowed">{{ file.securityLevel === 'RESTRICTED' ? '高度机密文件不能分享。' : '当前权限不足，无法分享这份文件。' }}</p>
    <!-- 机密分享由服务端检查收件入口，普通分享保留单独转交链接的路径。
         创建人只看到候选人的公开称呼和成员号，不能据此判断对方是否能用站内收件箱。 -->
    <p v-else-if="!editing && !url">{{ needsReview ? '请说明分享用途。其他负责人批准后，指定收件人才能在站内领取。'
      : '创建后，请收件人先查“收到的邀请”。如果没有这个入口，请单独转交分享链接。' }}</p>
    <div v-show="editing" id="share-settings" class="share-settings">
      <p><strong>分享版本为第 {{ versionNumber }} 版。</strong>换版后，收件人不能再通过这条分享打开文件。</p>
      <p v-if="pending" class="notice">请再次核对版本、密级和收件人。若之前已提交，这次不会重复创建。</p>
      <p v-if="needsReview">机密文件须由其他负责人审批。审批期间不延长截止时间，批准后通过站内邀请领取。</p>
      <form class="inline-form" @submit.prevent="searchMembers">
        <label>搜索收件人<input ref="searchInput" v-model="query" :disabled="busy" maxlength="180" placeholder="姓名、成员号或邮箱" /></label>
        <button class="secondary-button" :disabled="busy">搜索成员</button>
      </form>
      <div v-if="policyError" role="alert" class="notice">分享规则暂时无法读取。
        <button type="button" class="secondary-button" @click="loadPolicy">重试分享规则</button>
      </div>
      <div v-if="lookupError" role="alert" class="notice">收件人目录暂时无法读取。
        <button type="button" class="secondary-button" @click="searchMembers">重试收件人目录</button>
      </div>
      <form @submit.prevent="create">
        <fieldset class="share-inputs" :disabled="busy">
          <fieldset>
            <legend>选择收件人</legend>
            <label v-for="member in choices" :key="member.id" class="share-check">
              <input type="checkbox" :checked="selected.some((item) => item.id === member.id)" @change="toggle(member)" />
              {{ memberLabel(member) }}
            </label>
            <p v-if="!lookupError && !choices?.length">{{ searching ? '正在查询成员…' : '没有匹配的企业成员。' }}</p>
            <div v-if="selected.length" class="chosen">
              <button v-for="person in selected" :key="person.id" type="button" class="secondary-button"
                :aria-label="'移除收件人，' + memberLabel(person)" @click="toggle(person)">已选 {{ memberLabel(person) }} ×</button>
            </div>
          </fieldset>
          <label v-if="needsReview">分享用途（必填）
            <textarea v-model="reason" required maxlength="500" rows="3" placeholder="例如，供财务核对本月采购金额。请勿填写口令。"></textarea>
          </label>
          <div class="share-terms">
            <label>分享权限
              <select v-model="permission">
                <option v-if="file.previewAvailable" value="PREVIEW">仅预览</option>
                <option v-if="canDownload" value="DOWNLOAD">允许下载</option>
              </select>
            </label>
            <label>分享截止时间（上海时间）<input v-model="expiry" type="datetime-local" :max="maximumExpiry" required /></label>
            <label>最多领取次数<input v-model.number="accessCount" type="number" min="1" max="10000" placeholder="不限次数" /></label>
            <label>分享口令（可选）<input v-model="password" type="password" autocomplete="new-password" minlength="6" maxlength="64" /></label>
          </div>
          <small v-if="accessCount !== ''" class="muted">所有收件人共用次数，成功领取一次计一次。预览和下载不另计。</small>
          <p v-if="accessCount !== '' && accessCount < selected.length" class="notice">领取次数少于收件人数，部分人可能无法领取。</p>
          <label v-if="file.previewAvailable" class="share-check"><input v-model="watermark" type="checkbox" />在预览中添加访问者水印</label>
          <small v-if="password" class="muted">请将 6 至 64 位口令单独告诉收件人，提交后无法查看。</small>
          <p v-if="selected.length" class="muted">已选 {{ selected.length }} 人，领取后可{{ permission === 'DOWNLOAD' ? '下载原件' : '在线预览' }}。
            <template v-if="expiryText">截止 {{ expiryText }}（上海时间）。</template>请核对成员号。</p>
          <button class="primary-button" :disabled="busy || !limits || searching || !!lookupError || !selected.length || (needsReview && !reason.trim())">
            {{ needsReview ? '提交分享申请' : '创建分享' }}
          </button>
        </fieldset>
      </form>
    </div>
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <p v-if="status" class="success-notice" role="status">{{ status }}</p>
    <div v-if="url" ref="delivery" class="share-delivery" tabindex="-1">
      <p>收件人　{{ recipients }}</p>
      <p>请收件人先查“收到的邀请”。如果没有这个入口，请现在复制链接单独转交。离开此页后无法再查看链接。</p>
      <p v-if="requiresPassword">请单独把分享口令告诉收件人。</p>
      <label>一次性显示的分享链接<input ref="linkField" :value="url" readonly @focus="linkField?.select()" /></label>
      <div class="workflow-actions">
        <button type="button" class="secondary-button" @click="copyLink">复制分享链接</button>
        <button type="button" class="secondary-button" @click="reset(true)">创建另一条分享</button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.share-header { display: flex; align-items: center; gap: 10px 16px; flex-wrap: wrap; }
.share-header h2 { margin-right: auto; }
.share-settings, .share-delivery, .share-inputs { display: grid; grid-template-columns: minmax(0, 1fr); min-width: 0; overflow-wrap: anywhere; }
.share-settings { gap: 14px; }
.share-settings strong { color: var(--text); }
.share-settings .share-inputs { gap: 12px; border: 0; padding: 0; margin: 0; }
.share-terms { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px 18px; }
@media (min-width: 940px) {
  .share-terms { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
.share-inputs label, .share-delivery label { min-width: 0; grid-template-columns: minmax(0, 1fr); }
.share-inputs button { justify-self: start; }
.chosen { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; border-top: 1px solid var(--border); padding-top: 10px; margin-top: 8px; }
.chosen button { max-width: 100%; white-space: normal; overflow-wrap: anywhere; font-size: .82rem; }
.share-inputs textarea { resize: vertical; min-height: 5.5rem; }
.share-delivery a { display: inline-flex; align-items: center; min-height: 44px; }
.share-delivery { gap: 10px; scroll-margin-block: 18px; }
.share-delivery summary { color: var(--link); padding-block: 9px; }
.share-delivery code { user-select: all; }
@media (max-width: 520px) {
  .share-header, .share-delivery .workflow-actions, .share-settings .inline-form { gap: 8px; }
  .share-header h2 { flex-basis: 100%; }
  .share-header a { margin-right: auto; display: inline-flex; align-items: center; min-height: 44px; }
  .share-delivery button, .share-settings .inline-form button { flex: 1 1 auto; }
  .share-inputs .share-check, .share-inputs button, .share-delivery button { min-height: 44px; }
}
</style>
