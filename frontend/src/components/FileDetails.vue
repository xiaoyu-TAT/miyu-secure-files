<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { api, ApiError, downloadFile, previewPage, readQuery, securityLevelNames, submitJson } from '../api/workflow'
import type { AccessRequest, FileView, Page, SecurityLevel } from '../api/workflow'
import ShareForm from './ShareForm.vue'
import CopyField from './CopyField.vue'
import FileVersions from './FileVersions.vue'
import FileItemDialog from './FileItemDialog.vue'
import FileProtection from './FileProtection.vue'
import type { IntegrityCheck } from '../api/workflow'
import FileGrants from './FileGrants.vue'
import FileNotice from './FileNotice.vue'
import { directDeadlines, displayTime, grantStateText, memberLabel, permissionText, requestStateText } from './workflowLabels'

// 路由按身份和文件编号重新挂载。所有异步结果均检查代次，避免失权后重新显示旧正文。
const props = defineProps<{
  id: string;                 // 当前路由定位的文件编号
  accountId: string;          // 当前登录账号编号，用于核对本人申请
  canUpload: boolean;          // 只能由具备上传资格的所有者提交版本
  canRequestAccess: boolean;  // 角色是否具备提交申请的功能权限
  showFiles: boolean;         // 是否展示文件工作台入口
  showShares: boolean         // 是否提供跳转到分享管理页的入口
}>()
const route = useRoute()
const router = useRouter()
const editing = ref(false)
const emit = defineEmits<{ sessionExpired: [] }>()
const file = ref<FileView>()
const fromKnowledge = computed(() => 'version' in route.query)
const onlyGrants = computed(() => route.query.manage === '1' && !fromKnowledge.value)
const staleReference = '这份团队资料的版本或访问范围已变化，请返回知识库重新查询。'
const denial = ref<ApiError>()
type FileAction = 'details' | 'preview' | 'download' | 'apply' | 'progress' | 'version'
interface Problem {
  action: FileAction;  // 出现问题的操作，区分预览、下载和授权等步骤
  text: string;        // 展示给用户的原因或恢复建议
  requestId?: string   // 可供管理员排查故障的接口追踪号
}
const problem = ref<Problem>()
const feedback = ref('')
const pending = ref<AccessRequest[]>([])
const receipt = ref<AccessRequest>()
const progressError = ref<Problem>()
const loading = ref(true)
const busy = ref(false)
const reason = ref('')
const wanted = ref('VIEW')
const previewText = ref<string>()
const previewImage = ref('')
const currentPage = ref(1)
const pageCount = ref(1)
const deadlines = computed(() => file.value && file.value.owner.id !== props.accountId ? directDeadlines(file.value) : [])
const canDownload = computed(() => file.value?.permissions.includes('DOWNLOAD'))
// 文件是否可申请由服务端资源规则决定。角色可以失去新建申请的能力，仍能追踪此前的申请。
const requestableFile = computed(() => Array.isArray(denial.value?.details.requestOptions) ||
  Array.isArray(denial.value?.details.requestablePermissions) ||
  (file.value?.permissions.includes('VIEW') && !canDownload.value))
