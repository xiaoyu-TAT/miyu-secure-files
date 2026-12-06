<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { api, ApiError, downloadFile, errorMessage, previewPage, revoke, securityLevelNames, submitJson } from '../api/workflow'
import type { AccessRequest, Acl, FileView, Page, SecurityLevel } from '../api/workflow'
import ShareForm from './ShareForm.vue'
import { displayTime, grantStateText, permissionText, requestStateText } from './workflowLabels'

// 路由按身份和文件编号重新挂载。所有异步结果均检查代次，避免失权后重新显示旧正文。
const props = defineProps<{ id: string; accountId: string }>()
const route = useRoute()
const emit = defineEmits<{ sessionExpired: [] }>()
const file = ref<FileView>()
const acls = ref<Acl[]>([])
const confirming = ref('')
const denial = ref<ApiError>()
const message = ref('')
const feedback = ref('')
const pending = ref<AccessRequest[]>([])
const receipt = ref<AccessRequest>()
const progressError = ref('')
const aclError = ref('')
const loading = ref(true)
const busy = ref(false)
const reason = ref('')
const wanted = ref('VIEW')
const previewText = ref<string>()
const previewImage = ref('')
const currentPage = ref(1)
const pageCount = ref(1)
const canDownload = computed(() => file.value?.permissions.includes('DOWNLOAD'))
const canRequest = computed(() => Array.isArray(denial.value?.details.requestablePermissions) ||
  (file.value?.permissions.includes('VIEW') && !canDownload.value))
const actions = computed(() => file.value ? ['DOWNLOAD'] : wanted.value.split(','))
const overlap = computed(() => pending.value.find(r => r.permissions.some(action => actions.value.includes(action))))
// 从失去查看权限的文件重新进入时，原来单独申请的下载权限仍可能待审。
// 此时允许选择未重叠的「仅查看」，不把同文件不同动作合并成一笔申请。
const chooseActions = computed(() => !file.value && !pending.value.some(row => row.permissions.includes('VIEW')))
const progress = computed(() => overlap.value ?? receipt.value)
const shareUrl = computed(() => new URL(`/files/${props.id}`, window.location.origin).href)
let generation = 0

function clearPreview() {
  previewText.value = undefined
  if (previewImage.value) URL.revokeObjectURL(previewImage.value)
  previewImage.value = ''
  currentPage.value = 1
  pageCount.value = 1
}
onUnmounted(() => { generation++; clearPreview() })

function expired(error: unknown) {
  if (error instanceof ApiError && error.status === 401) {
    emit('sessionExpired')
    return true
  }
  return false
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
    if (ticket === generation && !expired(error)) progressError.value = '暂时无法读取申请进度。'
  }
}

function rememberRequest(current: AccessRequest) {
  receipt.value = current
  const others = pending.value.filter(row => row.id !== current.id)
  pending.value = current.status === 'PENDING' ? [...others, current] : others
}

async function load(cause?: string) {
  const ticket = ++generation
  loading.value = true
  message.value = cause ?? ''
  feedback.value = ''
  progressError.value = ''
  aclError.value = ''
  denial.value = undefined
  file.value = undefined
  acls.value = []
  confirming.value = ''
  clearPreview()
  try {
    const current = await api<FileView>(`/files/${props.id}`)
    if (ticket !== generation) return
    file.value = current
    if (current.permissions.includes('MANAGE_ACL')) {
      try {
        const rows = await api<Acl[]>(`/files/${props.id}/acl`)
        if (ticket === generation) acls.value = rows
      } catch (error) {
        if (ticket === generation && !expired(error)) aclError.value = '暂时无法读取文件授权。'
      }
    }
  } catch (error) {
    if (ticket !== generation || expired(error)) return
    if (error instanceof ApiError && [403, 404].includes(error.status)) {
      denial.value = error
      message.value = '' // 仅显示服务器当前拒绝原因。
    } else message.value = errorMessage(error)
  } finally {
    if (ticket === generation) {
      if (canRequest.value || receipt.value) await loadProgress(ticket)
      if (ticket === generation) {
        loading.value = false
        await nextTick()
        if (ticket === generation) focusShareForm()
      }
    }
  }
}
onMounted(() => load())

