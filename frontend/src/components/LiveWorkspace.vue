<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter, type RouteLocationNormalized } from 'vue-router'
import brandIcon from '../assets/brand.svg'
import { currentLink, workspaceLinks } from './workspaceNavigation'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import { api, ApiError, changePassword, errorMessage, login, logout, refreshSession, resetAuthorization } from '../api/workflow'
import type { KnowledgeScope, Profile } from '../api/workflow'
import LoginPanel from './LoginPanel.vue'
import RoleSettings from './RoleSettings.vue'
import EmployeeFiles from './EmployeeFiles.vue'
import FileDetails from './FileDetails.vue'
import ReviewRequests from './ReviewRequests.vue'
import AuditLog from './AuditLog.vue'
import AuditOverview from './AuditOverview.vue'
import ShareInbox from './ShareInbox.vue'
import ShareManager from './ShareManager.vue'
import KnowledgeWorkspace from './KnowledgeWorkspace.vue'
import HutbKnowledgeSource from './HutbKnowledgeSource.vue'

/** 先恢复会话，再读取当前角色的菜单。根路径和隐藏的工作台路由只落到该账号可见的入口。 */
const route = useRoute()
const router = useRouter()
const profile = ref<Profile>()
const scopes = ref<KnowledgeScope[]>([])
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
const shareLink = computed(() => route.hash.slice(1))
const selectedScope = computed(() => scopes.value.find(scope => scope.id === route.params.scopeId))
const navigation = computed(() => workspaceLinks(profile.value, scopes.value))
const selected = computed(() => currentLink(navigation.value, route.path, route.query))
const visible = computed(() => !!selected.value)
// 初次显示长菜单时保留前两个常用分组，其他分组用数量提示。手动开合只属于当前登录。
const openGroups = ref<Record<string, boolean>>({})
const menuFilter = ref('')
const menuButton = ref<HTMLButtonElement>()
// 权限收窄后搜索框可能消失，清除旧查询，避免其继续隐藏新菜单。
const searchable = computed(() => navigation.value.length > 10)
watch(searchable, enabled => { if (!enabled) menuFilter.value = '' })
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

function closeMenu() {
  menuExpanded.value = false
  menuFilter.value = ''
}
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
async function followMenu(event: MouseEvent, navigate: (event: MouseEvent) => Promise<unknown>) {
  if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey || event.button !== 0) return
  closeMenu()
  await navigate(event)
  await nextTick()
  focusContent()
}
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
    let available: KnowledgeScope[] = []
    scopeError.value = ''
    if (current.permissions.includes('USE_KNOWLEDGE') && current.menus.some(code => code.endsWith('_KNOWLEDGE'))) {
      try { available = await api<KnowledgeScope[]>('/knowledge-bases') }
      catch (error) {
        if (ticket !== generation) return
        if (error instanceof ApiError && error.status === 401) throw error
        scopeError.value = '知识库访问范围暂时无法读取。'
      }
    }
    if (ticket !== generation) return
    if (JSON.stringify(profile.value) !== JSON.stringify(current)) profile.value = current
    scopes.value = available
  })().finally(() => { if (ticket === generation) { pending = undefined; busyAccess.value = false } })
  return pending
}

function clearSession() {
  closeMenu()
  openGroups.value = {}
  document.title = '密屿 · 企业安全文件管理'
  generation++
  pending = undefined
  profile.value = undefined
  scopes.value = []
  scopeError.value = ''
  changing.value = false
  busyAccess.value = false
}
function sessionExpired() {
  clearSession()
  resetAuthorization()
  message.value = '会话已失效，请重新登录。'
}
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
async function alignPage() {
  const fallback = fallbackFor(route)
  if (fallback) await router.replace(fallback)
}
async function refreshPage() {
  await recheck()
  await alignPage()
}
async function openSession(session: { mustChangePassword: boolean }) {
  changing.value = session.mustChangePassword
  if (!changing.value) { await loadAccess(); await alignPage() }
}
const removeGuard = router.beforeResolve(async (to, from) => {
  if (!profile.value || (to.path === from.path && currentLink(navigation.value, to.path, to.query) === selected.value)) return
  await recheck()
  return fallbackFor(to)
})

