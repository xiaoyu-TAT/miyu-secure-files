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
  fileChartOpen: boolean            // 小屏密级图例、申请图例与最近申请各自独立
  requestChartOpen: boolean
  recentOpen: boolean
  entryOpen: boolean                // 只记手动入口是否展开，防止返回时列表整体上移
  scrollY: number                   // 打开详情前的纵向滚动距离，单位为像素
  focusId: string                   // 返回列表时需要重新聚焦的元素编号
}
const positions = new WeakMap<Profile, WorkspacePosition>()
</script>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { api, ApiError, errorMessage, securityLevelNames, setFavorite, uploadLookupTerm } from '../api/workflow'
import type { AccessRequest, FileView, Page, Profile, SecurityLevel } from '../api/workflow'
import PaginationControls from './PaginationControls.vue'
import WorkspaceDistribution from './WorkspaceDistribution.vue'
import FileEntryLookup from './FileEntryLookup.vue'
import RequestHistory from './RequestHistory.vue'
import RequestNotices from './RequestNotices.vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import FileItemDialog from './FileItemDialog.vue'
import EnterpriseSearch from './EnterpriseSearch.vue'
import UploadFilePanel from './UploadFilePanel.vue'
import { useWorkspaceRead } from './workspaceRead'
import { byteCount, directDeadlines, displayTime, requestStateText } from './workflowLabels'

/**
 * 文件工作台只协调路由、文件检索、目录和上传。手动入口、未提交交接和本人申请分别由子组件处理。
 * 同一会话的导航缓存只记位置，不保留文件正文、申请理由、手动输入的链接或凭据。
 */
