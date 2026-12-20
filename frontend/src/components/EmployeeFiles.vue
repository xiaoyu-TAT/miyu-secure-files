<script lang="ts">
/** 只记导航位置。每次登录得到独立的资料对象，退出后的下次登录不会恢复旧会话。 */
type Scope = 'ALL' | 'MINE' | 'SHARED' | 'PERSONAL' | 'FAVORITES' | 'RECENT'
interface WorkspacePosition {
  parent: string | null
  search: string                    // 上次提交的文件检索词，不随输入草稿即时变化
  scope: Scope                       // 当前列表的可见范围
  level: string                     // 文件密级，空值表示不限
  order: string                     // 文件列表排序代码
  status: string                    // 本人申请的审批进度筛选项
  filePage: number                  // 返回文件列表时恢复的页码
  requestPage: number               // 本人申请列表的独立页码
  scrollY: number                   // 打开详情前的纵向滚动距离，单位为像素
  focusId: string                   // 返回列表时需要重新聚焦的元素编号
}
const positions = new WeakMap<Profile, WorkspacePosition>()
</script>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { api, ApiError, errorMessage, securityLevelNames, setFavorite, requestStates, uploadLookupTerm } from '../api/workflow'
import type { AccessRequest, FileView, Page, Profile, SecurityLevel } from '../api/workflow'
import PaginationControls from './PaginationControls.vue'
import WorkspaceDistribution from './WorkspaceDistribution.vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import FileItemDialog from './FileItemDialog.vue'
import UploadFilePanel from './UploadFilePanel.vue'
import { useWorkspaceRead } from './workspaceRead'
import { byteCount, directDeadlines, displayTime, grantStateText, permissionText, requestStateText } from './workflowLabels'

/** 文件、本人记录与上传各有独立请求。导航缓存不持有文件正文、申请理由或凭据。 */
const props = defineProps<{
  profile: Profile  // 当前会话的账号和权限，同时用作本次导航状态的索引
}>()
const emit = defineEmits<{ sessionExpired: [] }>()
const sessionExpired = () => emit('sessionExpired')
const route = useRoute()
const router = useRouter()
const position: WorkspacePosition = positions.get(props.profile) ?? {
  search: '', scope: 'ALL', parent: null, level: '', order: 'UPDATED_DESC', status: '',
  filePage: 1, requestPage: 1, scrollY: 0, focusId: '',
}
positions.set(props.profile, position)
// URL 只选择视图。关键词和筛选留在本次登录的内存中，浏览器返回详情上一页时恢复。
const tab = computed(() => route.query.tab === 'requests' ? 'requests' : 'files')
const headings: Record<Scope, string> = {
  ALL: '文件工作台', PERSONAL: '我的空间', MINE: '我上传的', SHARED: '授权给我的', FAVORITES: '我的收藏', RECENT: '最近使用',
}
const scope = computed<Scope>(() => {
  const value = route.query.scope
  return tab.value === 'files' && typeof value === 'string' && Object.hasOwn(headings, value) ? value as Scope : 'ALL'
})
const parent = computed(() => scope.value === 'PERSONAL' && typeof route.query.folder === 'string' ? route.query.folder : null)
const heading = computed(() => tab.value === 'requests' ? '我的申请' : headings[scope.value])
const summaryRevision = ref(0)
const editor = ref<{ item?: FileView }>()
const changing = ref('')
const note = ref('')
const savedTarget = ref<{ folder?: string; trash?: boolean }>()
const actionError = ref('')
const { data: path, error: pathError, read: readPath, clear: clearPath } = useWorkspaceRead<{ id: string; name: string }[]>(sessionExpired)
const folderLink = (id?: string) => ({ name: 'employee', query: { scope: 'PERSONAL', folder: id } })
function loadPath() {
  clearPath()
  const id = parent.value
  if (id) void readPath(signal => api<{ id: string; name: string }[]>('/folders/' + encodeURIComponent(id) + '/path', { signal }))
}

/** 编辑完成后回读当页。移走最后一项时由分页方法回到上一页。 */
async function saved(message: string, trashed = false, folder?: string) {
  savedTarget.value = { folder, trash: trashed }
  // 回收会改变在用文件分布。仅改名或移动目录时保留现有统计和焦点。
  if (trashed) summaryRevision.value++
  editor.value = undefined
  note.value = message
  actionError.value = ''
  await findFiles()
  await nextTick()
  focusList()
}

/** 收藏成功后只更新对应的行。若正在收藏列表移除，则回读分页及总数。 */
async function favorite(item: FileView) {
  if (changing.value) return
  savedTarget.value = undefined
  changing.value = item.id
  const current = files.value
  note.value = actionError.value = ''
  try {
    await setFavorite(item.id, !item.favorite)
    if (!active || !current || files.value !== current) return
    const marked = !item.favorite
    note.value = marked ? '已添加到我的收藏。' : '已取消收藏。'
    if (!marked && scope.value === 'FAVORITES') {
      await findFiles()
      focusList()
    } else files.value = { ...current, items: current.items.map(row => row.id === item.id ? { ...row, favorite: marked } : row) }
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 401) return sessionExpired()
    if (active && files.value === current) {
      actionError.value = '请核对当前列表。' + errorMessage(cause)
      await findFiles()
    }
  } finally { changing.value = '' }
}
const level = ref(position.level)
const status = ref(position.status)
const order = ref(position.order)

/** 根据当前分页区域选择标题，筛选生效后让键盘用户能从新结果开头继续操作。 */
function focusList() {
  document.getElementById(tab.value === 'requests' ? 'mine-title' : 'files-title')?.focus()
}
// 只在未筛选的第一页摘取近期记录。其他页中的前几行不能代表最近提交的申请。
const recent = computed(() => requests.value?.page === 1 && !status.value ? requests.value.items.slice(0, 3) : [])
const search = ref(position.search)
// 没有最近申请时，把空白区用于直接打开文件。仅保留一个输入框，返回列表时能恢复原焦点。
const quickEntry = computed(() => scope.value === 'ALL' && !requestId.value &&
  (tab.value === 'requests' || (!requestsBusy.value && !requestsError.value && !recent.value.length)))
