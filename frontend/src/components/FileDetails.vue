<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { api, ApiError, downloadFile, previewPage, revoke, securityLevelNames, submitJson } from '../api/workflow'
import type { AccessRequest, Acl, FileView, Page, SecurityLevel } from '../api/workflow'
import ShareForm from './ShareForm.vue'
import FileNotice from './FileNotice.vue'
import { displayTime, grantStateText, permissionText, requestStateText } from './workflowLabels'

// 路由按身份和文件编号重新挂载。所有异步结果均检查代次，避免失权后重新显示旧正文。
const props = defineProps<{
  id: string;                 // 当前路由定位的文件编号
  accountId: string;          // 当前登录账号编号，用于核对本人申请
  canRequestAccess: boolean;  // 角色是否具备提交申请的功能权限
  showFiles: boolean;         // 是否展示文件工作台入口
  showShares: boolean         // 是否提供跳转到分享管理页的入口
}>()
const route = useRoute()
const emit = defineEmits<{ sessionExpired: [] }>()
const file = ref<FileView>()
const acls = ref<Acl[]>([])
const confirming = ref('')
const denial = ref<ApiError>()
type FileAction = 'details' | 'preview' | 'download' | 'apply' | 'revoke' | 'acl' | 'progress' | 'version'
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
const aclError = ref<Problem>()
const loading = ref(true)
const busy = ref(false)
const reason = ref('')
const wanted = ref('VIEW')
const previewText = ref<string>()
const previewImage = ref('')
const currentPage = ref(1)
const pageCount = ref(1)
const canDownload = computed(() => file.value?.permissions.includes('DOWNLOAD'))
// 文件是否可申请由服务端资源规则决定。角色可以失去新建申请的能力，仍能追踪此前的申请。
const requestableFile = computed(() => Array.isArray(denial.value?.details.requestablePermissions) ||
  (file.value?.permissions.includes('VIEW') && !canDownload.value))
const canRequest = computed(() => props.canRequestAccess && requestableFile.value)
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
const shareUrl = computed(() => new URL(`/files/${props.id}`, window.location.origin).href)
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
  revoke: '未能确认撤销结果。', acl: '授权列表未加载。', progress: '申请进度未加载。',
}

/** 显示实际失败的动作。业务原因取自服务端；中断或未知错误不能据此判定权限、文件状态或写入结果。 */
function describe(action: keyof typeof actionMessages, cause: unknown): Problem {
  const error = cause instanceof ApiError ? cause : undefined
  const confirmed = error && error.status < 500 && error.code !== 'HTTP_ERROR'
  const prefix = confirmed && action === 'apply' ? '申请未提交。' :
    confirmed && action === 'revoke' ? '授权未撤销。' : actionMessages[action]
  let detail: string
  if (action === 'apply' && !confirmed) detail = '请先刷新申请进度，再决定是否重新提交。'
  else if (action === 'revoke' && !confirmed) detail = '请刷新授权列表，核对这项授权是否仍有效。'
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
  loading.value = true
  problem.value = cause
  feedback.value = ''
  progressError.value = undefined
  aclError.value = undefined
  denial.value = undefined
  file.value = undefined
  acls.value = []
  confirming.value = ''
  clearPreview()
  try {
    const current = await api<FileView>(`/files/${props.id}`)
    if (ticket !== generation) return
    // 知识库引用指向登记的确切版本。原件已更新时，让读者回到知识库重新核对来源。
    if (route.query.version && route.query.version !== current.currentVersionId) {
      problem.value = { action: 'version', text: '这份知识库引用的文件版本已更新，请返回知识库重新查询。' }
      return
    }
    file.value = current
    if (current.permissions.includes('MANAGE_ACL')) {
      try {
        const rows = await api<Acl[]>(`/files/${props.id}/acl`)
        if (ticket === generation) acls.value = rows
      } catch (error) {
        if (ticket === generation && !expired(error)) aclError.value = describe('acl', error)
      }
    }
  } catch (error) {
    if (ticket !== generation || expired(error)) return
    if (error instanceof ApiError && [403, 404].includes(error.status)) {
      denial.value = error
      problem.value = undefined // 仅显示服务器当前拒绝原因。
    } else problem.value = describe('details', error)
  } finally {
    if (ticket === generation) {
      if (requestableFile.value || receipt.value || (denial.value && !props.canRequestAccess)) await loadProgress(ticket)
      if (ticket === generation) {
        loading.value = false
        await nextTick()
        if (ticket === generation) focusShareForm()
      }
    }
  }
}
onMounted(() => load())

/** 从创建分享入口跳转时，等待获取权限且表单存在后再移动焦点。 */
function focusShareForm() {
  if (route.hash === '#share-create') document.getElementById('share-create')?.focus()
}
watch(() => route.hash, focusShareForm)
watch(() => route.query.version, () => { void load() })