const props = defineProps<{
  profile: Profile  // 当前会话的账号和权限，同时用作本次导航状态的索引
  noticeCount?: number  // 提醒摘要中的本人可申请数，未收到摘要时不能当作零
}>()
const emit = defineEmits<{ sessionExpired: []; noticesChanged: [] }>()
const sessionExpired = () => emit('sessionExpired')
const route = useRoute()
const router = useRouter()
const position: WorkspacePosition = positions.get(props.profile) ?? {
  search: '', scope: 'ALL', parent: null, level: '', order: 'UPDATED_DESC', status: '',
  filePage: 1, requestPage: 1, scrollY: 0, focusId: '',
  entryOpen: false, fileChartOpen: false, requestChartOpen: false, recentOpen: false,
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
const order = ref(position.order)

/** 根据当前分页区域选择标题，筛选生效后让键盘用户能从新结果开头继续操作。 */
function focusList() {
  document.getElementById(tab.value === 'requests' ? 'mine-title' : 'files-title')?.focus()
}
const search = ref(position.search)
const manualEntry = ref<InstanceType<typeof FileEntryLookup>>()
const requestHistory = ref<InstanceType<typeof RequestHistory>>()
const notices = ref<InstanceType<typeof RequestNotices>>()
// 初次打开才请求上传策略和成员目录。关闭面板时保留草稿，撤去权限后立即卸载。
const uploadMounted = ref(false)
const uploadOpen = ref(false)
const canUpload = computed(() => props.profile.permissions.includes('UPLOAD_FILES'))
const canRequestAccess = computed(() => props.profile.permissions.includes('REQUEST_ACCESS'))
// 直接授权和邀请各有入口。机密分享只发站内邀请，不能把收件人引向不存在的外链。
// 本页已具备文件菜单。分享菜单被隐藏时，使用文件协作区的同一份本人收件列表。
const receivedPath = computed(() => ({
  name: props.profile.menus.includes('SHARES') ? 'shares' : 'employee', query: { tab: 'received' },
}))
const requestId = computed(() => tab.value === 'requests' && typeof route.query.request === 'string' ? route.query.request : '')
const showNotices = computed(() => tab.value === 'requests' && !requestId.value && canRequestAccess.value
  && props.profile.permissions.includes('MANAGE_FILES') && props.profile.menus.includes('FILES'))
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
const { data: files, busy: filesBusy, error: filesError, read: readFiles, clear: clearFiles } = useWorkspaceRead<Page<FileView>>(sessionExpired)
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

/**
 * 与统计区共用矮屏分界。窄屏通过“我的申请”进入完整记录，矮桌面展开最近申请时才查询。
 * 预览仅读未筛选的前三笔，不复用本人申请的页码或筛选结果，也不阻塞文件检索。
 */
const desktop = window.matchMedia('(min-width: 1031px)')
const shortScreen = window.matchMedia('(max-height: 760px)')
const wide = ref(false)
const compact = ref(shortScreen.matches)
const recentExpanded = ref(position.recentOpen)
watch(recentExpanded, open => { position.recentOpen = open })
const showRecent = computed(() => tab.value === 'files' && scope.value === 'ALL' && wide.value)
const recentVisible = computed(() => showRecent.value && (!compact.value || recentExpanded.value))
const { data: recent, busy: recentBusy, error: recentError, read: readRecent, clear: clearRecent } = useWorkspaceRead<AccessRequest[]>(sessionExpired)
function updateLayout() {
  wide.value = desktop.matches
  compact.value = shortScreen.matches
  if (!wide.value || !compact.value) recentExpanded.value = false
}

function loadRecent() {
  void readRecent(async signal => {
    const result = await api<Page<AccessRequest>>('/access-requests?scope=MINE&size=3&page=1', { signal })
    if (result.items.some(item => item.applicant?.id !== props.profile.id)) throw new Error('请重新核对当前账号。')
    return result.items.slice(0, 3)
  })
}
watch(recentVisible, visible => {
  if (visible) loadRecent()
  else clearRecent()
})

/** 文件移出当前范围后末页可能消失，按该次查询的总数回到最后有效页。 */
async function loadPage(path: string, page: number, signal: AbortSignal) {
  const fetchPage = (n: number) => api<Page<FileView>>(path + '&size=' + size + '&page=' + n, { signal })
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
  const result = await readFiles(signal => loadPage('/files?' + params, page, signal))
  if (result) {
    position.filePage = result.page
    // 仅证明用户可以核对查询结果，是否保存成功仍由用户看完整名称、位置及内容判断。
    if (inspecting && target === recovery.value) checkedName.value = target.name
    if (tab.value === 'files') await restorePosition()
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

/** 密级分布使用全范围统计。下钻时清空旧关键词，避免把交集误读为该类的全部记录。 */
function selectGroup(key: string) {
  search.value = ''
  level.value = key
  searchFiles()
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
    clearFiles()
    clearPath()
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
    position.entryOpen = false
    position.focusId = ''
  }
  void findFiles()
  if (scope.value === 'ALL') {
    position.requestPage = 1
    position.status = ''
  }
}
watch([tab, scope, parent], syncView)

/** 进入单笔进度；新交接提交后同时重查本人第一页，避免刚提交的申请被先前的筛选藏起。 */
async function openProgress(id: string, submitted = true) {
  await showTab('requests', id)
  await nextTick()
  if (!active || requestId.value !== id) return
  if (submitted) requestHistory.value?.refresh(true)
  document.getElementById('request-progress')?.focus()
}

function rememberRequests(page: number, status: string) {
  position.requestPage = page
  position.status = status
}

/** 从列表就说明下一步。主管审批前，机密文件的申请不会发出邀请。
 *  没有分享权、文件夹、已隔离或密级不明确时只保留正常查看入口，详情页仍按最新权限重查。 */
function sharingAction(file: FileView) {
  if (file.kind === 'FOLDER' || !file.permissions.includes('SHARE') || file.integrityStatus === 'FAILED') return ''
  if (file.securityLevel === 'CONFIDENTIAL') return '申请分享'
  return file.securityLevel === 'PUBLIC' || file.securityLevel === 'INTERNAL' ? '分享此文件' : ''
}

/** 离开列表前记住触发元素及滚动位置，让回退时能继续查看同一行。 */
function rememberLink(event: MouseEvent) {
  const target = event.currentTarget
  if (target instanceof HTMLElement) position.focusId = target.id
  position.scrollY = window.scrollY
}

/** 等列表和需要的回执渲染完毕后仅恢复一次位置，普通刷新不打断用户当前阅读。 */
async function restorePosition() {
  if (!restoreOnReturn) return
  restoreOnReturn = false
  await nextTick()
  if (!active) return
  const target = position.focusId ? document.getElementById(position.focusId) : null
  if (target?.getClientRects().length) {
    target.focus({ preventScroll: true })
    window.scrollTo(0, position.scrollY)
    // 换屏或行数变化后，旧的像素位置可能已看不到目标。只在这种情况下做最小滚动。
    const rect = target.getBoundingClientRect()
    if (rect.bottom <= 0 || rect.top >= window.innerHeight) target.scrollIntoView({ block: 'nearest' })
  } else window.scrollTo(0, 0)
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

async function closeProgress() {
  const id = requestId.value
  await showTab('requests')
  await nextTick()
  const button = document.getElementById('progress-' + id)
  if (button) button.focus()
  else focusList()
}

/** 从“我的申请”空态进入时，直接展开文件检索中的同一个手动入口。 */
async function focusEntry() {
  await showTab('files')
  await nextTick()
  if (active && tab.value === 'files') await manualEntry.value?.focusEntry()
}

/** 只把文件与当前版本标识交给详情页。提问、片段及回答不应进入浏览历史。 */
function openSource(fileId: string, versionId: string) {
  position.scrollY = window.scrollY
  position.focusId = 'files-title'
  void router.push({ name: 'file', params: { fileId }, query: { sourceVersion: versionId } })
}

/** 手动入口仅传已校验的文件编号，回退位置仍由文件列表统一维护。 */
function openFile(id: string, manage: boolean) {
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
/** 提醒重开同一路由时刷新当前内容。保留同一账号未提交的表单，交接组件自行核对当前版本。 */
function refreshReminder() {
  if (tab.value === 'requests') {
    uploadOpen.value = false
    requestHistory.value?.refresh()
    notices.value?.refresh()
  } else syncView()
}
defineExpose({ refreshReminder })
onMounted(() => {
  syncView()
  updateLayout()
  desktop.addEventListener('change', updateLayout)
  shortScreen.addEventListener('change', updateLayout)
})
onBeforeUnmount(() => {
  active = false
  desktop.removeEventListener('change', updateLayout)
  shortScreen.removeEventListener('change', updateLayout)
})
</script>

<template>
  <div class="files-headline">
  <header class="page-intro files-heading">
    <h1>{{ heading }}</h1>
    <p v-if="scope === 'SHARED'" class="received-hint">
      <span>这里只列直接授权的文件，截止时间按上海时间显示。</span>
      <RouterLink :to="receivedPath">查看收到的邀请</RouterLink>
    </p>
    <p v-else-if="scope === 'MINE'">查看本人上传的文件，核对密级和管理授权。</p>
    <p v-else-if="scope === 'PERSONAL'">整理个人文件夹。移动文件不会改变现有授权。</p>
    <p v-else-if="scope === 'FAVORITES'">收藏仅自己可见，文件访问权限由所有者管理。</p>
    <p v-else-if="scope === 'RECENT'">仅显示最近成功预览或下载且现在仍可打开的文件。</p>
  </header>
  <!-- 正文搜索与按文件名筛选是两种入口。窄屏与标题共享一行，把下一行留给文件、申请与上传。 -->
    <EnterpriseSearch v-if="tab === 'files' && !uploadOpen" :folder-id="parent ?? undefined"
      @open-source="openSource" @session-expired="sessionExpired" />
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
  <div v-if="tab === 'files' && scope === 'ALL'" v-show="!uploadOpen" class="panel file-overview">
    <WorkspaceDistribution :key="summaryRevision" mode="files" :selected="level" :initial-expanded="position.fileChartOpen"
      @select="selectGroup" @toggle="position.fileChartOpen = $event" @session-expired="sessionExpired" />
    <section v-if="showRecent" class="recent-requests" aria-label="最近提交的申请">
      <div class="panel-heading">
        <button v-if="compact" type="button" class="recent-toggle" :aria-expanded="recentExpanded"
          aria-controls="recent-items" @click="recentExpanded = !recentExpanded">
          <WorkspaceGlyph name="chevron-right" />最近提交的申请
        </button>
        <h2 v-else>最近提交的申请</h2>
        <button type="button" @click="showTab('requests')">查看全部<WorkspaceGlyph name="chevron-right" /></button>
      </div>
      <div v-show="recentVisible" id="recent-items">
        <p v-if="recentBusy" role="status">正在读取申请…</p>
        <p v-else-if="recentError">暂时无法读取。<button type="button" @click="loadRecent">重新读取</button></p>
        <template v-else-if="recent?.length">
          <button v-for="item in recent" :key="item.id" type="button" class="recent-item"
            :title="item.fileName ?? '文件申请'" @click="openProgress(item.id, false)">
            <span>{{ item.fileName ?? '文件申请 ' + item.id.slice(-8) }}</span>
            <small :data-status="item.status">{{ requestStateText(item.status) }}</small>
          </button>
        </template>
        <p v-else>还没有提交过申请。</p>
      </div>
    </section>
  </div>

  <section v-show="!uploadOpen && tab === 'files'" class="panel workflow-panel files-panel" aria-labelledby="files-title">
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
      <div class="search-row">
        <label class="text-search">
          <WorkspaceGlyph name="search" />
          <input v-model="search" aria-label="搜索文件" placeholder="搜索文件名或所有者" type="search" maxlength="180" />
        </label>
        <button class="secondary-button">搜索</button>
      </div>
      <div class="filter-row">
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
      </div>
    </form>
    <FileEntryLookup ref="manualEntry" :key="scope" :restore="position.entryOpen || position.focusId === 'file-lookup'"
      :can-request-access="canRequestAccess" @toggle="position.entryOpen = $event" @open="openFile" />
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
                <small v-if="file.integrityStatus === 'FAILED'" class="problem-badge">暂停预览和下载</small>
                <small v-else-if="scope === 'RECENT' && file.lastAccessedAt" class="visited">{{ displayTime(file.lastAccessedAt) }} 使用</small>
                <template v-else-if="scope === 'SHARED'">
                  <small v-for="line in directDeadlines(file)" :key="line" class="visited">{{ line }}</small>
                </template>
              </span>
            </span>
          </RouterLink>
          <small class="owner">{{ file.owner.name }}</small>
          <small class="level" :data-level="file.securityLevel">{{ securityLevelNames[file.securityLevel as SecurityLevel] ?? file.securityLevel }}</small>
          <small class="changed-at"><time v-if="file.updatedAt" :datetime="file.updatedAt">{{ displayTime(file.updatedAt) }}</time><template v-else>—</template></small>
          <small class="bytes">{{ file.kind === 'FOLDER' ? '文件夹' : byteCount(file.sizeBytes) }}</small>
          <div class="row-actions">
          <button class="icon-action" :disabled="!!changing" :aria-label="'收藏 ' + file.name" :aria-pressed="!!file.favorite"
            :title="file.favorite ? '取消收藏' : '收藏'" @click="favorite(file)"><WorkspaceGlyph name="star" /></button>
          <RouterLink class="file-share-link" v-if="sharingAction(file)" :id="'share-' + file.id" :aria-label="sharingAction(file) + '，' + file.name"
            :to="{ name: 'file', params: { fileId: file.id }, hash: '#share-create' }" @click="rememberLink">{{ sharingAction(file) }}</RouterLink>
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
      <p v-else-if="scope === 'MINE'">还没有上传过文件。</p>
      <p v-else-if="scope === 'SHARED'">暂无他人授权的文件。可到“我的申请”核对审批进度和授权有效期。</p>
      <p v-else-if="scope === 'PERSONAL'">这个文件夹是空的。</p>
      <p v-else-if="scope === 'FAVORITES'">暂无可访问的收藏。可用文件旁的星标收藏文件。</p>
      <p v-else-if="scope === 'RECENT'">还没有可显示的预览或下载记录。</p>
      <p v-else>暂无可访问的文件。</p>
      <PaginationControls :page="files.page" :size="files.size" :total="files.total" :busy="filesBusy" @change="findFiles" />
    </template>
  </section>

  <!-- 交接先于已提交记录。上传期间仅隐藏表单，切换账号、失去资格或查看单笔详情时卸载。 -->
  <RequestNotices v-if="showNotices" v-show="!uploadOpen" ref="notices" :profile="profile" :notice-count="props.noticeCount"
    @session-expired="sessionExpired" @submitted="openProgress" @changed="emit('noticesChanged')" />
  <RequestHistory v-if="tab === 'requests'" v-show="!uploadOpen" ref="requestHistory" :account-id="profile.id"
    :can-request-access="canRequestAccess" :request-id="requestId" :initial-page="position.requestPage" :initial-status="position.status"
    :initial-expanded="position.requestChartOpen" @toggle="position.requestChartOpen = $event"
    @session-expired="sessionExpired" @position="rememberRequests" @remember="rememberLink" @ready="restorePosition"
    @open="openProgress($event, false)" @close="closeProgress" @lookup="focusEntry" />
</template>

<style scoped>
.upload-lookup { overflow-wrap: anywhere; }
.files-headline { display: flex; justify-content: space-between; gap: 12px 24px; flex-wrap: wrap; align-items: center; }
.files-headline .files-heading { margin-bottom: 0; }
.files-headline > :deep(.search-trigger) { margin-inline-start: auto; }
.workspace-tasks, .panel-heading { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.workspace-tasks .primary-button { margin-inline-start: auto; }
.task-switcher { display: inline-flex; align-items: center; flex-wrap: wrap; gap: 2px; padding: 3px; background: var(--sidebar); border: 1px solid var(--border); border-radius: 10px; }
.task-switcher .secondary-button { min-height: calc(var(--control-height) - 6px); background: transparent; border-color: transparent; box-shadow: none; color: var(--muted); border-radius: 7px; }
.task-switcher .secondary-button:hover, .task-switcher [aria-pressed="true"] { color: var(--text); background: var(--raised); }
.task-switcher [aria-pressed="true"] { border-color: var(--control-border); box-shadow: var(--edge); }
.file-overview { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 28px; padding: 18px 24px 20px; }
.file-overview > section + section { padding: 0 0 0 28px; border-left: 1px solid var(--border); min-width: 0; }
.recent-requests { min-width: 0; }
.recent-requests h2 { font-size: .98rem; font-weight: 590; line-height: 32px; }
.recent-requests p { margin-top: 14px; font-size: .86rem; color: var(--muted); line-height: 1.75; }
.recent-requests button { background: none; text-align: start; border: 0; padding: 0; cursor: pointer; }
.recent-requests .panel-heading button, .recent-requests p button { color: var(--link); display: inline-flex; align-items: center; font-size: .81rem; min-height: 32px; }
.recent-requests .panel-heading .recent-toggle { min-height: 44px; gap: 8px; font-size: .91rem; color: var(--text); font-weight: 570; }
.recent-toggle[aria-expanded=true] svg { transform: rotate(90deg); }
.recent-item { display: flex; width: 100%; align-items: center; justify-content: space-between; gap: 12px; color: var(--text); font-size: .88rem; min-height: 44px; }
.recent-item + .recent-item { border-top: 1px solid var(--border); }
.recent-item span { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.recent-item small { flex: none; font-size: .81rem; }
.recent-requests button:hover { color: var(--accent); }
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
/* 搜索按钮只参与第一组宽度分配。第二组始终等宽，为两侧内边距和原生下拉箭头留出空间。 */
.files-tools, .search-row, .filter-row { display: grid; align-items: center; min-width: 0; gap: 10px; }
.files-tools { grid-template-columns: minmax(0,1fr) 16.625rem; }
.search-row { grid-template-columns: minmax(0, 1fr) auto; }
.filter-row { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.files-tools .text-search { position: relative; min-width: 0; }
.files-tools .workspace-glyph { position: absolute; left: 12px; color: var(--quiet); pointer-events: none; }
.files-tools .text-search input { padding-left: 38px; }

.file-row, .file-list li { display: grid; grid-template-columns: minmax(0, 1fr) 14% 4.8rem 5.3rem 10rem; gap: 14px; align-items: center; overflow-wrap: anywhere; }
.column-labels { margin: 2px 0 -8px; }
.column-labels span:nth-last-child(-n+2), .file-row .bytes { text-align: end; }
.file-list .file-name { display: inline-flex; align-items: center; gap: 10px; min-width: 0; min-height: 44px; width: fit-content; max-width: 100%; color: var(--text); text-decoration: none; }
.file-list .file-name > span { min-width: 0; }
.file-list .file-name:focus-visible { border-radius: 6px; color: var(--link); }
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
/* 文件操作以整块文字区域响应点击。桌面和收藏图标同高，手机交由下方规则增至 44px。 */
.file-list .file-share-link {
  display: inline-flex; align-items: center; min-height: 36px; justify-self: end;
  font-size: .82rem; text-decoration: none;
}
.file-list .file-share-link:hover { text-decoration: underline; }
.file-list li { min-height: 52px; padding-block: 4px; }
.file-list li:is(:hover,:focus-within) { background: color-mix(in srgb, var(--raised) 60%, transparent); }
.file-row .level { display: flex; gap: 6px; align-items: center; }
.file-row .level::before { content: ''; width: 6px; height: 6px; border-radius: 50%; background: currentColor; flex-shrink: 0; }
.file-name .workspace-glyph { width: 19px; height: 19px; }
.file-row .bytes { font-variant-numeric: tabular-nums; }
.panel-heading { justify-content: space-between; }
/* 先给完整图例预留已经用到的高度。文件列表响应更快时，返回定位不会被随后到达的统计顶走。 */
@media (min-width: 1031px) and (min-height: 761px) {
  .file-overview:has(.distribution [role="status"]) { min-height: 214px; }
}
@media (max-height: 760px) {
  .file-overview { padding-block: 4px; }
  .recent-requests p[role="status"] { margin: 0; min-height: 132px; }
}
@media (max-width: 1030px) {
  .files-headline .workspace-tasks { flex: 1 1 22rem; }
  .file-overview { grid-template-columns: minmax(0, 1fr); gap: 0; padding: 4px 16px; }
  .files-headline .files-heading p { margin-top: 4px; }
  .file-row, .file-list li { grid-template-columns: minmax(0, 1fr) 14% 4.5rem 4.5rem 9rem; gap: 8px; }
}
@media (max-width: 930px) {
  .files-tools { grid-template-columns: minmax(0, 1fr); }
  /* 长姓名先在自己的列内换行。保留数字和单位的宽度，避免文件大小被挤成逐字竖排。 */
  .file-list li { grid-template-columns: minmax(0, auto) auto minmax(4.5rem, 1fr) auto; row-gap: 2px; }
  .file-row.column-labels { display: none; }
  .file-list .file-name { grid-column: 1 / -1; width: 100%; }
  .file-row .bytes { text-align: start; }
  .file-row .owner { padding-left: 28px; }
  .file-list .row-actions { grid-column: 4; }
}
@media (max-width: 730px) {
  /* 窄屏省略辅助说明，仍给收件人留下一个可直接点击的站内入口。 */
  .files-headline .files-heading p:not(.received-hint), .received-hint span { display: none; }
  .files-headline .files-heading:has(.received-hint) { display: flex; align-items: center; gap: 4px 12px; flex-wrap: wrap; }
  .files-headline .files-heading .received-hint { margin: 0; }
  .received-hint a { display: inline-flex; align-items: center; min-height: 44px; }
  .files-headline { gap: 8px; }
  .files-headline .workspace-tasks { flex-basis: 100%; }
  .files-panel.workflow-panel { gap: 10px; }
  .file-list .icon-action, .file-tools-buttons .icon-action { min-width: 44px; min-height: 44px; }
  .task-switcher .secondary-button { padding-inline: 10px; min-height: 44px; }
  .workspace-tasks .primary-button { padding-inline: 10px; }
  .file-row .owner { padding-left: 0; }
  .file-list .file-share-link, .folder-path a { min-height: 44px; display: inline-flex; align-items: center; }
  .file-list .file-row { padding-block: 4px; }
}
@media (max-width: 430px) {
  .file-list li { grid-template-columns: minmax(0, 1fr) auto auto; }
  .file-list .row-actions { grid-column: 3; gap: 3px; }
  .file-list .row-actions a { font-size: .8rem; }
  .file-row .level::before { display: none; }
  .file-list .file-row { column-gap: 7px; }
  .file-row .bytes { display: none; }
}
@media (max-width: 374px) {
  .workspace-tasks, .file-tools-buttons, .files-panel .panel-heading { gap: 4px; }
  .workspace-tasks .primary-button, .task-switcher .secondary-button, .file-tools-buttons .secondary-button {
    padding-inline: 6px; font-size: .81rem;
  }
  .file-tools-buttons .secondary-button svg { display: none; }
  /* 标题和总数共享左栏，给右侧目录操作预留整行高度。 */
  .files-panel .panel-heading { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 0 6px; }
  .files-panel .panel-heading h2 { font-size: .95rem; }
  .files-panel .file-tools-buttons { grid-area: 1 / 2 / 3 / 3; }
}
</style>
