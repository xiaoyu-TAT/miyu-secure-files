<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter, type RouteLocationNormalized } from 'vue-router'
import brandIcon from '../assets/brand.svg'
import { currentLink, workspaceLinks } from './workspaceNavigation'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import WorkspaceReminders from './WorkspaceReminders.vue'
import { api, ApiError, changePassword, confirmSessionAccount, errorMessage, login, logout, refreshSession, resetAuthorization } from '../api/workflow'
import type { KnowledgeScope, Profile } from '../api/workflow'
import LoginPanel from './LoginPanel.vue'
import ReceivedInvitations from './ReceivedInvitations.vue'
import MyFileReviews from './MyFileReviews.vue'
import EmployeeFiles from './EmployeeFiles.vue'
import FileDetails from './FileDetails.vue'
import FileReviews from './FileReviews.vue'
import ShareInbox from './ShareInbox.vue'
import ShareManager from './ShareManager.vue'

/** 审批、知识库、归档和管理页按需加载。前端按需获取代码，访问权限仍由各业务接口检查。 */
const RoleSettings = defineAsyncComponent(() => import('./RoleSettings.vue'))
const AuditLog = defineAsyncComponent(() => import('./AuditLog.vue'))
const FileAlerts = defineAsyncComponent(() => import('./FileAlerts.vue'))
const AuditOverview = defineAsyncComponent(() => import('./AuditOverview.vue'))
const KnowledgeWorkspace = defineAsyncComponent(() => import('./KnowledgeWorkspace.vue'))
const HutbKnowledgeSource = defineAsyncComponent(() => import('./HutbKnowledgeSource.vue'))
const AiReviews = defineAsyncComponent(() => import('./AiReviews.vue'))
const DestructionReviews = defineAsyncComponent(() => import('./DestructionReviews.vue'))
const ArchiveList = defineAsyncComponent(() => import('./ArchiveList.vue'))
const TrashWorkspace = defineAsyncComponent(() => import('./TrashWorkspace.vue'))
const ReviewRequests = defineAsyncComponent(() => import('./ReviewRequests.vue'))

/** 先恢复会话，再读取当前角色的菜单。根路径和隐藏的工作台路由只落到该账号可见的入口。 */
const route = useRoute()
const router = useRouter()
const profile = ref<Profile>()
const reminders = ref<InstanceType<typeof WorkspaceReminders>>()
// 页面的交接列表按本人资格独立查询。这里仅用数量变化触发重查，不能把徽标数量当成领取或读取许可。
const noticeCount = ref<number>()
watch(() => profile.value?.id, () => { noticeCount.value = undefined })
const filesPage = ref<InstanceType<typeof EmployeeFiles>>()
const sharesPage = ref<InstanceType<typeof ShareManager>>()
const receivedPage = ref<InstanceType<typeof ReceivedInvitations>>()
const progressPage = ref<InstanceType<typeof MyFileReviews>>()
const cloudReviews = ref<InstanceType<typeof AiReviews>>()
const destructionPage = ref<InstanceType<typeof DestructionReviews>>()
const reviewFiles = ref<InstanceType<typeof FileReviews>>()
const reviewPage = ref<InstanceType<typeof ReviewRequests>>()
const detailPage = ref<InstanceType<typeof FileDetails>>()
const hasReminders = computed(() => {
  const user = profile.value
  return user && ((user.permissions.includes('MANAGE_FILES') && (user.menus.includes('FILES') || user.menus.includes('SHARES')))
    || (user.permissions.includes('APPROVE_ACCESS') && user.menus.includes('APPROVALS')))
})
const knowledge = ref<KnowledgeScope>()
// waiting 对应打开页面时的会话恢复，changing 对应强制改密，busy 用来阻止重复提交身份操作。
const waiting = ref(true)
const changing = ref(false)
const busy = ref(false)
// 窄屏导航随账号切换和入口选择收起，保持登录后的主要任务在首屏可见。
const menuExpanded = ref(false)
const captchaAttempt = ref(0)
// 改密完成是成功提示。登录页用独立状态决定朗读方式，不依赖文案匹配。
const passwordUpdated = ref(false)
const message = ref('')
const scopeError = ref('')
const fileId = computed(() => String(route.params.fileId ?? ''))
const sourceDocument = computed(() => String(route.params.documentId ?? ''))
const sourceVersion = computed(() => String(route.params.versionId ?? ''))
// 分享标识取自地址片段，登录成功后仍能回到本次邀请。它不进入侧栏搜索或标题。
const shareLink = computed(() => route.hash.slice(1))
const navigation = computed(() => workspaceLinks(profile.value))
const selected = computed(() => currentLink(navigation.value, route.path, route.query))
const visible = computed(() => !!selected.value)
// 初次显示长菜单时保留前两个常用分组，其他分组用数量提示。手动开合只属于当前登录。
const openGroups = ref<Record<string, boolean>>({})
const menuFilter = ref('')
const menuButton = ref<HTMLButtonElement>()
// 权限收窄后搜索框可能消失，清除旧查询，避免其继续隐藏新菜单。
// 文件协作和知识库共十个入口，保留教师和资料员的菜单搜索。
const searchable = computed(() => navigation.value.length >= 10)
watch(searchable, enabled => { if (!enabled) menuFilter.value = '' })
// 在已经按菜单权限过滤过的入口里搜索。搜索期间展开展示命中的分组，清空后恢复手动选择。
const groups = computed(() => {
  const query = searchable.value ? menuFilter.value.trim() : ''
  const result = new Map<string, typeof navigation.value>()
  for (const item of navigation.value) {
    if (query && !(item.group + item.text).includes(query)) continue
    if (!result.has(item.group)) result.set(item.group, [])
    result.get(item.group)!.push(item)
  }
  return Array.from(result, ([name, links], index) => ({
    name, links, open: !!query || (openGroups.value[name] ?? (!searchable.value || index < 2 || selected.value?.group === name)),
  }))
})