// 有历史申请时，窄屏优先让人看到已提交的记录。首次申请仍直接显示入口。
const compactLookup = computed(() => tab.value === 'files' || !!requests.value?.total || !!status.value)
const entryExpanded = ref(position.focusId === 'file-lookup')
const lookup = ref('')
const lookupError = ref('')
// 初次打开才请求上传策略和成员目录。关闭面板时保留草稿，撤去权限后立即卸载。
const uploadMounted = ref(false)
const uploadOpen = ref(false)
const canUpload = computed(() => props.profile.permissions.includes('UPLOAD_FILES'))
const canRequestAccess = computed(() => props.profile.permissions.includes('REQUEST_ACCESS'))
// 角色配置刷新时关闭上传并卸载草稿。文件与本人已有申请仍按各自的读取规则展示。
watch(canUpload, allowed => {
  if (!allowed) {
    uploadMounted.value = uploadOpen.value = false
    resetCheck()
  }
})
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
// 同名前缀或另一个目录的查询不能解锁重试。每次核对单独保存全名、搜索词、范围和原目录。
const recovery = ref<{ name: string, term: string, scope: Scope, parent: string | null }>()
const checkedName = ref('')
function resetCheck() {
  recovery.value = undefined
  checkedName.value = ''
}

/** 权限或记录数量可能已改变；若末页消失，重新读取服务端给出的最后有效页。 */
async function loadPage<T>(path: string, page: number, signal: AbortSignal) {
  const fetchPage = (n: number) => api<Page<T>>(path + '&size=' + size + '&page=' + n, { signal })
  const result = await fetchPage(page)
  const last = Math.max(1, Math.ceil(result.total / size))
  return result.page > last ? fetchPage(last) : result
}

/** 按已提交的关键词、范围、密级和排序读取文件。只有当前请求成功后才更新页码并回传上传核对状态。 */
async function findFiles(page = position.filePage) {
  position.filePage = page
  const term = position.search
  const target = recovery.value
  const inspecting = target && target.term === term && target.parent === parent.value && target.scope === scope.value && !level.value
  const params = new URLSearchParams({ scope: scope.value, q: term, sort: order.value })
  if (inspecting || scope.value === 'MINE' || scope.value === 'ALL') params.set('kind', 'FILE')
  if (parent.value) params.set('parentId', parent.value)
  if (level.value) params.set('securityLevel', level.value)
  const result = await readFiles(signal => loadPage<FileView>('/files?' + params, page, signal))
  if (result) {
    position.filePage = result.page
    // 仅证明用户可以核对查询结果，是否保存成功仍由用户看完整名称、位置及内容判断。
    if (inspecting && target === recovery.value) checkedName.value = target.name
    if (tab.value === 'files') await restorePosition()
  }
}

/** 只查询本人申请。合并已展开申请的最新详情，避免旧分页响应把刚读到的批复覆盖掉。 */
async function findRequests(page = position.requestPage) {
  position.requestPage = page
  const filter = status.value ? '&status=' + status.value : ''
  const result = await readRequests(signal => loadPage<AccessRequest>('/access-requests?scope=MINE' + filter, page, signal))
  if (result) {
    position.requestPage = result.page
    if (record.value && (!status.value || status.value === record.value.status)) {
      const current = record.value
      requests.value = { ...result, items: result.items.map(row => row.id === current.id ? current : row) }
    }
    if (tab.value === 'requests' || position.focusId === 'file-lookup') await restorePosition()
  }
}

/** 按路由指定的申请单编号读详情，核对申请人并同步同页列表。移除编号时清空旧详情。 */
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
  if (current && status.value && current.status !== status.value) {
    // 处理中刷新可能读到新批复。保留详情，但列表要重新统计，不能把已处理的记录塞回待审页。
    await findRequests()
  } else if (current && requests.value) {
    requests.value = { ...requests.value, items: requests.value.items.map(row => row.id === current.id ? current : row) }
  }
  if (active && tab.value === 'requests' && requests.value) await restorePosition()
}

// 撤回与批复可能同时发生。无论操作结果如何都回读本人详情和列表，避免误报成功或自动重发。
const withdrawFor = ref('')
const withdrawing = ref(false)
const withdrawProblem = ref('')
watch(requestId, () => { withdrawFor.value = withdrawProblem.value = '' })
async function withdraw() {
  const id = requestId.value
  if (!id || id !== withdrawFor.value || withdrawing.value || record.value?.status !== 'PENDING') return
  withdrawing.value = true
  withdrawProblem.value = ''
  try {
    await api<AccessRequest>('/access-requests/' + encodeURIComponent(id) + '/withdrawal', { method: 'POST' })
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 401) return sessionExpired()
    if (active && id === requestId.value) withdrawProblem.value = errorMessage(cause) + ' 请核对最新状态。'
  } finally {
    withdrawing.value = false
    if (active && id === requestId.value) {
      withdrawFor.value = ''
      await findRecord()
      if (active && id === requestId.value) await findRequests()
    }
  }
}

/** 将输入区草稿写入本次登录的筛选状态，并从第一页重新检索。 */
function searchFiles() {
  position.order = order.value
  position.level = level.value
  position.search = search.value.trim()
  void findFiles(1)
}

/** 恢复不限密级和空关键词，保留当前文件范围及排序。 */
function clearSearch() {
  level.value = ''
  search.value = ''
  searchFiles()
}

/** 切换申请状态时关闭已展开的单笔批复，避免旧详情与新列表条件不一致。 */
function filterRequests(value: string) {
  position.status = status.value = value
  if (requestId.value) void showTab('requests')
  void findRequests(1)
}

