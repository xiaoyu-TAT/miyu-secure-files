<script lang="ts">
/** 只记导航位置。每次登录得到独立的资料对象，退出后的下次登录不会恢复旧会话。 */
interface WorkspacePosition {
  search: string
  mineOnly: boolean
  filePage: number
  requestPage: number
  tab: 'files' | 'requests'
  scrollY: number
  focusId: string
}
const positions = new WeakMap<Profile, WorkspacePosition>()
</script>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { api, securityLevelNames } from '../api/workflow'
import type { AccessRequest, FileView, Page, Profile, SecurityLevel } from '../api/workflow'
import PaginationControls from './PaginationControls.vue'
import UploadFilePanel from './UploadFilePanel.vue'
import { useWorkspaceRead } from './workspaceRead'
import { displayTime, grantStateText, permissionText, requestStateText } from './workflowLabels'

/** 文件、本人记录与上传各有独立请求。导航缓存不持有文件正文、申请理由或凭据。 */
const props = defineProps<{ profile: Profile }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const sessionExpired = () => emit('sessionExpired')
const route = useRoute()
const router = useRouter()
const position: WorkspacePosition = positions.get(props.profile) ?? {
  search: '', mineOnly: false, filePage: 1, requestPage: 1, tab: 'files', scrollY: 0, focusId: '',
}
positions.set(props.profile, position)
const tab = ref(position.tab)
const search = ref(position.search)
const lookup = ref('')
const lookupError = ref('')
const uploadOpen = ref(false)
const uploadTrigger = ref<HTMLButtonElement>()
const uploadTitle = ref<HTMLElement>()
const size = 20
const { data: files, busy: filesBusy, error: filesError, read: readFiles } = useWorkspaceRead<Page<FileView>>(sessionExpired)
const { data: requests, busy: requestsBusy, error: requestsError, read: readRequests } = useWorkspaceRead<Page<AccessRequest>>(sessionExpired)
const { data: record, busy: recordBusy, error: recordError, read: readRecord, clear: clearRecord } = useWorkspaceRead<AccessRequest>(sessionExpired)
const requestId = computed(() => tab.value === 'requests' && typeof route.query.request === 'string' ? route.query.request : '')
let active = true
let restoreOnReturn = true
let uploadScroll = 0
const recoveryName = ref('')
const checkedName = ref('')

/** 权限或记录数量可能已改变；若末页消失，重新读取服务端给出的最后有效页。 */
async function loadPage<T>(path: string, page: number, signal: AbortSignal) {
  const fetchPage = (n: number) => api<Page<T>>(path + '&size=' + size + '&page=' + n, { signal })
  const result = await fetchPage(page)
  const last = Math.max(1, Math.ceil(result.total / size))
  return result.page > last ? fetchPage(last) : result
}

async function findFiles(page = position.filePage) {
  position.filePage = page
  const term = position.search
  const result = await readFiles(signal => loadPage<FileView>('/files?scope=' + (position.mineOnly ? 'MINE' : 'ALL') + '&q=' + encodeURIComponent(term), page, signal))
  if (result) {
    position.filePage = result.page
    if (recoveryName.value && recoveryName.value === term) checkedName.value = term
    if (tab.value === 'files') await restorePosition()
  }
}

async function findRequests(page = position.requestPage) {
  position.requestPage = page
  const result = await readRequests(signal => loadPage<AccessRequest>('/access-requests?scope=MINE', page, signal))
  if (result) {
    position.requestPage = result.page
    if (record.value) {
      const current = record.value
      requests.value = { ...result, items: result.items.map(row => row.id === current.id ? current : row) }
    }
    if (tab.value === 'requests') await restorePosition()
  }
}

async function findRecord() {
  const id = requestId.value
  if (!id) return clearRecord()
  const current = await readRecord(async signal => {
    const result = await api<AccessRequest>('/access-requests/' + encodeURIComponent(id), { signal })
    // 有审批权限的员工也可能收到他人记录的深链接。在本人区域内只显示当前人的这笔申请。
    if (result.applicant.id !== props.profile.id || result.id !== id) throw new Error('这笔申请不可用。')
    return result
  })
  // 历史列表与展开的批复使用同一笔最新结果，避免刷新后在一屏显示相互矛盾的结论。
  if (current && requests.value) {
    requests.value = { ...requests.value, items: requests.value.items.map(row => row.id === current.id ? current : row) }
  }
  if (active && tab.value === 'requests' && requests.value) await restorePosition()
}

function searchFiles() {
  position.search = search.value.trim()
  void findFiles(1)
}

function clearSearch() {
  position.mineOnly = false
  search.value = ''
  searchFiles()
}

function showTab(next: 'files' | 'requests', request?: string) {
  restoreOnReturn = false
  uploadOpen.value = false
  tab.value = next
  position.tab = next
  return router.replace({ name: 'employee', query: next === 'files' ? {} : { tab: next, request } })
}