/** 跳转或退出时一起清除当前搜索词，防止下次打开侧栏只剩少数入口。 */
function closeMenu() {
  menuExpanded.value = false
  menuFilter.value = ''
}

/** 手动收起移动端菜单后归还按钮焦点，便于接着用键盘导航。 */
function dismissMenu() {
  if (!menuExpanded.value) return
  closeMenu()
  menuButton.value?.focus()
}

// 浏览器前进、回退和图表下钻也要同步展开对应分组。文件返回时由列表按行恢复焦点。
watch(() => selected.value?.group, name => {
  if (name) delete openGroups.value[name]
})
watch([() => selected.value?.text, () => route.name, () => profile.value?.id], () => {
  const name = selected.value?.text ?? (route.name === 'file' ? '文件详情' : '企业安全文件管理')
  document.title = profile.value ? name + ' · 密屿' : '密屿 · 企业安全文件管理'
})
watch(() => route.fullPath, () => {
  closeMenu()
  if (route.name !== 'employee' || !route.query.request) window.scrollTo(0, 0)
})

/** 只接管普通主键点击，保留浏览器新开标签的操作。完成路由切换后聚焦正文。 */
async function followMenu(event: MouseEvent, navigate: (event: MouseEvent) => Promise<unknown>) {
  if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey || event.button !== 0) return
  await switchWorkspace(() => navigate(event))
}

/** 侧栏与提醒共用等待状态。在路由和身份复核完毕前，原页面表单不能接收新点击。 */
async function switchWorkspace(navigate: () => Promise<unknown>) {
  closeMenu()
  const current = ++navigationNumber
  switching.value = true
  try { await navigate() }
  finally {
    if (current === navigationNumber) {
      switching.value = false
      await nextTick()
      focusContent()
    }
  }
}
// 菜单跳转前会重验会话。等待时停用旧页面的表单，防止鼠标快点误改上个目录。
const switching = ref(false)
let navigationNumber = 0
const busyAccess = ref(false)
let generation = 0
let pending: Promise<void> | undefined