onMounted(async () => {
  window.addEventListener('focus', refreshPage)
  try { await openSession(await refreshSession()) }
  catch (error) { if (!(error instanceof ApiError && error.status === 401)) message.value = errorMessage(error) }
  finally { waiting.value = false }
})
onBeforeUnmount(() => { generation++; removeGuard(); window.removeEventListener('focus', refreshPage) })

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
async function updatePassword(previous: string, next: string) {
  if (busy.value) return
  busy.value = true
  message.value = ''
  try {
    await changePassword(previous, next)
    clearSession()
    passwordUpdated.value = true
    message.value = '密码已更新，请重新登录。'
  } catch (error) { message.value = errorMessage(error) }
  finally { busy.value = false }
}
async function signOut() {
  if (busy.value) return
  busy.value = true
  message.value = ''
  try { await logout(); clearSession(); await router.replace('/') }
  catch (error) { message.value = errorMessage(error) }
  finally { busy.value = false }
}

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
          <span class="account-email" :title="profile.email">{{ profile.email }}</span>
        </div>
        <button type="button" class="secondary-button account-exit" aria-label="退出登录" title="退出登录" :disabled="busy" @click="signOut">
          <WorkspaceGlyph name="logout" />
        </button>
      </footer>
    </aside>
    <main id="main-content" class="workspace-main" tabindex="-1">
      <div class="workspace-content live-content" :key="profile.id">
        <p v-if="message" class="notice" role="alert">{{ message }}</p>
        <p v-if="scopeError" class="notice" role="alert">{{ scopeError }} <button class="secondary-button" :disabled="busyAccess" @click="refreshPage">重试</button></p>
        <FileDetails v-if="route.name === 'file' && profile.permissions.includes('MANAGE_FILES')" :key="profile.id + fileId" :id="fileId" :account-id="profile.id"
          :show-files="profile.menus.includes('FILES')" :show-shares="profile.menus.includes('SHARES')" :can-request-access="profile.permissions.includes('REQUEST_ACCESS')" @session-expired="sessionExpired" />
        <ShareInbox v-else-if="route.name === 'shared-file'" :key="shareLink" :link-token="shareLink" @session-expired="sessionExpired" />
        <HutbKnowledgeSource v-else-if="route.name === 'hutb-source' && profile.permissions.includes('USE_KNOWLEDGE')" :key="profile.id + sourceVersion"
          :document-id="sourceDocument" :version-id="sourceVersion" @session-expired="sessionExpired" />
        <template v-else-if="visible">
          <RoleSettings v-if="route.name === 'role-settings'" @session-expired="sessionExpired" />
          <ShareManager v-else-if="route.name === 'shares'" @session-expired="sessionExpired" />
          <KnowledgeWorkspace v-else-if="route.name === 'knowledge' && selectedScope" :key="profile.id + selectedScope.id" :scope="selectedScope" @session-expired="sessionExpired" />
          <section v-else-if="route.name === 'knowledge' && !scopeError" class="panel workflow-panel">
            <h1>{{ route.params.scopeId === 'hutb-public' ? '湖南工商大学知识库' : '团队知识库' }}</h1>
            <p>此菜单已启用，当前账号暂无可用的知识库范围。请联系平台管理员核对开放状态和成员资格。</p>
          </section>
          <ReviewRequests v-else-if="route.name === 'admin'" :account-id="profile.id" @session-expired="sessionExpired" />
          <AuditOverview v-else-if="route.name === 'audit-overview'" :can-open-events="profile.menus.includes('AUDIT_EVENTS')"
            :can-open-denied="profile.menus.includes('AUDIT_DENIED')" @session-expired="sessionExpired" />
          <AuditLog v-else-if="route.name === 'auditor' || route.name === 'audit-denied'" :key="route.path" :denied-only="route.name === 'audit-denied'" @session-expired="sessionExpired" />
          <EmployeeFiles v-else-if="route.name === 'employee'" :key="profile.id" :profile="profile" @session-expired="sessionExpired" />
        </template>
        <p v-else-if="busyAccess" role="status">正在检查工作区权限…</p>
        <section v-else-if="!navigation.length" class="panel workflow-panel"><h1>暂无可用菜单</h1><p>请联系平台管理员配置工作区入口。</p></section>
        <p v-else-if="route.name === 'file' || route.name === 'hutb-source'" class="notice" role="alert">当前账号没有此功能权限。</p>
      </div>
    </main>
  </div>
</template>