watch(() => route.query.tab, next => {
  if (route.name !== 'employee') return
  if (next === 'requests' || next === 'files') position.tab = tab.value = next
}, { immediate: true })
watch(requestId, () => { if (route.name === 'employee') void findRecord() }, { immediate: true })

async function openProgress(id: string) {
  await showTab('requests', id)
  await nextTick()
  document.getElementById('request-progress')?.focus()
}

function rememberLink(event: MouseEvent) {
  const target = event.currentTarget
  if (target instanceof HTMLElement) position.focusId = target.id
  position.scrollY = window.scrollY
}

async function restorePosition() {
  if (!restoreOnReturn || (position.focusId.startsWith('record-file-') && recordBusy.value)) return
  restoreOnReturn = false
  await nextTick()
  if (!active) return
  if (position.focusId) document.getElementById(position.focusId)?.focus({ preventScroll: true })
  window.scrollTo(0, position.focusId ? position.scrollY : 0)
  position.focusId = ''
}

function openUpload() {
  restoreOnReturn = false
  uploadScroll = window.scrollY
  uploadOpen.value = true
  void nextTick(() => uploadTitle.value?.focus())
}

function closeUpload() {
  uploadOpen.value = false
  void nextTick(() => {
    uploadTrigger.value?.focus({ preventScroll: true })
    window.scrollTo(0, uploadScroll)
  })
}

function checkUpload(name: string) {
  showTab('files')
  search.value = name
  position.mineOnly = true
  recoveryName.value = name
  checkedName.value = ''
  searchFiles()
  void nextTick(() => document.getElementById('files-title')?.focus())
}

function openFile() {
  const id = lookup.value.trim().match(/(?:^|\/files\/)([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})\/?$/i)?.[1]
  if (id) {
    position.scrollY = window.scrollY
    position.focusId = 'file-lookup'
    void router.push({ name: 'file', params: { fileId: id } })
  } else lookupError.value = '请填写文件编号或密屿文件入口。'
}

onMounted(() => { void findFiles(); void findRequests() })
onBeforeUnmount(() => { active = false })
</script>