/** 同账号连续导航合并一次检查，切换身份后丢弃迟到结果；保留资料对象可恢复原文件列表位置。 */
function loadAccess() {
  if (pending) return pending
  const ticket = generation
  busyAccess.value = true
  pending = (async () => {
    const current = await api<Profile>('/me')
    if (ticket !== generation) return
    if (!Array.isArray(current.menus) || !Array.isArray(current.roleNames)) throw new Error('工作台与服务端版本不一致，请更新本机服务。')
    // 本页表单与提醒都归属这次确认的账号。共享 Cookie 刷新后须再次比对，不能借其他标签页的身份继续操作。
    confirmSessionAccount(current.id)
    let available: KnowledgeScope | undefined
    scopeError.value = ''
    // 菜单和功能权限同时满足才加载知识库清单。普通目录故障只影响知识库，会话失效则通知整页。
    if (current.permissions.includes('USE_KNOWLEDGE') && current.menus.includes('CAMPUS_KNOWLEDGE')) {
      try {
        // 只接受湖南工商大学的权限，避免将未知范围的权限套用到当前知识库。
        const scopes = await api<KnowledgeScope[]>('/knowledge-bases')
        available = scopes.find(scope => scope.id === 'hutb-public')
      } catch (error) {
        if (ticket !== generation) return
        if (error instanceof ApiError && error.status === 401) throw error
        scopeError.value = '知识库访问范围暂时无法读取。'
      }
    }
    if (ticket !== generation) return
    if (JSON.stringify(profile.value) !== JSON.stringify(current)) profile.value = current
    knowledge.value = available
  })().finally(() => { if (ticket === generation) { pending = undefined; busyAccess.value = false } })
  return pending
}

/** 清理页面持有的身份、菜单与知识库范围。递增代次让正在返回的旧权限失效。 */
function clearSession() {
  closeMenu()
  openGroups.value = {}
  document.title = '密屿 · 企业安全文件管理'
  generation++
  pending = undefined
  profile.value = undefined
  knowledge.value = undefined
  scopeError.value = ''
  changing.value = false
  busyAccess.value = false
}

/** 子页面报告登录失效时，清空可见数据和请求层凭据，提示重新登录。 */
function sessionExpired() {
  clearSession()
  resetAuthorization()
  message.value = '会话已失效，请重新登录。'
}

/** 重新确认当前账号的菜单。网络异常也要关闭无法确认权限的界面，避免继续展示旧资料。 */
async function recheck() {
  if (!profile.value || busy.value) return
  try { await loadAccess() }
  catch (error) {
    if (error instanceof ApiError && error.status === 401) sessionExpired()
    else { clearSession(); message.value = '无法验证工作台权限。' + errorMessage(error) }
  }
}

/** 顶层页面按新菜单选落点，文件、分享与引用深链接保留原目的地交给资源接口判定。 */
function fallbackFor(target: RouteLocationNormalized) {
  if (!profile.value || navigation.value.some(item => item.path === target.path)) return
  if (['file', 'shared-file', 'hutb-source'].includes(String(target.name))) return
  if (scopeError.value && target.name === 'knowledge') return
  const first = navigation.value[0]
  if (first) return { path: first.path, query: first.query }
}

/** 根据刚加载的菜单替换不再可见的路径，避免后退时再次进入该路径。 */
async function alignPage() {
  const fallback = fallbackFor(route)
  if (fallback) await router.replace(fallback)
}

/** 浏览器重新获得焦点时复查账号权限，再处理其他页面可能已调整的菜单。 */
async function refreshPage() {
  await recheck()
  await alignPage()
}

/** 同一地址不会触发路由监听器，因此从提醒重开当前页面时显式重查。无需清空其他区域的未完成表单。 */
function followReminder(target: string) {
  return switchWorkspace(async () => {
    const user = profile.value?.id
    const next = router.resolve(target)
    if (route.fullPath !== next.fullPath) return router.push(target)
    await refreshPage()
    if (!user || profile.value?.id !== user || route.fullPath !== next.fullPath) return
    detailPage.value?.refreshReminder()
    sharesPage.value?.refreshReminder()
    receivedPage.value?.refreshReminder()
    progressPage.value?.refreshReminder()
    reviewFiles.value?.refreshReminder()
    cloudReviews.value?.refreshReminder()
    destructionPage.value?.refreshReminder()
    reviewPage.value?.refreshReminder()
    filesPage.value?.refreshReminder()
  })
}

