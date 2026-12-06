<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import brandIcon from '../assets/brand.svg'
import { api, ApiError, changePassword, errorMessage, login, logout, refreshSession, resetAuthorization } from '../api/workflow'
import type { KnowledgeScope, Profile } from '../api/workflow'
import EmployeeFiles from './EmployeeFiles.vue'
import FileDetails from './FileDetails.vue'
import ReviewRequests from './ReviewRequests.vue'
import AuditLog from './AuditLog.vue'
import ShareInbox from './ShareInbox.vue'
import ShareManager from './ShareManager.vue'
import KnowledgeWorkspace from './KnowledgeWorkspace.vue'
import HutbKnowledgeSource from './HutbKnowledgeSource.vue'

// 工作台路由只控制展示。登录后的导航取自服务端资料，任何真实业务操作仍在服务端复查身份和权限。
const route = useRoute()
const router = useRouter()
const profile = ref<Profile>()
const scopes = ref<KnowledgeScope[]>([])
const scopesLoading = ref(false)
const waiting = ref(true)
const changing = ref(false)
const busy = ref(false)
const message = ref('')
const email = ref('')
const password = ref('')
const newPassword = ref('')
const fileId = computed(() => typeof route.params.fileId === 'string' ? route.params.fileId : '')
const sourceDocument = computed(() => String(route.params.documentId ?? ''))
const sourceVersion = computed(() => String(route.params.versionId ?? ''))
const shareLink = computed(() => route.hash.slice(1))
const selectedScope = computed(() => scopes.value.find((scope) => scope.id === route.params.scopeId))
const navigation = computed(() => [
  { path: '/employee', text: '文件工作台', enabled: profile.value?.permissions.includes('MANAGE_FILES') },
  { path: '/shares', text: '我的分享', enabled: profile.value?.permissions.includes('MANAGE_FILES') },
  { path: '/admin', text: '审批工作台', enabled: profile.value?.permissions.includes('APPROVE_ACCESS') },
  { path: '/auditor', text: '审计工作台', enabled: profile.value?.permissions.includes('VIEW_AUDIT') },
].filter((item) => item.enabled).concat(scopes.value.map((scope) => ({
  path: `/knowledge/${encodeURIComponent(scope.id)}`,
  text: scope.id === 'hutb-public' ? scope.name : '团队知识库', enabled: true,
}))))

async function openSession(session: { mustChangePassword: boolean }) {
  changing.value = session.mustChangePassword
  if (!changing.value) {
    const current = await api<Profile>('/me')
    scopes.value = []
    scopesLoading.value = true
    profile.value = current
    const displayedProfile = profile.value
    try {
      const available = await api<KnowledgeScope[]>('/knowledge-bases')
      // 退出、换身份时忽略旧账号还在请求中的范围列表。
      if (profile.value === displayedProfile) scopes.value = available
    } catch (error) {
      if (profile.value === displayedProfile && error instanceof ApiError && error.status === 401) sessionExpired()
    } finally {
      if (profile.value === displayedProfile) scopesLoading.value = false
    }
  }
}

watch([() => route.path, navigation], () => {
  // 保留共享文件深链接，其他页面按当前账号的可用工作台导航。
  if (profile.value && !fileId.value && route.name !== 'shared-file' && route.name !== 'knowledge' && route.name !== 'hutb-source' &&
      !navigation.value.some((item) => item.path === route.path)) {
    const first = navigation.value[0]
    if (first) void router.replace(first.path)
  }
})

onMounted(async () => {
  try { await openSession(await refreshSession()) }
  catch (error) { if (!(error instanceof ApiError && error.status === 401)) message.value = errorMessage(error) }
  finally { waiting.value = false }
})

async function signIn() {
  busy.value = true
  message.value = ''
  try { await openSession(await login(email.value, password.value)) }
  catch (error) { message.value = errorMessage(error) }
  finally { password.value = ''; busy.value = false }
}

async function updatePassword() {
  busy.value = true
  message.value = ''
  try {
    await changePassword(password.value, newPassword.value)
    changing.value = false
    message.value = '密码已更新，请重新登录。'
  } catch (error) { message.value = errorMessage(error) }
  finally { password.value = ''; newPassword.value = ''; busy.value = false }
}