<template>
  <header class="page-intro"><h1>文件工作台</h1></header>
  <nav class="workspace-tasks" aria-label="文件工作台任务">
    <button class="secondary-button" :aria-pressed="!uploadOpen && tab === 'files'" @click="showTab('files')">可访问的文件</button>
    <button class="secondary-button" :aria-pressed="!uploadOpen && tab === 'requests'" @click="showTab('requests')">我的申请</button>
    <button ref="uploadTrigger" class="primary-button" aria-controls="upload-panel" :aria-expanded="uploadOpen"
      @click="uploadOpen ? closeUpload() : openUpload()">上传文件</button>
  </nav>

  <section v-show="uploadOpen" id="upload-panel" class="panel workflow-panel" aria-labelledby="upload-title">
    <div class="panel-heading">
      <h2 id="upload-title" ref="uploadTitle" tabindex="-1">上传文件</h2>
      <button class="secondary-button" @click="closeUpload">关闭上传</button>
    </div>
    <UploadFilePanel :checked-name="checkedName" @reset-check="checkedName = ''" @check-upload="checkUpload" @session-expired="sessionExpired" />
  </section>

  <section v-show="!uploadOpen && tab === 'files'" class="panel workflow-panel" aria-labelledby="files-title">
    <h2 id="files-title" tabindex="-1">可访问的文件</h2>
    <form class="inline-form" @submit.prevent="searchFiles">
      <label>搜索文件<input v-model="search" type="search" maxlength="180" /></label>
      <button class="secondary-button">搜索</button>
    </form>
    <p v-if="position.mineOnly" class="workflow-actions">仅查我上传的文件 <button class="secondary-button" @click="clearSearch">查看全部可访问文件</button></p>
    <details :open="position.focusId === 'file-lookup' || undefined">
      <summary>通过编号或链接打开文件</summary>
      <form class="inline-form lookup-form" @submit.prevent="openFile">
        <label>文件入口<input id="file-lookup" v-model="lookup" placeholder="文件编号或链接" required /></label>
        <button class="secondary-button">打开文件</button>
      </form>
      <p v-if="lookupError" class="notice" role="alert">{{ lookupError }}</p>
    </details>
    <p v-if="filesBusy" role="status">正在读取文件…</p>
    <div v-else-if="filesError">
      <p class="notice" role="alert">无法读取文件列表。{{ filesError }}</p>
      <button class="secondary-button" @click="findFiles()">重试文件列表</button>
    </div>
    <template v-else-if="files">
      <ul v-if="files.items.length" class="workflow-list">
        <li v-for="file in files.items" :key="file.id">
          <RouterLink :id="'open-' + file.id" :to="{ name: 'file', params: { fileId: file.id } }" @click="rememberLink">{{ file.name }}</RouterLink>
          <small>{{ file.owner.name }} · {{ securityLevelNames[file.securityLevel as SecurityLevel] ?? file.securityLevel }}</small>
          <RouterLink v-if="file.permissions.includes('SHARE') && file.securityLevel !== 'RESTRICTED'" :id="'share-' + file.id"
            :to="{ name: 'file', params: { fileId: file.id }, hash: '#share-create' }" @click="rememberLink">分享此文件</RouterLink>
        </li>
      </ul>
      <div v-else-if="position.search">
        <p>没有匹配的文件。</p><button class="secondary-button" @click="clearSearch">清除搜索</button>
      </div>
      <p v-else>暂无可访问的文件。</p>
      <PaginationControls :page="files.page" :size="files.size" :total="files.total" :busy="filesBusy" @change="findFiles" />
    </template>
  </section>

  <section v-show="!uploadOpen && tab === 'requests'" class="panel workflow-panel" aria-labelledby="mine-title">
    <h2 id="mine-title">我的申请</h2>
    <section v-if="requestId" class="record-detail" aria-label="申请进度">
      <div class="panel-heading">
        <h3 id="request-progress" tabindex="-1">申请进度</h3>
        <button class="secondary-button" :disabled="recordBusy" @click="findRecord">刷新进度</button>
      </div>
      <p v-if="recordBusy" role="status">正在读取申请进度…</p>
      <p v-else-if="recordError" class="notice" role="alert">{{ recordError }}</p>
      <template v-else-if="record">
        <strong>{{ record.fileName ?? '文件申请' }}</strong>
        <dl>
          <dt>申请状态</dt><dd>{{ requestStateText(record.status) }}</dd>
          <dt>申请权限</dt><dd>{{ permissionText(record.permissions) }}</dd>
          <dt>申请理由</dt><dd>{{ record.reason }}</dd>
          <template v-if="record.createdAt"><dt>提交时间</dt><dd>{{ displayTime(record.createdAt) }}</dd></template>
          <template v-if="record.decisionReason"><dt>{{ record.status === 'REJECTED' ? '驳回理由' : '批复说明' }}</dt><dd>{{ record.decisionReason }}</dd></template>
          <template v-if="record.decidedAt"><dt>决定时间</dt><dd>{{ displayTime(record.decidedAt) }}</dd></template>
          <template v-if="record.grantStatus"><dt>此项授权</dt><dd>{{ grantStateText(record.grantStatus) }}</dd></template>
          <template v-if="record.expiresAt"><dt>授权截止</dt><dd>{{ displayTime(record.expiresAt) }}</dd></template>
        </dl>
        <RouterLink :id="'record-file-' + record.id" :to="{ name: 'file', params: { fileId: record.fileId } }" @click="rememberLink">{{
          record.status === 'REJECTED' || ['REVOKED', 'EXPIRED'].includes(record.grantStatus ?? '') ? '前往文件查看能否重新申请' : '前往文件'
        }}</RouterLink>
      </template>
    </section>
    <p v-if="requestsBusy" role="status">正在读取申请…</p>
    <div v-else-if="requestsError">
      <p class="notice" role="alert">无法读取申请列表。{{ requestsError }}</p>
      <button class="secondary-button" @click="findRequests()">重试申请列表</button>
    </div>
    <template v-else-if="requests">
      <ul v-if="requests.items.length" class="workflow-list">
        <li v-for="item in requests.items" :key="item.id">
          <div><strong>{{ item.fileName ?? '文件申请' }}</strong>
            <small class="request-summary">{{ permissionText(item.permissions) }} · {{ requestStateText(item.status) }}<template v-if="item.grantStatus"> · 此项授权{{ grantStateText(item.grantStatus) }}</template></small>
          </div>
          <button class="secondary-button" @click="openProgress(item.id)">查看进度</button>
        </li>
      </ul>
      <p v-else>暂无申请。</p>
      <PaginationControls :page="requests.page" :size="requests.size" :total="requests.total" :busy="requestsBusy" @change="findRequests" />
    </template>
  </section>
</template>

<style scoped>
.workspace-tasks, .panel-heading { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.workspace-tasks .primary-button { margin-inline-start: auto; }
.workspace-tasks [aria-pressed="true"] { border-color: var(--mint); color: var(--mint); }
.panel-heading { justify-content: space-between; }
summary { cursor: pointer; color: var(--mint); }
.lookup-form { margin-block-start: 10px; }
.record-detail { display: grid; gap: 12px; padding: 14px; border: 1px solid var(--border); border-radius: 10px; overflow-wrap: anywhere; }
.record-detail h3 { margin: 0; font-size: 16px; }
.record-detail dl { display: grid; grid-template-columns: max-content minmax(0,1fr); gap: 6px 14px; margin: 0; }
.record-detail dt { color: var(--muted); }
.record-detail dd { margin: 0; }
.record-detail a { color: var(--mint); text-decoration: underline; }
.request-summary { display: block; }
.workflow-list li > div { overflow-wrap: anywhere; }
</style>