/** 使用登录或刷新的改密标记选择下一步。强制改密完成前不加载工作台数据。 */
async function openSession(session: { mustChangePassword: boolean }) {
  changing.value = session.mustChangePassword
  if (!changing.value) { await loadAccess(); await alignPage() }
}
// 同一视图内分页或筛选时沿用菜单，实际切换入口前重新读取权限，必要时改去仍可见的页面。
const removeGuard = router.beforeResolve(async (to, from) => {
  // 同一菜单内切换管理和问答也要复核。管理员可能刚在管理页移除了自己的阅读资格。
  const checkKnowledge = to.name === 'knowledge' && to.query.view !== from.query.view
  if (!profile.value || (!checkKnowledge && to.path === from.path && currentLink(navigation.value, to.path, to.query) === selected.value)) return
  await recheck()
  return fallbackFor(to)
})

// 页面刷新后先用浏览器持有的刷新凭据恢复身份。没有有效会话时显示登录页，其他异常保留错误说明。
onMounted(async () => {
  window.addEventListener('focus', refreshPage)
  try { await openSession(await refreshSession()) }
  catch (error) { if (!(error instanceof ApiError && error.status === 401)) message.value = errorMessage(error) }
  finally { waiting.value = false }
})
onBeforeUnmount(() => { generation++; removeGuard(); window.removeEventListener('focus', refreshPage) })

/** 一次性提交账号、密码及本次验证码。失败时保留结果提示并通知表单获取新挑战。 */
async function signIn(loginName: string, password: string, captchaId: string, captchaAnswer: string) {
  if (busy.value) return
  passwordUpdated.value = false
  busy.value = true
  message.value = ''
  try { await openSession(await login(loginName, password, captchaId, captchaAnswer)) }
  catch (error) {
    message.value = errorMessage(error)
    // 登录尝试可能已消耗验证码，即使网络中断也要取新图再提交。
    captchaAttempt.value++
  }
  finally { busy.value = false }
}

/** 用原密码确认本次修改，成功后返回登录页，失败时留在改密步骤。 */
async function updatePassword(previous: string, next: string) {
  if (busy.value) return
  busy.value = true
  message.value = ''
  try {
    await changePassword(previous, next)
    clearSession()
    passwordUpdated.value = true
    message.value = '密码已更新，请重新登录。'
  } catch (error) {
    // 强制改密前不能读取 /me，没有可核对的账号时不自动重发。原密码错误仍留在改密步骤。
    if (error instanceof ApiError && error.status === 401 && error.code === 'UNAUTHENTICATED') sessionExpired()
    else message.value = errorMessage(error)
  }
  finally { busy.value = false }
}

/** 先等待服务端确认退出，再清除页面数据并回到首页。失败时保留提示，允许再次操作。 */
async function signOut() {
  if (busy.value) return
  busy.value = true
  message.value = ''
  try { await logout(); clearSession(); await router.replace('/') }
  catch (error) { message.value = errorMessage(error) }
  finally { busy.value = false }
}

/** 将键盘焦点移到稳定的正文容器，避免切换页面后仍停在隐藏侧栏中。 */
function focusContent() { document.getElementById('main-content')?.focus() }
</script>