function focusShareForm() {
  if (route.hash === '#share-create') document.getElementById('share-create')?.focus()
}
watch(() => route.hash, focusShareForm)

async function run(action: (ticket: number) => Promise<void>) {
  if (busy.value || loading.value) return
  busy.value = true
  const ticket = generation
  message.value = feedback.value = ''
  try { await action(ticket) }
  catch (error) {
    if (ticket !== generation || expired(error)) return
    if (error instanceof ApiError && [403, 404].includes(error.status)) {
      // 正文、下载或授权操作已被拒绝。立即清理旧内容，并用本次详情的权限集合重建操作。
      await load(error.message)
    } else message.value = errorMessage(error)
  } finally { busy.value = false }
}

/** 重复待审由服务端返回原编号。回读该笔申请即可继续跟踪，并避免重复提交。 */
function apply() {
  return run(async ticket => {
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

function preview(page = 1) {
  return run(async ticket => {
    clearPreview()
    const result = await previewPage(props.id, page)
    if (ticket !== generation) return
    const { blob } = result
    if (blob.type.startsWith('text/plain')) {
      const body = await blob.text()
      if (ticket !== generation) return
      previewText.value = body
    } else if (blob.type === 'image/png' || blob.type === 'image/jpeg') previewImage.value = URL.createObjectURL(blob)
    currentPage.value = result.page
    pageCount.value = result.total
  })
}

function download() {
  return run(async ticket => {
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

function revokeEntry(acl: Acl) {
  return run(async ticket => {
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
  <p v-if="denial && !(overlap && denial.code === 'ACCESS_REQUESTABLE')" class="notice" role="alert">{{ denial.message }}</p>
  <p v-if="message" class="notice" role="alert">{{ message }}
    <button v-if="!file && !denial && !loading" class="secondary-button" @click="load()">重新检查</button>
  </p>
  <p v-if="feedback" class="success-notice" role="status">{{ feedback }}</p>
  <section v-if="file" class="panel workflow-panel" aria-label="文件信息">
    <p>{{ file.owner.name }} · {{ securityLevelNames[file.securityLevel as SecurityLevel] ?? file.securityLevel }} · {{ file.sizeBytes.toLocaleString() }} 字节</p>
    <p v-if="!file.previewAvailable" class="muted">此格式不支持在线预览，获准后可下载原件。</p>
    <div class="workflow-actions">
      <button v-if="file.previewAvailable" class="secondary-button" :disabled="busy || loading" @click="preview()">查看正文</button>
      <button v-if="canDownload" class="primary-button" :disabled="busy || loading" @click="download">下载文件</button>
      <button class="secondary-button" :disabled="busy || loading" @click="load()">刷新权限</button>
    </div>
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
    :file="file" @session-expired="emit('sessionExpired')" />

  <section v-if="progress && !loading" class="panel workflow-panel" aria-labelledby="progress-title">
    <h2 id="progress-title">申请进度</h2>
    <p role="status">{{ permissionText(progress.permissions) }} · {{ requestStateText(progress.status) }}</p>
    <p v-if="progress.decisionReason">批复理由 · {{ progress.decisionReason }}</p>
    <p v-if="progress.grantStatus">此项授权 · {{ grantStateText(progress.grantStatus) }}</p>
    <div class="workflow-actions">
      <RouterLink class="secondary-button" :to="{ path: '/employee', query: { tab: 'requests', request: progress.id } }">查看我的申请</RouterLink>
      <button class="secondary-button" :disabled="busy" @click="load()">刷新进度</button>
    </div>
  </section>
  <p v-if="progressError" class="notice" role="alert">{{ progressError }} <button class="secondary-button" @click="load()">重试</button></p>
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
    <p v-if="aclError" role="alert">{{ aclError }} <button class="secondary-button" @click="load()">重试</button></p>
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