// 服务端只返回允许提交的组合。兼容旧服务时也不将仅剩的查看权误扩展为组合申请。
const requestOptions = computed(() => {
  if (file.value) return canDownload.value ? [] : ['DOWNLOAD']
  const details = denial.value?.details
  if (Array.isArray(details?.requestOptions)) {
    return details.requestOptions.filter(Array.isArray).map(group => group.join(','))
      .filter(key => key === 'VIEW' || key === 'VIEW,DOWNLOAD')
  }
  const allowed = details?.requestablePermissions
  if (!Array.isArray(allowed) || !allowed.includes('VIEW')) return []
  return allowed.includes('DOWNLOAD') ? ['VIEW', 'VIEW,DOWNLOAD'] : ['VIEW']
})
const restores = computed(() => {
  const value = denial.value?.details.downloadRestoresUntil
  return typeof value === 'string' ? displayTime(value) : ''
})
const canRequest = computed(() => !fromKnowledge.value && props.canRequestAccess && requestableFile.value && requestOptions.value.length > 0)
const denialText = computed(() => {
  const error = denial.value
  if (!error) return ''
  if (error.code === 'NOT_FOUND') return '这个文件入口不可用。请向提供链接的人核对地址。'
  if (error.code === 'FORBIDDEN') return '当前账号无权打开这个文件入口。请联系文件所有者核对访问权限。'
  if (error.code === 'ACCESS_REQUESTABLE' && !props.canRequestAccess)
    return '当前没有查看权限，此角色无法新建访问申请。请联系文件所有者。'
  // 文件策略可能允许申请，但当前角色没有提交能力。只提供这个账号实际能走的路径。
  if (!props.canRequestAccess && ['ACL_REVOKED', 'ACL_EXPIRED'].includes(error.code))
    return (error.code === 'ACL_REVOKED' ? '这项授权已撤销。' : '这项授权已到期。') + '仍需访问时，请联系文件所有者。'
  return error.message
})
const actions = computed(() => file.value ? ['DOWNLOAD'] : wanted.value.split(','))
// 一张申请可包含多个操作。只要有一个操作仍在待审，先展示已有进度，避免重复提交。
const overlap = computed(() => pending.value.find(r => r.permissions.some(action => actions.value.includes(action))))
// 从失去查看权限的文件重新进入时，原来单独申请的下载权限仍可能待审。
// 此时允许选择未重叠的「仅查看」，不把同文件不同动作合并成一笔申请。
const chooseActions = computed(() => !file.value && !pending.value.some(row => row.permissions.includes('VIEW')))
const progress = computed(() => overlap.value ?? receipt.value)
// 这是普通文件详情入口，复制地址不会授予权限。指定收件人的邀请由 ShareForm 单独创建。
const shareForm = ref<InstanceType<typeof ShareForm>>()
const requestUrl = computed(() => new URL(`/files/${props.id}`, window.location.origin).href)
let generation = 0

/** 清除文本、释放临时图片地址并重置页码，换页、卸载和重新检查权限时共用。 */
function clearPreview() {
  previewText.value = undefined
  if (previewImage.value) URL.revokeObjectURL(previewImage.value)
  previewImage.value = ''
  currentPage.value = 1
  pageCount.value = 1
}
onUnmounted(() => { generation++; clearPreview() })

/** 仅在接口返回 401 时通知上层重新登录。无文件权限和会话失效需要不同提示。 */
function expired(error: unknown) {
  if (error instanceof ApiError && error.status === 401) {
    emit('sessionExpired')
    return true
  }
  return false
}

const actionMessages = {
  details: '文件信息未加载。', preview: '预览未打开。', download: '下载未开始。', apply: '未能确认申请结果。',
  progress: '申请进度未加载。',
}

/** 显示实际失败的动作。业务原因取自服务端；中断或未知错误不能据此判定权限、文件状态或写入结果。 */
function describe(action: keyof typeof actionMessages, cause: unknown): Problem {
  const error = cause instanceof ApiError ? cause : undefined
  const confirmed = error && error.status < 500 && error.code !== 'HTTP_ERROR'
  const prefix = confirmed && action === 'apply' ? '申请未提交。' : actionMessages[action]
  let detail: string
  if (action === 'apply' && !confirmed) detail = '请先刷新申请进度，再决定是否重新提交。'
  else if (error && error.code !== 'HTTP_ERROR') detail = error.message
  else if (cause instanceof TypeError) detail = '请检查与工作台的连接后再试。'
  else detail = '请再试一次。如果仍有问题，请联系平台管理员。'
  return { action, text: prefix + detail, requestId: error && error.status >= 500 ? error.requestId : undefined }
}