<template>
  <LoginPanel v-if="waiting || !profile" :waiting="waiting" :changing="changing" :busy="busy" :message="message" :attempt="captchaAttempt"
    :updated="passwordUpdated" @login="signIn" @change="updatePassword" @logout="signOut" />
  <div v-else class="workspace-shell live-shell">
    <a class="skip-link" href="#main-content" @click.prevent="focusContent">跳到主要内容</a>
    <aside class="sidebar" :class="{ 'menu-open': menuExpanded }" aria-label="密屿工作区" @keydown.esc="dismissMenu">
      <div class="rail-heading">
        <div class="brand">
          <div class="brand-title"><span class="brand-mark"><img :src="brandIcon" alt="" /></span><span>密屿</span></div>
          <p lang="en">Miyu</p>
        </div>
        <WorkspaceReminders v-if="hasReminders" :key="profile.id" ref="reminders" :profile="profile"
          @session-expired="sessionExpired" @follow="followReminder" @notices="noticeCount = $event" />
        <button ref="menuButton" type="button" class="secondary-button menu-toggle" aria-controls="workspace-menu account-menu" :aria-expanded="menuExpanded"
          @click="menuExpanded ? closeMenu() : menuExpanded = true"><WorkspaceGlyph name="menu" />菜单</button>
      </div>
      <nav id="workspace-menu" aria-label="可用工作台" class="workspace-nav">
        <label v-if="searchable" class="menu-filter">
          <WorkspaceGlyph name="search" /><input v-model="menuFilter" type="search" aria-label="查找菜单" placeholder="查找菜单" maxlength="36" />
        </label>
        <p v-if="!groups.length && menuFilter" class="nav-label" role="status">未找到菜单，请换个关键词。</p>
        <section v-for="group in groups" :key="group.name" class="nav-group">
          <h2 class="nav-label">
            <button type="button" :aria-expanded="group.open" :disabled="!!menuFilter.trim()" @click="openGroups[group.name] = !group.open">
              {{ group.name }}<span v-if="!group.open" class="group-count">{{ group.links.length }} 项</span><WorkspaceGlyph name="chevron-right" />
            </button>
          </h2>
          <div v-show="group.open" class="nav-links">
            <RouterLink v-for="item in group.links" :key="item.path + item.icon" custom
              :to="{ path: item.path, query: item.query }" v-slot="{ href, navigate }">
              <a :href="href" :aria-current="selected === item ? 'page' : undefined" @click="followMenu($event, navigate)">
                <WorkspaceGlyph :name="item.icon" /><span>{{ item.text }}</span>
              </a>
            </RouterLink>
          </div>
        </section>
      </nav>
      <footer id="account-menu" class="sidebar-footer account-footer">
        <span class="account-initial" aria-hidden="true">{{ Array.from(profile.name)[0] }}</span>
        <div class="account-details">
          <strong>{{ profile.name }}</strong>
          <span v-if="profile.roleNames.join('、') !== profile.name">{{ profile.roleNames.join('、') }}</span>
          <span v-if="profile.memberCode" class="account-email">成员号 {{ profile.memberCode }}</span>
          <span class="account-email" :title="profile.email">{{ profile.email }}</span>
        </div>
        <button type="button" class="secondary-button account-exit" aria-label="退出登录" title="退出登录" :disabled="busy" @click="signOut">
          <WorkspaceGlyph name="logout" />
        </button>
      </footer>
    </aside>
    <main id="main-content" class="workspace-main" tabindex="-1" :inert="switching" :aria-busy="switching">
      <div class="workspace-content live-content" :key="profile.id">
        <p v-if="message" class="notice" role="alert">{{ message }}</p>
        <p v-if="scopeError" class="notice" role="alert">{{ scopeError }} <button class="secondary-button" :disabled="busyAccess" @click="refreshPage">重试</button></p>
        <!-- 旧引用携带独立的版本限制，不可移除参数后按普通文件读取当前版本。 -->
        <p v-if="route.name === 'file' && 'version' in route.query" class="notice" role="alert">此引用链接已失效，请联系文件所有者获取新的文件入口。</p>
        <FileDetails ref="detailPage" v-else-if="route.name === 'file' && profile.permissions.includes('MANAGE_FILES')" :key="profile.id + fileId" :id="fileId" :account-id="profile.id"
          :can-upload="profile.permissions.includes('UPLOAD_FILES')" :show-files="profile.menus.includes('FILES')" :show-shares="profile.menus.includes('SHARES')" :can-request-access="profile.permissions.includes('REQUEST_ACCESS')" @notices-changed="reminders?.refresh()" @session-expired="sessionExpired" />
        <ShareInbox v-else-if="route.name === 'shared-file'" :key="profile.id + shareLink" :link-token="shareLink" @notices-changed="reminders?.refresh()" @session-expired="sessionExpired" />
        <HutbKnowledgeSource v-else-if="route.name === 'hutb-source' && profile.permissions.includes('USE_KNOWLEDGE')" :key="profile.id + sourceDocument + sourceVersion"
          :document-id="sourceDocument" :version-id="sourceVersion" @session-expired="sessionExpired" />
        <template v-else-if="visible">
          <RoleSettings v-if="route.name === 'role-settings'" @session-expired="sessionExpired" />
          <ShareManager ref="sharesPage" v-else-if="route.name === 'shares'" :key="profile.id + route.fullPath" :account-id="profile.id"
            @notices-changed="reminders?.refresh()" @session-expired="sessionExpired" />
          <KnowledgeWorkspace v-else-if="route.name === 'knowledge' && knowledge" :scope="knowledge" @session-expired="sessionExpired" />
          <section v-else-if="route.name === 'knowledge' && !scopeError" class="panel workflow-panel">
            <h1>湖南工商大学知识库</h1>
            <p>此菜单已启用，当前账号暂无可用的知识库范围。请联系平台管理员核对开放状态和成员资格。</p>
          </section>
          <DestructionReviews v-else-if="route.name === 'admin' && route.query.tab === 'destruction'" ref="destructionPage"
            :account-id="profile.id" :key="profile.id" @changed="reminders?.refresh()" @session-expired="sessionExpired" />
          <AiReviews v-else-if="(route.name === 'admin' || route.name === 'employee') && route.query.tab === 'ai-reviews'" ref="cloudReviews"
            :account-id="profile.id" :key="profile.id + route.fullPath" :mine="route.name === 'employee'"
            @changed="reminders?.refresh()" @session-expired="sessionExpired" />
          <FileReviews v-else-if="route.name === 'admin' && route.query.tab === 'file-reviews'" ref="reviewFiles"
            :account-id="profile.id" :key="profile.id" @decided="reminders?.refresh()" @session-expired="sessionExpired" />
          <ReviewRequests ref="reviewPage" @decided="reminders?.refresh()" v-else-if="route.name === 'admin'" :account-id="profile.id" @session-expired="sessionExpired" />
          <FileAlerts v-else-if="route.name === 'audit-overview' && route.query.view === 'alerts'" :profile="profile"
            @session-expired="sessionExpired" />
          <AuditOverview v-else-if="route.name === 'audit-overview'" :can-open-events="profile.menus.includes('AUDIT_EVENTS')"
            :can-open-denied="profile.menus.includes('AUDIT_DENIED')" @session-expired="sessionExpired" />
          <AuditLog v-else-if="route.name === 'auditor' || route.name === 'audit-denied'" :key="route.path"
            :can-export="profile.permissions.includes('VIEW_AUDIT') && profile.permissions.includes('EXPORT_AUDIT')"
            :can-open-events="profile.menus.includes('AUDIT_EVENTS') && profile.permissions.includes('VIEW_AUDIT')" :denied-only="route.name === 'audit-denied'" @session-expired="sessionExpired" />
          <!-- 岗位可办理文件，但隐藏了“我的分享”菜单时，仍能由文件入口核对本人审批进度。 -->
          <ReceivedInvitations ref="receivedPage" v-else-if="route.name === 'employee' && route.query.tab === 'received'" :key="profile.id"
            @notices-changed="reminders?.refresh()" @session-expired="sessionExpired" />
          <MyFileReviews ref="progressPage" v-else-if="route.name === 'employee' && route.query.tab === 'reviews'" :key="profile.id + route.fullPath"
            :recent="route.query.results === 'recent'" :account-id="profile.id" :show-shares="profile.menus.includes('SHARES')"
            @notices-changed="reminders?.refresh()" @session-expired="sessionExpired" />
          <ArchiveList :account-id="profile.id" v-else-if="route.name === 'employee' && route.query.tab === 'archive'" :key="profile.id" @expired="sessionExpired" />
          <TrashWorkspace v-else-if="route.name === 'employee' && route.query.tab === 'trash'" :key="profile.id" @session-expired="sessionExpired" />
          <EmployeeFiles ref="filesPage" v-else-if="route.name === 'employee'" :key="profile.id" :profile="profile"
            :notice-count="noticeCount" @notices-changed="reminders?.refresh()" @session-expired="sessionExpired" />
        </template>
        <p v-else-if="busyAccess" role="status">正在检查工作区权限…</p>
        <section v-else-if="!navigation.length" class="panel workflow-panel"><h1>暂无可用菜单</h1><p>请联系平台管理员配置工作区入口。</p></section>
        <p v-else-if="route.name === 'file' || route.name === 'hutb-source'" class="notice" role="alert">当前账号没有此功能权限。</p>
      </div>
    </main>
  </div>
</template>