/** 串行处理用户操作，把当前加载序号传给回调。服务端拒绝后重新读取详情，始终释放提交锁。 */
async function run(kind: 'preview' | 'download' | 'apply' | 'revoke', action: (ticket: number) => Promise<void>) {
  if (busy.value || loading.value) return
  busy.value = true
  const ticket = generation
  problem.value = undefined
  feedback.value = ''
  try { await action(ticket) }
  catch (error) {
    if (ticket !== generation || expired(error)) return
    if (error instanceof ApiError && [403, 404].includes(error.status)) {
      // 正文、下载或授权操作已被拒绝。立即清理旧内容，并用本次详情的权限集合重建操作。
      await load(describe(kind, error))
    } else problem.value = describe(kind, error)
  } finally { busy.value = false }
}

/** 重复待审由服务端返回原编号。回读该笔申请即可继续跟踪，并避免重复提交。 */
function apply() {
  if (!canRequest.value) return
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
    const result = await previewPage(props.id, page)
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
    const blob = await downloadFile(props.id)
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

/** 仅撤销用户选定的授权编号。成功后重新加载详情，核对剩余授权和仍可执行的操作。 */
function revokeEntry(acl: Acl) {
  return run('revoke', async ticket => {
    await revoke(props.id, acl.id)
    if (ticket !== generation) return
    await load()
    feedback.value = `已撤销${acl.subjectName}的这项授权。`
  })
}
</script>

<template>
  <header class="page-intro"><h1>{{ file?.name ?? '文件入口' }}</h1></header>
  <p v-if="loading" role="status">正在检查访问权限…</p>
  <p v-if="denial && !(overlap && denial.code === 'ACCESS_REQUESTABLE')" class="notice" role="alert">{{ denialText }}</p>
  <FileNotice v-if="problem && (!file || !['preview','download'].includes(problem.action))" :problem="problem">
    <button v-if="problem.action === 'details'" class="secondary-button" @click="load()">重新检查</button>
    <button v-if="problem.action === 'apply' || problem.action === 'revoke'" class="secondary-button" :disabled="busy || loading"
      @click="load()">{{ problem.action === 'apply' ? '刷新申请进度' : '刷新授权列表' }}</button>
  </FileNotice>
  <p v-if="feedback" class="success-notice" role="status">{{ feedback }}</p>
  <section v-if="file" class="panel workflow-panel" aria-label="文件信息">
    <p>{{ file.owner.name }} · {{ securityLevelNames[file.securityLevel as SecurityLevel] ?? file.securityLevel }} · {{ file.sizeBytes.toLocaleString() }} 字节</p>
    <p v-if="!file.previewAvailable" class="muted">此格式不支持在线预览，获准后可下载原件。</p>
    <div class="workflow-actions">
      <button v-if="file.previewAvailable" class="secondary-button" :disabled="busy || loading" @click="preview()">查看正文</button>
      <button v-if="canDownload" class="primary-button" :disabled="busy || loading" @click="download">下载文件</button>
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
    <template v-if="file.owner.id === accountId">
      <label v-if="file.requestApplicantId">申请入口链接<input :value="shareUrl" readonly @focus="($event.target as HTMLInputElement).select()" /></label>
      <p v-else>未指定申请人</p>
    </template>
  </section>

  <ShareForm v-if="file?.permissions.includes('SHARE') && file.securityLevel !== 'RESTRICTED'"
    :file="file" :show-shares="showShares" @session-expired="emit('sessionExpired')" />

  <section v-if="progress && !loading" class="panel workflow-panel" aria-labelledby="progress-title">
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
    <label v-if="chooseActions">申请权限<select v-model="wanted"><option value="VIEW">仅查看</option><option value="VIEW,DOWNLOAD">查看及下载</option></select></label>
    <form v-if="!overlap" @submit.prevent="apply">
      <label>申请理由<textarea v-model="reason" required maxlength="500" rows="3"></textarea></label>
      <button class="primary-button" :disabled="busy || !reason.trim()">提交申请</button>
    </form>
  </section>

  <section v-if="file?.permissions.includes('MANAGE_ACL')" class="panel workflow-panel" aria-labelledby="acl-title">
    <h2 id="acl-title">文件授权</h2>
    <FileNotice v-if="aclError" :problem="aclError"><button class="secondary-button" @click="load()">刷新授权列表</button></FileNotice>
    <ul v-else-if="acls.length" class="workflow-list">
      <li v-for="acl in acls" :key="acl.id">
        <span>{{ acl.subjectName }} · {{ permissionText(acl.permissions) }} · {{ grantStateText(acl.status) }} <small v-if="acl.expiresAt">至 {{ displayTime(acl.expiresAt) }}</small></span>
        <div v-if="confirming === acl.id" class="workflow-actions">
          <p>撤销{{ acl.subjectName }}对本文件的这项{{ permissionText(acl.permissions) }}授权？其他授权单独生效。</p>
          <button class="secondary-button" :disabled="busy" @click="confirming = ''">取消</button>
          <button class="secondary-button" :disabled="busy" @click="revokeEntry(acl)">确认撤销授权</button>
        </div>
        <button v-else-if="acl.status === 'ACTIVE'" class="secondary-button" :disabled="busy" @click="confirming = acl.id">撤销授权</button>
      </li>
    </ul>
    <p v-else-if="!loading">暂无直接授权。</p>
  </section>
</template>