/** 从全量分布选中类别时同时清空旧关键词，避免将交集误读成该类全部记录。 */
function selectGroup(key: string) {
  if (tab.value === 'requests') filterRequests(key)
  else {
    search.value = ''
    level.value = key
    searchFiles()
  }
  void nextTick(focusList)
}

/** 切换文件与本人申请视图，可选定位一张申请单。主动切换时不恢复旧滚动位置。 */
function showTab(next: 'files' | 'requests', request?: string) {
  restoreOnReturn = false
  uploadOpen.value = false
  return router.push({ name: 'employee', query: next === 'files' ? {} : { tab: next, request } })
}

// 同路径的侧栏快捷入口也要切换查询，不能只在组件首次挂载时读取。
// 侧栏换范围时重置搜索；从文件详情返回同一范围时保留原页和焦点。
function syncView() {
  if (route.name !== 'employee') return
  uploadOpen.value = false
  editor.value = undefined
  if (tab.value === 'requests') {
    void findRequests()
    return
  }
  loadPath()
  if (position.scope !== scope.value || position.parent !== parent.value) {
    position.parent = parent.value
    note.value = actionError.value = ''
    position.order = order.value = scope.value === 'RECENT' ? 'ACCESSED_DESC' : 'UPDATED_DESC'
    position.scope = scope.value
    position.filePage = 1
    position.search = search.value = ''
    position.level = level.value = ''
    position.focusId = ''
  }
  void findFiles()
  if (scope.value === 'ALL') {
    position.status = status.value = ''
    void findRequests(1)
  }
}
watch([tab, scope, parent], syncView)
// 重新打开同一列表的记录时，上一条文件入口错误不应覆盖新上下文。
watch(lookup, () => { lookupError.value = '' })
watch(requestId, () => { if (route.name === 'employee') void findRecord() }, { immediate: true })

/** 按申请编号进入本人记录页，等待进度区渲染后再聚焦。 */
async function openProgress(id: string) {
  await showTab('requests', id)
  await nextTick()
  document.getElementById('request-progress')?.focus()
}

/** 离开列表前记住触发元素及滚动位置，让回退时能继续查看同一行。 */
function rememberLink(event: MouseEvent) {
  const target = event.currentTarget
  if (target instanceof HTMLElement) position.focusId = target.id
  position.scrollY = window.scrollY
}

/** 等列表和需要的回执渲染完毕后仅恢复一次位置，普通刷新不打断用户当前阅读。 */
async function restorePosition() {
  // 入口位置由最近申请决定。两个列表的响应顺序不固定，待入口稳定后再恢复焦点。
  if (position.focusId === 'file-lookup' && requestsBusy.value) return
  if (!restoreOnReturn || (position.focusId.startsWith('record-file-') && recordBusy.value)) return
  restoreOnReturn = false
  await nextTick()
  if (!active) return
  if (position.focusId) document.getElementById(position.focusId)?.focus({ preventScroll: true })
  window.scrollTo(0, position.focusId ? position.scrollY : 0)
  position.focusId = ''
}

/** 具备上传权限才挂载表单，保存原位置并聚焦面板标题。 */
function openUpload() {
  if (!canUpload.value) return
  restoreOnReturn = false
  uploadScroll = window.scrollY
  uploadMounted.value = uploadOpen.value = true
  void nextTick(() => uploadTitle.value?.focus())
}

/** 隐藏表单但保留同一会话内的草稿，关闭后回到原按钮和滚动位置。 */
function closeUpload() {
  uploadOpen.value = false
  void nextTick(() => {
    uploadTrigger.value?.focus({ preventScroll: true })
    window.scrollTo(0, uploadScroll)
  })
}

/** 不跳离队列，也不将焦点移到列表。同步最新统计，避免回到文件列表时仍看到旧页。 */
function syncUploads() {
  summaryRevision.value++
  if (tab.value === 'files') void findFiles()
}

/** 接收上传组件发出的待核对文件名。先查本人文件，再由用户决定是否重试，避免重复上传。 */
async function checkUpload(name: string, personal: boolean) {
  // 目录中的文件只在原位置核对，保留未完成草稿及其目标。其余入口从本人上传范围查找。
  restoreOnReturn = false
  uploadOpen.value = false
  checkedName.value = ''
  position.scope = personal ? 'PERSONAL' : 'MINE'
  position.parent = parent.value
  position.search = search.value = uploadLookupTerm(name)
  recovery.value = { name, term: position.search, scope: position.scope, parent: position.parent }
  position.level = level.value = ''
  position.filePage = 1
  if (scope.value === position.scope) searchFiles()
  else await router.push({ name: 'employee', query: { scope: position.scope } })
  void nextTick(focusList)
}

/** 无障碍名称以可见动作开头。同名文件追加申请编号末段，完整编号仍在详情中可核对。 */
function requestLabel(action: string, item: AccessRequest) {
  return action + '，' + (item.fileName ?? '文件申请') + '，申请 ' + item.id.slice(-8)
}

async function closeProgress() {
  const id = requestId.value
  await showTab('requests')
  await nextTick()
  const button = document.getElementById('progress-' + id)
  if (button) button.focus()
  else focusList()
}

/** 只识别当前实例的文件入口或纯编号，绝不探测用户粘贴的远程网址。
 * 只允许当前文件入口的管理参数。旧版引用带有版本限制，不可降级为当前版本。
 */
function openFile(manage = false) {
  const raw = lookup.value.trim()
  const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i
  lookupError.value = ''
  let id = raw
  if (!uuid.test(raw)) {
    try {
      const url = new URL(raw, window.location.origin)
      id = url.pathname.match(/^\/files\/([^/]+)\/?$/)?.[1] ?? ''
      if (url.origin !== location.origin || url.username || url.password || !uuid.test(id) ||
          [...url.searchParams.keys()].some(key => key !== 'manage')) throw new Error()
    } catch {
      lookupError.value = '请填写文件编号或当前工作台的文件入口。限时邀请请直接在浏览器中打开。'
      return
    }
  }
  position.scrollY = window.scrollY
  position.focusId = 'file-lookup'
  void router.push({ name: 'file', params: { fileId: id }, query: manage ? { manage: '1' } : {} })
}