async function signOut() {
  busy.value = true
  message.value = ''
  try {
    await logout()
    profile.value = undefined
    changing.value = false
    scopes.value = []
    scopesLoading.value = false
  } catch (error) { message.value = errorMessage(error) }
  finally { busy.value = false }
}

function sessionExpired() {
  resetAuthorization()
  profile.value = undefined
  scopes.value = []
  scopesLoading.value = false
  message.value = '会话已失效，请重新登录。'
}

function focusContent() {
  // 分享链接占用片段，跳到主内容时只移动焦点。
  document.getElementById('main-content')?.focus()
}
</script>

<template>
  <main v-if="waiting || !profile" class="login-shell">
    <section class="panel login-panel" aria-labelledby="login-title">
      <div class="brand-title"><img :src="brandIcon" alt="" />密屿</div>
      <h1 id="login-title">{{ changing ? '修改初始密码' : '登录企业工作台' }}</h1>
      <p v-if="waiting" role="status">正在检查会话…</p>
      <form v-else-if="changing" @submit.prevent="updatePassword">
        <label>当前密码<input v-model="password" type="password" autocomplete="current-password" required /></label>
        <label>新密码<input v-model="newPassword" type="password" autocomplete="new-password" required minlength="8" /></label>
        <button class="primary-button" :disabled="busy">保存密码</button>
        <button type="button" class="secondary-button" :disabled="busy" @click="signOut">退出登录</button>
      </form>
      <form v-else @submit.prevent="signIn">
        <label>企业邮箱<input v-model="email" type="email" autocomplete="username" required /></label>
        <label>密码<input v-model="password" type="password" autocomplete="current-password" required /></label>
        <button class="primary-button" :disabled="busy">登录</button>
      </form>
      <p v-if="message" class="notice" role="alert">{{ message }}</p>
    </section>
  </main>

  <div v-else class="workspace-shell">
    <a class="skip-link" href="#main-content" @click.prevent="focusContent">跳到主要内容</a>
    <aside class="sidebar" aria-label="密屿工作区">
      <div class="brand"><div class="brand-title"><img :src="brandIcon" alt="" />密屿</div><p>企业安全文件管理</p></div>
      <nav aria-label="可用工作台" class="nav-links">
        <RouterLink v-for="item in navigation" :key="item.path" :to="item.path">{{ item.text }}</RouterLink>
      </nav>
      <footer class="sidebar-footer account-footer">
        <strong>{{ profile.name }}</strong>
        <span>{{ profile.email }}</span>
        <button type="button" class="secondary-button" :disabled="busy" @click="signOut">退出登录</button>
      </footer>
    </aside>
    <main id="main-content" class="workspace-main" tabindex="-1">
      <div class="workspace-content live-content">
        <p v-if="message" class="notice" role="alert">{{ message }}</p>
        <FileDetails v-if="fileId" :key="profile.id + fileId" :id="fileId" :account-id="profile.id" @session-expired="sessionExpired" />
        <ShareInbox v-else-if="route.name === 'shared-file'" :key="shareLink" :link-token="shareLink" @session-expired="sessionExpired" />
        <ShareManager v-else-if="route.name === 'shares'" @session-expired="sessionExpired" />
        <HutbKnowledgeSource v-else-if="route.name === 'hutb-source'" :key="profile.id + sourceVersion"
          :document-id="sourceDocument" :version-id="sourceVersion" @session-expired="sessionExpired" />
        <template v-else-if="route.name === 'knowledge'">
          <KnowledgeWorkspace v-if="selectedScope" :key="profile.id + selectedScope.id" :scope="selectedScope"
            @session-expired="sessionExpired" />
          <p v-else-if="scopesLoading" role="status">正在检查知识库权限…</p>
          <p v-else class="notice" role="alert">知识库不可用。</p>
        </template>
        <ReviewRequests v-else-if="route.path === '/admin'" :account-id="profile.id" @session-expired="sessionExpired" />
        <AuditLog v-else-if="route.path === '/auditor'" @session-expired="sessionExpired" />
        <EmployeeFiles v-else :key="profile.id" :profile="profile" @session-expired="sessionExpired" />
      </div>
    </main>
  </div>
</template>