/** 只查本人在本文件的待审记录。旧接口即使忽略 fileId，也不能让其他文件的回执出现在这里。 */
async function loadProgress(ticket: number) {
  try {
    const result = await api<Page<AccessRequest>>(`/access-requests?scope=MINE&status=PENDING&fileId=${props.id}`)
    if (ticket !== generation) return
    pending.value = result.items.filter(item => item.fileId === props.id && item.applicant.id === props.accountId)
    if (receipt.value) {
      const current = await api<AccessRequest>(`/access-requests/${receipt.value.id}`)
      if (ticket !== generation) return
      // 队列与单笔回读之间可能已有批复；较晚读到的状态同时修正表单是否还能提交。
      rememberRequest(current)
    } else if (pending.value.length) receipt.value = pending.value[0]
  } catch (error) {
    if (ticket === generation && !expired(error)) progressError.value = describe('progress', error)
  }
}

/** 以最新回执更新进度，已审批的记录移出待审集合，其他动作的待审记录保持不变。 */
function rememberRequest(current: AccessRequest) {
  receipt.value = current
  const others = pending.value.filter(row => row.id !== current.id)
  pending.value = current.status === 'PENDING' ? [...others, current] : others
}

/** 每次重查先清除旧预览和授权，再读取文件、核对引用版本，按资格加载授权清单和本人进度。cause 保存触发重查的操作错误。 */
async function load(cause?: Problem) {
  const ticket = ++generation
  editing.value = false
  loading.value = true
  problem.value = cause
  feedback.value = ''
  progressError.value = undefined
  denial.value = undefined
  file.value = undefined
  clearPreview()
  if (onlyGrants.value) { loading.value = false; return }
  try {
    const version = route.query.version
    if (fromKnowledge.value && (typeof version !== 'string' || !version)) {
      problem.value = { action: 'version', text: staleReference }
      return
    }
    const current = await api<FileView>('/files/' + props.id + readQuery(
      typeof version === 'string' ? version : undefined, fromKnowledge.value))
    if (ticket !== generation) return
    // 知识库引用指向登记的确切版本。原件已更新时，让读者回到知识库重新核对来源。
    if (route.query.version && route.query.version !== current.currentVersionId) {
      problem.value = { action: 'version', text: '这份知识库引用的文件版本已更新，请返回知识库重新查询。' }
      return
    }
    file.value = current

  } catch (error) {
    if (ticket !== generation || expired(error)) return
    if (fromKnowledge.value && error instanceof ApiError && [400, 403, 404, 409].includes(error.status)) {
      // 旧来源不显示文件元信息或申请回执。即使有普通文件入口，也不能拿新版冒充原引用。
      pending.value = []
      receipt.value = undefined
      problem.value = { action: 'version', text: staleReference }
    } else if (error instanceof ApiError && [403, 404].includes(error.status)) {
      denial.value = error
      if (!requestOptions.value.includes(wanted.value)) wanted.value = requestOptions.value[0] ?? 'VIEW'
      problem.value = undefined // 仅显示服务器当前拒绝原因。
    } else problem.value = describe('details', error)
  } finally {
    if (ticket === generation) {
      if (!fromKnowledge.value && (requestableFile.value || receipt.value || (denial.value && !props.canRequestAccess))) await loadProgress(ticket)
      if (ticket === generation) {
        loading.value = false
        await nextTick()
        if (ticket === generation) focusShareForm()
      }
    }
  }
}
onMounted(() => load())
// 重开相同文件也必须重新读取详情，收回后不能继续保留旧正文。
defineExpose({ refreshReminder: () => load() })

/** 变更后丢弃旧预览、版本与分享上下文。回收后的详情不能继续暴露文件名或旧链接。 */
async function changed(message: string, trashed = false) {
  editing.value = false
  if (trashed && props.showFiles) {
    clearPreview()
    file.value = undefined
    await router.replace({ name: 'employee', query: { tab: 'trash' } })
    return
  }
  await load()
  if (file.value || trashed) feedback.value = message
}

/** 只更新刚结束的任务对应版本。已确认损坏时清除页面仍持有的正文。 */
function onChecked(check: IntegrityCheck) {
  const value = file.value
  if (!value || value.currentVersionId !== check.versionId) return
  // 上次任务历史不能覆盖后发生的交付故障，详情中的状态可能比任务更新。
  if (value.lastCheckedAt && check.finishedAt && (Date.parse(value.lastCheckedAt) > Date.parse(check.finishedAt)
    || (value.integrityStatus === 'FAILED' && check.status === 'VERIFIED'
      && Date.parse(value.lastCheckedAt) === Date.parse(check.finishedAt) && value.latestCheckId === check.id))) return
  if (check.status === 'FAILED') clearPreview()
  file.value = { ...value, integrityStatus: check.status, lastCheckedAt: check.finishedAt, latestCheckId: check.id }
}

