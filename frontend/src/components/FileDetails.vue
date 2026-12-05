<script setup lang="ts">
import ShareForm from './ShareForm.vue'
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { api, ApiError, downloadFile, errorMessage, previewPage, revoke, submitJson } from '../api/workflow'
import type { AccessRequest, Acl, FileView } from '../api/workflow'

const props = defineProps<{ id: string }>()
const route = useRoute()
const emit = defineEmits<{ sessionExpired: [] }>()
const file = ref<FileView>()
const acls = ref<Acl[]>([])
const denial = ref<ApiError>()
const message = ref('')
const feedback = ref('')
const loading = ref(true)
const busy = ref(false)
const reason = ref('')
const wanted = ref('VIEW')
const previewText = ref<string>()
const previewImage = ref('')
const currentPage = ref(1)
const pageCount = ref(1)
const canDownload = computed(() => file.value?.permissions.includes('DOWNLOAD'))
const canRequest = computed(() => denial.value?.details.requestablePermissions ||
  (file.value?.permissions.includes('VIEW') && !canDownload.value))
const shareUrl = computed(() => new URL(`/files/${props.id}`, window.location.origin).href)

function clearPreview() {
  previewText.value = undefined
  if (previewImage.value) URL.revokeObjectURL(previewImage.value)
  previewImage.value = ''
  currentPage.value = 1
  pageCount.value = 1
}
onUnmounted(clearPreview)

async function load() {
  loading.value = true
  denial.value = undefined
  file.value = undefined
  clearPreview()
  try {
    file.value = await api<FileView>(`/files/${props.id}`)
    if (file.value.permissions.includes('MANAGE_ACL')) acls.value = await api<Acl[]>(`/files/${props.id}/acl`)
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else if (error instanceof ApiError) denial.value = error
    else message.value = errorMessage(error)
  } finally {
    loading.value = false
    await nextTick()
    focusShareForm()
  }
}
onMounted(load)

function focusShareForm() {
  if (route.hash === '#share-create') document.getElementById('share-create')?.focus()
}
watch(() => route.hash, focusShareForm)

async function run(action: () => Promise<void>) {
  busy.value = true
  message.value = ''
  feedback.value = ''
  try { await action() }
  catch (error) {
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else message.value = errorMessage(error)
  } finally { busy.value = false }
}

function apply() {
  return run(async () => {
    const permissions = file.value ? ['DOWNLOAD'] : wanted.value.split(',')
    await submitJson<AccessRequest>(`/files/${props.id}/access-requests`, { permissions, reason: reason.value })
    reason.value = ''
    feedback.value = '申请已提交，等待审批。'
  })
}

function preview(page = 1) {
  return run(async () => {
    // PDF 逐页获取 PNG。翻页也会重新走服务器查看授权，失权时清除旧预览。
    let result: Awaited<ReturnType<typeof previewPage>>
    try { result = await previewPage(props.id, page) }
    catch (error) { clearPreview(); throw error }
    clearPreview()
    const { blob } = result
    currentPage.value = result.page
    pageCount.value = result.total
    if (blob.type.startsWith('text/plain')) previewText.value = await blob.text()
    else if (blob.type === 'image/png' || blob.type === 'image/jpeg') previewImage.value = URL.createObjectURL(blob)
  })
}

function download() {
  return run(async () => {
    // 每次操作都向服务器请求正文。先前显示的按钮无法绕过到期或撤权。
    const url = URL.createObjectURL(await downloadFile(props.id))
    const link = document.createElement('a')
    link.href = url
    link.download = file.value?.name ?? '文件'
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(url), 1000)
    feedback.value = '下载已开始。'
  })
}

function revokeEntry(id: string) {
  return run(async () => {
    await revoke(props.id, id)
    acls.value = await api<Acl[]>(`/files/${props.id}/acl`)
    feedback.value = '授权已撤销。'
  })
}
</script>

<template>
  <header class="page-intro"><h1>{{ file?.name ?? '文件入口' }}</h1></header>
  <p v-if="loading" role="status">正在检查访问权限…</p>
  <p v-if="denial" class="notice" role="alert">{{ denial.message }}</p>
  <p v-if="message" class="notice" role="alert">{{ message }}</p>
  <p v-if="feedback" class="success-notice" role="status">{{ feedback }}</p>

  <section v-if="file" class="panel workflow-panel" aria-label="文件信息">
    <p>{{ file.owner.name }} · {{ file.securityLevel }} · {{ file.sizeBytes.toLocaleString() }} 字节</p>
    <!-- 文件是否能预览来自后端标记。仅附件格式的页面只展示元数据，下载仍依据当前 ACL。 -->
    <p v-if="!file.previewAvailable" class="muted">此格式不支持在线预览，获准后可下载原件。</p>
    <div class="workflow-actions">
      <button v-if="file.previewAvailable" class="secondary-button" :disabled="busy" @click="preview()">查看正文</button>
      <button v-if="canDownload" class="primary-button" :disabled="busy" @click="download">下载文件</button>
      <button class="secondary-button" :disabled="busy || loading" @click="load">刷新权限</button>
    </div>
    <pre v-if="previewText !== undefined" class="preview-text">{{ previewText }}</pre>
    <img v-if="previewImage" :src="previewImage" alt="文件预览" class="preview-image" />
    <div v-if="pageCount > 1" class="workflow-actions" aria-label="PDF 预览分页">
      <button class="secondary-button" :disabled="busy || currentPage <= 1" @click="preview(currentPage - 1)">上一页</button>
      <span>第 {{ currentPage }} / {{ pageCount }} 页</span>
      <button class="secondary-button" :disabled="busy || currentPage >= pageCount" @click="preview(currentPage + 1)">下一页</button>
    </div>
    <label v-if="file.permissions.includes('MANAGE_ACL')">申请入口链接<input :value="shareUrl" readonly /></label>
  </section>

  <ShareForm v-if="file?.permissions.includes('SHARE') && file.securityLevel !== 'RESTRICTED'"
    :file="file" @session-expired="emit('sessionExpired')" />

  <section v-if="canRequest" class="panel workflow-panel" aria-labelledby="request-title">
    <h2 id="request-title">{{ file ? '申请下载权限' : '申请文件权限' }}</h2>
    <form @submit.prevent="apply">
      <label v-if="!file">申请权限<select v-model="wanted"><option value="VIEW">仅查看</option><option value="VIEW,DOWNLOAD">查看及下载</option></select></label>
      <label>申请理由<textarea v-model="reason" required maxlength="500" rows="3"></textarea></label>
      <button class="primary-button" :disabled="busy">提交申请</button>
    </form>
  </section>

  <section v-if="file?.permissions.includes('MANAGE_ACL')" class="panel workflow-panel" aria-labelledby="acl-title">
    <h2 id="acl-title">文件授权</h2>
    <ul v-if="acls.length" class="workflow-list">
      <li v-for="acl in acls" :key="acl.id">
        <span>{{ acl.subjectName }} · {{ acl.permissions.join(' / ') }} · {{ acl.status }}</span>
        <button v-if="acl.status !== 'REVOKED'" class="secondary-button" :disabled="busy" @click="revokeEntry(acl.id)">撤销授权</button>
      </li>
    </ul>
    <p v-else>暂无直接授权。</p>
  </section>
</template>