/** 按扩展名选择列表图标。能否预览和上传仍由服务端检查格式及内容。 */
function fileType(name: string) {
  const ext = name.split('.').at(-1)?.toLowerCase()
  if (ext === 'pdf') return 'pdf'
  if (ext === 'docx' || ext === 'txt') return 'document'
  if (ext === 'xlsx') return 'sheet'
  if (ext === 'pptx') return 'slide'
  return 'other'
}
onMounted(syncView)
// 从提醒打开相同入口时同步申请进度或个人授权列表，不重新挂载上传表单。
defineExpose({ refreshReminder: () => { syncView(); if (requestId.value) void findRecord() } })
onBeforeUnmount(() => { active = false })
</script>

<template>
  <div class="files-headline">
  <header class="page-intro files-heading">
    <h1>{{ heading }}</h1>
    <p v-if="tab === 'requests'">查看审批结果、驳回理由和每笔授权的有效期。</p>
    <p v-else-if="scope === 'SHARED'">这里显示直接授权给你的文件，截止时间按上海时间显示。收到的邀请请从分享链接打开。</p>
    <p v-else-if="scope === 'MINE'">查看本人上传的文件，核对密级和管理授权。</p>
    <p v-else-if="scope === 'PERSONAL'">整理个人文件夹。移动文件不会改变现有授权。</p>
    <p v-else-if="scope === 'FAVORITES'">收藏仅自己可见，文件访问权限由所有者管理。</p>
    <p v-else-if="scope === 'RECENT'">仅显示最近成功预览或下载且现在仍可打开的文件。</p>
    <p v-else>查找可访问的文件，跟进你的访问申请。</p>
  </header>
  <nav class="workspace-tasks" aria-label="文件工作台任务">
    <div class="task-switcher">
    <button class="secondary-button" :aria-pressed="!uploadOpen && tab === 'files' && scope === 'ALL'" @click="showTab('files')">可访问的文件</button>
    <button class="secondary-button" :aria-pressed="!uploadOpen && tab === 'requests'" @click="showTab('requests')">我的申请</button>
    </div>
    <button v-if="canUpload" ref="uploadTrigger" class="primary-button" aria-controls="upload-panel" :aria-expanded="uploadOpen"
      @click="uploadOpen ? closeUpload() : openUpload()"><WorkspaceGlyph name="upload" />上传文件</button>
  </nav>
  </div>

  <section v-if="canUpload && uploadMounted" v-show="uploadOpen" id="upload-panel" class="panel workflow-panel" aria-labelledby="upload-title">
    <div class="panel-heading">
      <h2 id="upload-title" ref="uploadTitle" tabindex="-1">上传文件</h2>
      <button class="secondary-button" @click="closeUpload">关闭上传</button>
    </div>
    <UploadFilePanel :visible="uploadOpen" :personal="scope === 'PERSONAL'" :parent-id="parent" :folder-name="path?.at(-1)?.name" :checked-name="checkedName"
      @reset-check="resetCheck" @check-upload="checkUpload" @session-expired="sessionExpired" @batch-settled="syncUploads" />
  </section>

  <FileItemDialog v-if="editor" :item="editor.item" :parent="parent" @close="editor = undefined"
    @saved="saved" @session-expired="sessionExpired" />
  <div v-if="scope === 'ALL' && !requestId" v-show="!uploadOpen" class="panel file-overview" :class="{ 'compact-lookup': compactLookup }">
    <WorkspaceDistribution :key="summaryRevision" :mode="tab" :selected="tab === 'files' ? level : status" @select="selectGroup" @session-expired="sessionExpired" />
    <section v-if="!quickEntry" class="recent-requests" aria-label="最近提交的申请">
      <div class="panel-heading">
        <h2>最近提交的申请</h2>
        <button type="button" @click="showTab('requests')">查看全部<WorkspaceGlyph name="chevron-right" /></button>
      </div>
      <p v-if="requestsBusy" role="status">正在读取申请…</p>
      <p v-else-if="requestsError">暂时无法读取。<button type="button" @click="findRequests(1)">重新读取</button></p>
      <template v-else-if="recent.length">
        <button v-for="item in recent" :key="item.id" type="button" class="recent-item"
          :title="item.fileName ?? '文件申请'" @click="openProgress(item.id)">
          <span>{{ item.fileName ?? '文件申请' }}</span>
          <small :data-status="item.status">{{ requestStateText(item.status) }}</small>
        </button>
      </template>
    </section>
    <section v-else class="workflow-panel request-lookup" :class="{ 'entry-expanded': entryExpanded }">
      <button v-if="compactLookup" type="button" class="lookup-toggle" aria-controls="lookup-body"
        :aria-expanded="entryExpanded" @click="entryExpanded = !entryExpanded">
        <WorkspaceGlyph name="link" />通过编号或链接打开文件
      </button>
      <div id="lookup-body">
        <h2><WorkspaceGlyph name="link" />通过编号或链接打开文件</h2>
        <p>{{ canRequestAccess ? '收到同事发来的文件入口后，在这里核对权限或申请访问。' : '查看已获授权的文件。当前账号不能提交新申请。' }}</p>
        <form class="inline-form" @submit.prevent="openFile()">
          <label><input id="file-lookup" aria-label="文件入口" v-model="lookup" @focus="entryExpanded = true" placeholder="文件编号或链接" required /></label>
          <button class="secondary-button">打开文件</button>
          <button v-if="tab === 'files'" type="button" class="secondary-button" @click="openFile(true)">管理授权</button>
        </form>
        <p v-if="lookupError" class="notice" role="alert">{{ lookupError }}</p>
      </div>
    </section>
  </div>

  <section v-show="!uploadOpen && tab === 'files'" class="panel workflow-panel" aria-labelledby="files-title">
    <div class="panel-heading">
      <h2 id="files-title" tabindex="-1">{{ scope === 'PERSONAL' ? '当前目录' : '可访问的文件' }}</h2>
      <span v-if="files" class="list-count">{{ files.total.toLocaleString() }} 项</span>
      <div class="file-tools-buttons">
        <button v-if="canUpload && ['ALL', 'PERSONAL', 'MINE'].includes(scope)" class="secondary-button"
          :disabled="!!parent && !path" @click="editor = {}"><WorkspaceGlyph name="personal" />新建文件夹</button>
        <button class="icon-action" title="刷新列表" aria-label="刷新文件列表" :disabled="filesBusy" @click="loadPath(); findFiles()"><WorkspaceGlyph name="refresh" /></button>
      </div>
    </div>
    <nav v-if="scope === 'PERSONAL'" aria-label="当前位置" class="folder-path">
      <RouterLink :to="folderLink()">我的空间</RouterLink>
      <template v-for="folder in path" :key="folder.id">
        <WorkspaceGlyph name="chevron-right" /><RouterLink :to="folderLink(folder.id)">{{ folder.name }}</RouterLink>
      </template>
      <p v-if="pathError" role="alert" class="notice">{{ pathError }}</p>
    </nav>
    <p v-if="note" class="success-notice" role="status">{{ note }}
      <RouterLink v-if="savedTarget?.folder" :to="folderLink(savedTarget.folder)">打开文件夹</RouterLink>
      <RouterLink v-if="savedTarget?.trash" :to="{ name: 'employee', query: { tab: 'trash' } }">查看回收站</RouterLink>
    </p>
    <p v-if="actionError" role="alert" class="notice">{{ actionError }}</p>
    <p v-if="recovery && recovery.name !== recovery.term && recovery.scope === scope && recovery.parent === parent && search === recovery.term"
      class="upload-lookup" role="status">已按文件名前缀查找。请核对原目录、完整文件名「{{ recovery.name }}」和内容。</p>
    <form class="inline-form files-tools" @submit.prevent="searchFiles">
      <label class="text-search">
        <WorkspaceGlyph name="search" />
        <input v-model="search" aria-label="搜索文件" placeholder="搜索文件名或所有者" type="search" maxlength="180" />
      </label>
      <button class="secondary-button">搜索</button>
      <select v-model="level" aria-label="按密级筛选" @change="searchFiles">
        <option value="">全部密级</option>
        <option v-for="(label, key) in securityLevelNames" :key="key" :value="key">{{ label }}</option>
      </select>
      <select v-model="order" aria-label="文件排序" @change="searchFiles">
        <option value="UPDATED_DESC">最近更新</option>
        <option value="ACCESSED_DESC">最近使用</option>
        <option value="NAME_ASC">名称升序</option>
        <option value="SIZE_DESC">大小降序</option>
      </select>
    </form>
    <details v-if="tab === 'files' && !quickEntry" :open="position.focusId === 'file-lookup' || undefined">
      <summary>通过编号或链接打开文件</summary>
      <form class="inline-form lookup-form" @submit.prevent="openFile()">
        <label>文件入口<input id="file-lookup" v-model="lookup" placeholder="文件编号或链接" required /></label>
        <button class="secondary-button">打开文件</button>
        <button type="button" class="secondary-button" @click="openFile(true)">管理授权</button>
      </form>
      <p v-if="lookupError" class="notice" role="alert">{{ lookupError }}</p>
    </details>
    <p v-if="filesBusy" role="status">正在读取文件…</p>
    <div v-else-if="filesError">
      <p class="notice" role="alert">无法读取文件列表。{{ filesError }}</p>
      <button class="secondary-button" @click="findFiles()">重试文件列表</button>
    </div>
    <template v-else-if="files">
      <div v-if="files.items.length" class="file-row column-labels" aria-hidden="true">
        <span>文件名称</span><span>所有者</span><span>密级</span><span class="changed-at">更新时间</span><span>大小</span><span>操作</span>
      </div>
      <ul v-if="files.items.length" class="workflow-list file-list">
        <li v-for="file in files.items" :key="file.id" class="file-row">
          <RouterLink v-if="file.kind === 'FOLDER'" class="file-name" :id="'open-' + file.id" :to="folderLink(file.id)">
            <WorkspaceGlyph name="FILES" data-type="folder" /><span>{{ file.name }}</span>
          </RouterLink>
          <RouterLink v-else class="file-name" :id="'open-' + file.id" :to="{ name: 'file', params: { fileId: file.id } }"
            :aria-label="file.name" :aria-describedby="'file-note-' + file.id" @click="rememberLink">
            <WorkspaceGlyph name="document" :data-type="fileType(file.name)" /><span>{{ file.name }}
              <span :id="'file-note-' + file.id">
                <small v-if="file.integrityStatus === 'FAILED'" class="problem-badge">暂停交付</small>
                <small v-else-if="scope === 'RECENT' && file.lastAccessedAt" class="visited">{{ displayTime(file.lastAccessedAt) }} 使用</small>
                <template v-else-if="scope === 'SHARED'">
                  <small v-for="line in directDeadlines(file)" :key="line" class="visited">{{ line }}</small>
                </template>
              </span>
            </span>
          </RouterLink>
          <small class="owner">{{ file.owner.name }}</small>
          <small class="level" :data-level="file.securityLevel">{{ securityLevelNames[file.securityLevel as SecurityLevel] ?? file.securityLevel }}</small>
          <small class="changed-at"><time v-if="file.updatedAt" :datetime="file.updatedAt">{{ displayTime(file.updatedAt) }}</time></small>
          <small class="bytes">{{ file.kind === 'FOLDER' ? '文件夹' : byteCount(file.sizeBytes) }}</small>
          <div class="row-actions">
          <button class="icon-action" :disabled="!!changing" :aria-label="'收藏 ' + file.name" :aria-pressed="!!file.favorite"
            :title="file.favorite ? '取消收藏' : '收藏'" @click="favorite(file)"><WorkspaceGlyph name="star" /></button>
          <RouterLink class="file-share-link" v-if="file.permissions.includes('SHARE') && file.securityLevel !== 'RESTRICTED' && file.integrityStatus !== 'FAILED'" :id="'share-' + file.id" :aria-label="'分享此文件，' + file.name"
            :to="{ name: 'file', params: { fileId: file.id }, hash: '#share-create' }" @click="rememberLink">分享此文件</RouterLink>
          <RouterLink v-else-if="file.kind !== 'FOLDER'" class="file-share-link" :id="'details-' + file.id" :aria-label="'查看详情，' + file.name"
            :to="{ name: 'file', params: { fileId: file.id } }" @click="rememberLink">查看详情</RouterLink>
          <button v-if="file.permissions.includes('EDIT') || file.permissions.includes('DELETE')" class="icon-action" :aria-label="'重命名、移动或回收 ' + file.name"
            title="重命名、移动或回收" @click="editor = { item: file }"><WorkspaceGlyph name="more" /></button>
          </div>
        </li>
      </ul>
      <div v-else-if="position.search || level">
        <p>没有匹配的文件。</p><button class="secondary-button" @click="clearSearch">清除搜索</button>
      </div>
      <p v-else-if="scope === 'MINE'">{{ canUpload ? '还没有上传文件，可使用上方的“上传文件”。' : '暂无本人上传的文件。' }}</p>
      <p v-else-if="scope === 'SHARED'">暂无他人授权的文件。可到“我的申请”核对审批进度和授权有效期。</p>
      <p v-else-if="scope === 'PERSONAL'">此目录还没有内容。<template v-if="canUpload">可新建文件夹或上传文件。</template></p>
      <p v-else-if="scope === 'FAVORITES'">暂无可访问的收藏。点击文件旁的星标即可收藏。</p>
      <p v-else-if="scope === 'RECENT'">还没有可显示的使用记录。预览或下载文件后会出现在这里。</p>
      <p v-else>暂无可访问的文件。</p>
      <PaginationControls :page="files.page" :size="files.size" :total="files.total" :busy="filesBusy" @change="findFiles" />
    </template>
  </section>

  <section v-show="!uploadOpen && tab === 'requests'" class="panel workflow-panel" aria-label="我的申请">
    <div class="panel-heading">
      <h2 id="mine-title" tabindex="-1">申请记录</h2>
      <select class="status-filter" v-model="status" aria-label="按申请状态筛选" @change="filterRequests(status)">
        <option value="">全部状态</option>
        <option v-for="state in requestStates" :key="state" :value="state">{{ requestStateText(state) }}</option>
      </select>
    </div>
    <section v-if="requestId" class="record-detail" aria-label="申请进度">
      <div class="panel-heading">
        <h3 id="request-progress" tabindex="-1">申请进度</h3>
        <div class="workflow-actions">
          <button class="secondary-button" :disabled="recordBusy" @click="findRecord">刷新进度</button>
          <button class="secondary-button" @click="closeProgress">收起进度</button>
        </div>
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
          <template v-if="record.decisionReason"><dt>{{ record.status === 'REJECTED' ? '驳回理由' : '处理说明' }}</dt><dd>{{ record.decisionReason }}</dd></template>
          <template v-if="record.decidedBy"><dt>审批人</dt><dd>{{ record.decidedBy.name }}</dd></template>
          <template v-if="record.decidedAt"><dt>决定时间</dt><dd>{{ displayTime(record.decidedAt) }}</dd></template>
          <template v-if="record.grantStatus"><dt>此项授权</dt><dd>{{ grantStateText(record.grantStatus) }}</dd></template>
          <template v-if="record.expiresAt"><dt>授权截止</dt><dd>{{ displayTime(record.expiresAt) }}</dd></template>
        </dl>
        <p v-if="withdrawProblem" class="notice" role="alert">{{ withdrawProblem }}</p>
        <div v-if="record.status === 'PENDING'" class="workflow-actions">
          <template v-if="withdrawFor === record.id">
            <p>撤回这笔申请后将停止审批，已有授权不受影响。</p>
            <button class="secondary-button" :disabled="withdrawing" @click="withdrawFor = ''">取消</button>
            <button class="secondary-button" :disabled="withdrawing" @click="withdraw">确认撤回</button>
          </template>
          <button v-else class="secondary-button" @click="withdrawFor = record.id">撤回申请</button>
        </div>
        <RouterLink v-if="record.fileName || record.status !== 'CLOSED'" :id="'record-file-' + record.id" :to="{ name: 'file', params: { fileId: record.fileId } }" @click="rememberLink">{{
          canRequestAccess && (record.status === 'REJECTED' || ['REVOKED', 'EXPIRED'].includes(record.grantStatus ?? '')) ? '前往文件查看能否重新申请' : '前往文件'
        }}</RouterLink>
      </template>
    </section>
    <p v-if="requestsBusy" role="status">正在读取申请…</p>
    <div v-else-if="requestsError">
      <p class="notice" role="alert">无法读取申请列表。{{ requestsError }}</p>
      <button class="secondary-button" @click="findRequests()">重试申请列表</button>
    </div>
    <template v-else-if="requests">
      <ul v-if="requests.items.length" class="workflow-list request-list">
        <li v-for="item in requests.items" :key="item.id">
          <div :id="'progress-label-' + item.id"><strong>{{ item.fileName ?? '文件申请' }}</strong>
            <small class="request-summary">{{ permissionText(item.permissions) }}<template v-if="item.createdAt"> · {{ displayTime(item.createdAt) }} 提交</template></small>
          </div>
          <div><span :data-status="item.status">{{ requestStateText(item.status) }}</span>
            <small v-if="item.status === 'CLOSED' || item.status === 'WITHDRAWN'" class="request-summary">{{ item.decisionReason }}</small>
            <small v-if="item.grantStatus" class="request-summary">此项授权{{ grantStateText(item.grantStatus) }}<template v-if="item.expiresAt && item.grantStatus === 'ACTIVE'"> · 至 {{ displayTime(item.expiresAt) }}</template></small>
          </div>
          <div class="workflow-actions">
            <RouterLink v-if="item.status === 'APPROVED' && item.grantStatus === 'ACTIVE'" class="primary-button"
              :aria-label="requestLabel('打开文件', item)" :id="'approved-file-' + item.id" :to="{ name: 'file', params: { fileId: item.fileId } }" @click="rememberLink">打开文件</RouterLink>
            <RouterLink v-else-if="item.grantStatus === 'EXPIRED' || item.grantStatus === 'REVOKED'" class="secondary-button"
              :aria-label="requestLabel('核对当前权限', item)" :id="'approved-file-' + item.id" :to="{ name: 'file', params: { fileId: item.fileId } }" @click="rememberLink">核对当前权限</RouterLink>
            <button class="secondary-button" :id="'progress-' + item.id" :aria-label="requestLabel('查看进度', item)" @click="openProgress(item.id)">查看进度</button>
          </div>
        </li>
      </ul>
      <p v-else-if="status">没有{{ requestStateText(status) }}的申请。<button class="secondary-button" @click="filterRequests('')">查看全部申请</button></p>
      <p v-else>暂无申请。</p>
      <PaginationControls :page="requests.page" :size="requests.size" :total="requests.total" :busy="requestsBusy" @change="findRequests" />
    </template>
  </section>