/** 从创建分享入口跳转时，等待获取权限且表单存在后再移动焦点。 */
function focusShareForm() {
  if (route.hash === '#share-create') {
    shareForm.value?.begin()
    document.getElementById('share-create')?.focus()
  }
}
watch(() => route.hash, focusShareForm)
watch([() => route.query.version, onlyGrants], () => { void load() })

/** 串行处理用户操作，把当前加载序号传给回调。服务端拒绝后重新读取详情，始终释放提交锁。 */
async function run(kind: 'preview' | 'download' | 'apply', action: (ticket: number) => Promise<void>) {
  if (busy.value || loading.value) return
  busy.value = true
  const ticket = generation
  problem.value = undefined
  feedback.value = ''
  try { await action(ticket) }
  catch (error) {
    if (ticket !== generation || expired(error)) return
    // 即便是下载而非翻页暴露的原件故障，也不能把上次预览继续当作已验证的当前内容。
    if (error instanceof ApiError && ['FILE_CONTENT_MISSING', 'FILE_CONTENT_UNREADABLE',
      'FILE_INTEGRITY_FAILED', 'PREVIEW_UNAVAILABLE'].includes(error.code)) clearPreview()
    if (error instanceof ApiError && ([403, 404].includes(error.status) || error.code === 'ALREADY_AUTHORIZED' || error.code === 'VERSION_CHANGED')) {
      // 正文、下载或授权操作已被拒绝。立即清理旧内容，并用本次详情的权限集合重建操作。
      await load(describe(kind, error))
    } else problem.value = describe(kind, error)
  } finally { busy.value = false }
}

/** 重复待审由服务端返回原编号。回读该笔申请即可继续跟踪，并避免重复提交。 */
function apply() {
  if (!canRequest.value || overlap.value || !requestOptions.value.includes(actions.value.join(','))) return
  return run('apply', async ticket => {
    let result: AccessRequest
    try {
      result = await submitJson<AccessRequest>(`/files/${props.id}/access-requests`, { permissions: actions.value, reason: reason.value.trim() })
    } catch (error) {
      if (!(error instanceof ApiError && error.code === 'REQUEST_PENDING' && typeof error.details.accessRequestId === 'string')) throw error
      result = await api<AccessRequest>(`/access-requests/${error.details.accessRequestId}`)
    }
    if (ticket !== generation) return
    rememberRequest(result)
    reason.value = ''
  })
}

/** 按页请求预览。只按纯文本或受支持图片展示，正文读取期间如切换文件就丢弃旧结果。 */
function preview(page = 1) {
  return run('preview', async ticket => {
    clearPreview()
    const result = await previewPage(props.id, page, file.value?.currentVersionId, fromKnowledge.value)
    if (ticket !== generation) return
    const { blob } = result
    if (blob.type.startsWith('text/plain')) {
      const body = await blob.text()
      if (ticket !== generation) return
      previewText.value = body
    } else if (blob.type === 'image/png' || blob.type === 'image/jpeg') previewImage.value = URL.createObjectURL(blob)
    else throw new ApiError(415, 'PREVIEW_UNSUPPORTED', '工作台返回的预览格式无法显示。' +
      (canDownload.value ? '请下载原件查看。' : '请联系文件所有者核对格式。'))
    currentPage.value = result.page
    pageCount.value = result.total
  })
}

/** 请求原件成功后用临时地址触发附件保存，延时释放地址。页面仅能确认已发起下载。 */
function download() {
  return run('download', async ticket => {
    const blob = await downloadFile(props.id, file.value?.currentVersionId, fromKnowledge.value)
    if (ticket !== generation) return
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = file.value?.name ?? '文件'
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(url), 1000)
    feedback.value = '下载已开始。'
  })
}

</script>

<template>
  <template v-if="onlyGrants">
    <header class="page-intro"><h1>管理文件授权</h1><p>文件编号 {{ id }}</p></header>
    <FileGrants :id="id" :account-id="accountId" @session-expired="emit('sessionExpired')" />
  </template>
  <template v-else>
  <header class="page-intro"><h1>{{ file?.name ?? '文件入口' }}</h1></header>
  <p v-if="loading" role="status">正在检查访问权限…</p>
  <p v-if="denial && !(overlap && denial.code === 'ACCESS_REQUESTABLE')" class="notice" role="alert">{{ denialText }}</p>
  <FileNotice v-if="problem && (!file || !['preview','download'].includes(problem.action))" :problem="problem">
    <RouterLink v-if="problem.action === 'version'" class="secondary-button" to="/knowledge/campus-team">返回团队知识库</RouterLink>
    <button v-if="problem.action === 'details'" class="secondary-button" @click="load()">重新检查</button>
    <button v-if="problem.action === 'apply'" class="secondary-button" :disabled="busy || loading"
      @click="load()">刷新申请进度</button>
  </FileNotice>
  <p v-if="feedback" class="success-notice" role="status">{{ feedback }}</p>
  <section v-if="file" class="panel workflow-panel" aria-label="文件信息">
    <p>{{ file.owner.name }} · {{ securityLevelNames[file.securityLevel as SecurityLevel] ?? file.securityLevel }} · {{ file.sizeBytes.toLocaleString() }} 字节</p>
    <p v-if="fromKnowledge" class="muted">此页仅核对引用版本。
      <RouterLink :to="{ name: 'file', params: { fileId: id } }">打开文件工作区</RouterLink>
    </p>
    <p v-if="deadlines.length" class="access-window">
      <span class="muted">我的权限（上海时间）</span>
      <span v-for="line in deadlines" :key="line">{{ line }}</span>
    </p>
    <FileProtection v-if="file.integrityStatus && !fromKnowledge" :key="file.currentVersionId" :file="file" @changed="onChecked"
      @stale="load()" @session-expired="emit('sessionExpired')" />
    <p v-if="file.integrityStatus === 'FAILED'" class="notice">此版本已暂停交付，请联系所有者复检。</p>
    <p v-if="!file.previewAvailable" class="muted">此格式不支持在线预览，获准后可下载原件。</p>
    <div class="workflow-actions">
      <button v-if="file.previewAvailable && file.integrityStatus !== 'FAILED'" class="secondary-button" :disabled="busy || loading" @click="preview()">查看正文</button>
      <button v-if="canDownload && file.integrityStatus !== 'FAILED'" class="primary-button" :disabled="busy || loading" @click="download">下载文件</button>
      <button v-if="!fromKnowledge && (file.permissions.includes('EDIT') || file.permissions.includes('DELETE'))" class="secondary-button"
        :disabled="busy || loading" @click="editing = true">管理文件</button>
      <button class="secondary-button" :disabled="busy || loading" @click="load()">刷新权限</button>
    </div>
    <FileNotice v-if="problem && (problem.action === 'preview' || problem.action === 'download')" :problem="problem" />
    <pre v-if="previewText !== undefined" class="preview-text">{{ previewText }}</pre>
    <img v-if="previewImage" :src="previewImage" alt="文件预览" class="preview-image" />
    <div v-if="pageCount > 1" class="workflow-actions" aria-label="PDF 预览分页">
      <button class="secondary-button" :disabled="busy || currentPage <= 1" @click="preview(currentPage - 1)">上一页</button>
      <span>第 {{ currentPage }} / {{ pageCount }} 页</span>
      <button class="secondary-button" :disabled="busy || currentPage >= pageCount" @click="preview(currentPage + 1)">下一页</button>
    </div>
    <template v-if="!fromKnowledge && file.owner.id === accountId">
      <div v-if="file.requestApplicant && file.requestApplicant.id === file.requestApplicantId" class="designated">
        <p>指定申请人　<strong>{{ memberLabel(file.requestApplicant) }}</strong></p>
        <CopyField label="申请入口链接" action="复制申请入口" :value="requestUrl" done="已复制申请入口，请发给指定申请人。" />
        <small class="muted">对方登录后可提交申请。仅凭链接无法查看文件。</small>
      </div>
      <p v-else-if="file.requestApplicantId" class="muted">当前无法核实指定成员的申请资格。请刷新权限或联系平台管理员。</p>
      <p v-else>未指定申请人。可直接为成员限时授权<span v-if="file.permissions.includes('SHARE') && file.securityLevel !== 'RESTRICTED'">，或分享给指定收件人</span>。</p>
    </template>
  </section>

  <FileItemDialog v-if="editing && file" :item="file" :parent="file.parentId" @close="editing = false"
    @saved="changed" @session-expired="emit('sessionExpired')" />
  <section v-if="!fromKnowledge && progress && !loading" class="panel workflow-panel" aria-labelledby="progress-title">
    <h2 id="progress-title">申请进度</h2>
    <p role="status">{{ permissionText(progress.permissions) }} · {{ requestStateText(progress.status) }}</p>
    <p v-if="progress.decisionReason">批复理由 · {{ progress.decisionReason }}</p>
    <p v-if="progress.grantStatus">此项授权 · {{ grantStateText(progress.grantStatus) }}</p>
    <div class="workflow-actions">
      <RouterLink v-if="showFiles" class="secondary-button" :to="{ path: '/employee', query: { tab: 'requests', request: progress.id } }">查看我的申请</RouterLink>
      <button class="secondary-button" :disabled="busy" @click="load()">刷新进度</button>
    </div>
  </section>
  <FileNotice v-if="progressError" :problem="progressError"><button class="secondary-button" @click="load()">刷新申请进度</button></FileNotice>
  <section v-if="canRequest && !loading && (!overlap || chooseActions) && !progressError" class="panel workflow-panel" aria-labelledby="request-title">
    <h2 id="request-title">{{ file ? '申请下载权限' : '申请文件权限' }}</h2>
    <label v-if="chooseActions">申请权限
      <select v-model="wanted">
        <option v-for="choice in requestOptions" :key="choice" :value="choice">{{ choice === 'VIEW' ? '仅查看' : '查看及下载' }}</option>
      </select>
    </label>
    <p v-if="restores" class="notice">原下载授权至 {{ restores }}。查看获批后，两项权限同时有效时即可下载。</p>
    <p v-if="denial?.details.previewAvailable === false" class="muted">仅查看可打开文件详情，此格式需要下载后阅读。</p>
    <form v-if="!overlap" @submit.prevent="apply">
      <label>申请理由<textarea v-model="reason" required maxlength="500" rows="3"></textarea></label>
      <button class="primary-button" :disabled="busy || !reason.trim()">提交申请</button>
    </form>
  </section>

  <FileGrants v-if="!fromKnowledge && file?.permissions.includes('MANAGE_ACL')" :id="id" :account-id="accountId" :file="file"
    @session-expired="emit('sessionExpired')" @access-changed="load()" />
  <ShareForm ref="shareForm" v-if="!fromKnowledge && file?.permissions.includes('SHARE') && file.securityLevel !== 'RESTRICTED' && file.integrityStatus !== 'FAILED'"
    :file="file" :show-shares="showShares" @session-expired="emit('sessionExpired')" />
  <FileVersions v-if="!fromKnowledge && file?.currentVersionId" :key="file.currentVersionId" :file="file" :can-upload="canUpload"
    @reload="changed" @session-expired="emit('sessionExpired')" />
  </template>
</template>

<style scoped>
.access-window { display: flex; flex-wrap: wrap; gap: 4px 16px; font-size: .9rem; font-variant-numeric: tabular-nums; }
.access-window span { overflow-wrap: anywhere; }
.designated { min-width: 0; display: grid; gap: 8px; border-top: 1px solid var(--border); padding-top: 14px; }
.designated strong { color: var(--text); overflow-wrap: anywhere; }
.designated small { font-size: .83rem; }
</style>