</template>

<style scoped>
.upload-lookup { overflow-wrap: anywhere; }
.files-headline { display: flex; justify-content: space-between; gap: 12px 24px; flex-wrap: wrap; align-items: center; }
.files-headline .files-heading { margin-bottom: 0; }
.workspace-tasks, .panel-heading { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.workspace-tasks .primary-button { margin-inline-start: auto; }
.task-switcher { display: inline-flex; align-items: center; flex-wrap: wrap; gap: 2px; padding: 3px; background: var(--sidebar); border: 1px solid var(--border); border-radius: 10px; }
.task-switcher .secondary-button { min-height: calc(var(--control-height) - 6px); background: transparent; border-color: transparent; box-shadow: none; color: var(--muted); border-radius: 7px; }
.task-switcher .secondary-button:hover, .task-switcher [aria-pressed="true"] { color: var(--text); background: var(--raised); }
.task-switcher [aria-pressed="true"] { border-color: var(--control-border); box-shadow: var(--edge); }
.file-overview { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 28px; padding: 18px 24px 20px; }
.file-overview > section + section { padding: 0 0 0 28px; border-left: 1px solid var(--border); min-width: 0; }
.recent-requests { display: grid; gap: 0; grid-template-rows: auto repeat(3, 1fr); grid-template-columns: minmax(0, 1fr); }
.recent-requests h2, .request-lookup h2 { font-size: .98rem; font-weight: 590; line-height: 32px; }
.recent-requests p { grid-row: 2 / -1; align-self: center; font-size: .86rem; color: var(--muted); line-height: 1.75; }
.recent-requests button { background: none; text-align: start; border: 0; padding: 0; cursor: pointer; }
.recent-requests .panel-heading button, .recent-requests p button { color: var(--link); display: inline-flex; align-items: center; font-size: .81rem; min-height: 32px; }
.recent-item { display: flex; align-items: center; justify-content: space-between; gap: 12px; color: var(--text); font-size: .88rem; min-height: 44px; }
.recent-item + .recent-item { border-top: 1px solid var(--border); }
.recent-item span { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.recent-item small { flex: none; font-size: .81rem; }
.recent-requests button:hover { color: var(--accent); }
/* 空申请区承接实际入口，键盘提交仍经过同一编号校验。 */
.file-overview .request-lookup { align-content: center; gap: 0; }
.request-lookup #lookup-body { display: grid; gap: 10px; }
.request-lookup h2 { display: flex; align-items: center; gap: 8px; }
.request-lookup h2 svg { color: var(--accent); }
.request-lookup p { font-size: .85rem; color: var(--muted); }
.request-lookup .notice { color: var(--danger); }
.lookup-toggle { display: none; }
.file-row .changed-at { color: var(--muted); font-variant-numeric: tabular-nums; }
@media (min-width: 1200px) {
  .file-row.column-labels, .file-list .file-row { grid-template-columns: minmax(0, 1fr) 12% 5rem 9.5rem 5rem 9.75rem; }
}
@media (max-width: 1199px) { .changed-at { display: none; } }
[data-status="APPROVED"], .file-row [data-level="INTERNAL"] { color: var(--accent); }
[data-status="PENDING"], .file-row [data-level="CONFIDENTIAL"] { color: var(--amber); }
[data-status="REJECTED"], .file-row [data-level="RESTRICTED"] { color: var(--danger); }
.file-row [data-level="PUBLIC"] { color: var(--blue); }
.list-count, .column-labels { color: var(--muted); font-size: .8rem; font-variant-numeric: tabular-nums; }
.files-tools { display: grid; grid-template-columns: minmax(0,1fr) auto 8rem 8rem; align-items: center; gap: 10px; }
.files-tools .text-search { position: relative; min-width: 0; }
.files-tools .workspace-glyph { position: absolute; left: 12px; color: var(--quiet); pointer-events: none; }
.files-tools .text-search input { padding-left: 38px; }
.workflow-panel .status-filter { width: auto; min-width: 8rem; }
.file-row, .file-list li { display: grid; grid-template-columns: minmax(0, 1fr) 14% 4.8rem 5.3rem 10rem; gap: 14px; align-items: center; overflow-wrap: anywhere; }
.column-labels { margin: 2px 0 -8px; }
.column-labels span:nth-last-child(-n+2), .file-row .bytes { text-align: end; }
.file-list .file-name { display: inline-flex; align-items: center; gap: 10px; min-width: 0; width: fit-content; max-width: 100%; color: var(--text); text-decoration: none; }
.file-name .workspace-glyph { color: var(--muted); }
.file-tools-buttons, .row-actions, .folder-path { display: flex; align-items: center; gap: 6px; }
.file-tools-buttons { margin-inline-start: auto; }
.folder-path { flex-wrap: wrap; font-size: .9rem; overflow-wrap: anywhere; }
.folder-path a:last-of-type { color: var(--text); text-decoration: none; }
.folder-path a { min-height: 30px; display: inline-flex; align-items: center; }
.row-actions { justify-content: flex-end; }
.icon-action { display: inline-flex; align-items: center; justify-content: center; background: transparent; border: none;
  color: var(--muted); border-radius: 7px; min-width: 34px; min-height: 36px; padding: 3px; cursor: pointer; }
.icon-action:hover, .icon-action:focus-visible { background: var(--raised); color: var(--text); }
.icon-action[aria-pressed="true"] svg { color: var(--amber); fill: currentColor; }
.icon-action[title="重命名、移动或回收"] svg { stroke-width: 3; }
.problem-badge { display: block; color: var(--danger); }
.visited { display: block; margin-top: 4px; }
.file-name [data-type=folder] { color: var(--amber); }
.file-name [data-type=pdf] { color: var(--danger); }
.file-name [data-type=sheet] { color: var(--accent); }
.file-name [data-type=slide] { color: var(--amber); }
.file-name [data-type=document] { color: var(--blue); }
.file-list .file-name:hover span { color: var(--link); text-decoration: underline; text-underline-offset: 3px; }
.file-list .file-share-link { justify-self: end; font-size: .82rem; text-decoration: none; }
.file-list .file-share-link:hover { text-decoration: underline; }
.file-list li { min-height: 52px; padding-block: 8px; }
.file-list li:is(:hover,:focus-within) { background: color-mix(in srgb, var(--raised) 60%, transparent); }
.file-row .level { display: flex; gap: 6px; align-items: center; }
.file-row .level::before { content: ''; width: 6px; height: 6px; border-radius: 50%; background: currentColor; flex-shrink: 0; }
.file-name .workspace-glyph { width: 19px; height: 19px; }
.file-row .bytes { font-variant-numeric: tabular-nums; }
.request-list li { display: grid; grid-template-columns: minmax(0,1fr) minmax(110px, 30%) auto; gap: 12px; }
.request-list strong { font-weight: 550; }
.request-list small { margin-top: 4px; }
@media (max-width: 1030px) {
  .files-headline .workspace-tasks { flex: 1 1 22rem; }
  .file-overview { grid-template-columns: minmax(0, 1fr); gap: 0; padding: 4px 16px; }
  .file-overview > section + section { padding: 14px 0; border: 0; border-top: 1px solid var(--border); }
  .file-overview .recent-requests { display: none; }
  .file-overview.compact-lookup .request-lookup { padding: 0; }
  .compact-lookup .lookup-toggle { display: flex; align-items: center; gap: 8px; padding: 0; text-align: start; min-height: 44px;
    font-size: .875rem; color: var(--link); background: transparent; border: 0; cursor: pointer; }
  .compact-lookup .request-lookup h2, .compact-lookup .request-lookup:not(.entry-expanded) #lookup-body { display: none; }
  .compact-lookup #lookup-body { padding-bottom: 12px; }
  .files-headline .files-heading p { margin-top: 4px; }
  .file-row, .file-list li { grid-template-columns: minmax(0, 1fr) 14% 4.5rem 4.5rem 9rem; gap: 8px; }
}
@media (max-width: 930px) {
  .files-tools { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) auto; }
  .text-search { grid-column: 1 / 3; }
  .files-tools select:last-child { grid-column: 2 / 4; }
  .file-list li { grid-template-columns: auto auto 1fr auto; row-gap: 6px; }
  .file-row.column-labels { display: none; }
  .file-list .file-name { grid-column: 1 / -1; }
  .file-row .bytes { text-align: start; }
  .file-row .owner { padding-left: 28px; }
  .file-list .row-actions { grid-column: 4; }
  .request-list li { grid-template-columns: minmax(0, 1fr) auto; }
  .request-list li > div:first-child { grid-column: 1 / -1; }
}
@media (max-width: 730px) {
  .file-overview { padding: 4px 16px; }
  .files-headline .files-heading p { display: none; }
  .file-list .icon-action, .file-tools-buttons .icon-action { min-width: 44px; min-height: 44px; }
  .task-switcher .secondary-button { padding-inline: 10px; }
  .workspace-tasks .primary-button { padding-inline: 10px; }
  .file-overview .recent-requests { display: none; }
  .file-row .owner { padding-left: 0; }
  .file-list .file-share-link { min-height: 44px; display: inline-flex; align-items: center; }
  .file-list .file-row { padding-block: 12px 4px; }
}
@media (max-width: 430px) {
  .file-list li { grid-template-columns: auto 1fr auto; }
  .file-list .row-actions { grid-column: 3; gap: 3px; }
  .file-list .row-actions a { font-size: .8rem; }
  .file-list .file-name { align-items: start; }
  .file-row .level::before { display: none; }
  .file-list .file-name svg { margin-top: 2px; }
  .file-list .file-row { column-gap: 7px; }
  .file-row .bytes { display: none; }
}
.panel-heading { justify-content: space-between; }
summary { cursor: pointer; color: var(--link); }
.lookup-form { margin-block-start: 10px; }
.record-detail { display: grid; gap: 12px; padding: 14px; border: 1px solid var(--border); border-radius: 10px; overflow-wrap: anywhere; }
.record-detail h3 { margin: 0; font-size: 16px; }
.record-detail dl { display: grid; grid-template-columns: max-content minmax(0,1fr); gap: 6px 14px; margin: 0; }
.record-detail dt { color: var(--muted); }
.record-detail dd { margin: 0; }
.record-detail a { color: var(--link); text-decoration: underline; }
.request-summary { display: block; }
.workflow-list li > div { overflow-wrap: anywhere; }
</style>
