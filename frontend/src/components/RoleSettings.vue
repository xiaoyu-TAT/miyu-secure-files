<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { api, ApiError, errorMessage, submitJson, updateJson } from '../api/workflow'
import { useWorkspaceRead } from './workspaceRead'
import { shortcutLabels } from './workspaceNavigation'
import RoleMatrix from './RoleMatrix.vue'

/** 管理员按角色分别编辑。权限决定能做什么，菜单决定从侧栏可进入哪些页面。 */
interface Role {
  code: string;           // 编辑、定位及保存时使用的角色代码
  name: string;           // 岗位显示名称
  permissions: string[];  // 已保存的业务权限
  menus: string[];        // 已保存的可见主菜单
  version: number;        // 角色策略版本，提交时带回以检测其他管理员的修改
  editable: boolean       // 是否允许调整该角色的配置
}

interface Option {
  code: string;  // 选项的稳定代码，作为提交值
  name: string   // 配置表中的中文名称
}

interface Catalog {
  roles: Role[];                        // 所有可查阅的角色及其当前配置
  permissions: Option[];                // 能在角色中分配的功能选项
  menus: (Option & { permission: string })[]  // 菜单选项及每项依赖的业务权限代码
}

/** 每个角色独立持有一份草稿，页面切换不影响其他角色未保存的勾选。 */
interface Draft {
  permissions: string[];  // 本次准备保存的权限集合
  menus: string[]         // 本次准备保存的可见菜单集合
}

/** 预览只含净变化统计，不能从后台取得额外的人员或文件清单。 */
interface Impact {
  accounts: number
  changedAccounts: number
  menuChanges: number
  gained: Record<string, number>
  lost: Record<string, number>
  endingShares: number
  impactKey: string
}

interface Feedback {
  message: string;    // 当前角色的操作结果说明
  failed?: boolean;   // 是否按失败样式呈现
  conflict?: boolean  // 是否存在版本冲突，冲突时需先重新载入该角色
}

const emit = defineEmits<{ sessionExpired: [] }>()
const { data: catalog, busy, error, read } = useWorkspaceRead<Catalog>(() => emit('sessionExpired'))
const route = useRoute()
const router = useRouter()
const matrix = computed(() => route.query.view === 'matrix')
const selected = ref('')
const drafts = ref<Record<string, Draft>>({})
const saving = ref(false)
const preview = ref<Impact>()
const impactTitle = ref<HTMLElement>()
let previewGeneration = 0
function dismissImpact() {
  preview.value = undefined
  previewGeneration++
}
watch([selected, matrix], dismissImpact)
onBeforeUnmount(dismissImpact)
// 草稿、并发冲突和请求反馈分别归属于各角色。切换到矩阵时提交仍可能返回，
// 不能把另一角色的成功提示或“载入最新配置”按钮带到当前表单。
const responses = ref<Record<string, Feedback>>({})
const feedback = computed(() => responses.value[selected.value])
const role = computed(() => catalog.value?.roles.find(item => item.code === selected.value))
const draft = computed(() => drafts.value[selected.value])
const permissions = computed(() => catalog.value?.permissions.filter(item => !role.value?.editable || item.code !== 'MANAGE_ROLES') ?? [])
// 说明文字随导航目录一起变化。只读的快捷入口不进入草稿，不占用服务端菜单代码。
const displayMenus = computed(() => (catalog.value?.menus ?? []).map(item => ({
  ...item, shortcuts: shortcutLabels(item.code).join('、'),
})))
const menus = computed(() => displayMenus.value.filter(item => !role.value?.editable || item.code !== 'ROLE_SETTINGS'))
const descriptions: Record<string, string> = {
  MANAGE_FILES: '浏览和分享已获授权的文件',
  UPLOAD_FILES: '上传文件并确认文件密级',
  REQUEST_ACCESS: '提交查看或下载申请',
  APPROVE_ACCESS: '处理其他成员提交的访问申请',
  VIEW_AUDIT: '查阅事件、统计和追踪记录',
  EXPORT_AUDIT: '按筛选条件导出审计编号与结果，须同时具有查阅权限',
  USE_KNOWLEDGE: '使用当前账号可访问的知识库',
  MANAGE_KNOWLEDGE: '维护校园资料、版本及成员',
  MANAGE_ROLES: '设定其他角色的功能和菜单',
}

/** 以保存时的集合为基线，依赖被一并移除的权限、菜单也列入差异。 */
const changes = computed(() => {
  const changesByRole: Record<string, string[]> = {}
  const current = catalog.value
  if (!current) return changesByRole
  for (const item of current.roles) {
    const next = drafts.value[item.code]
    if (!next) continue
    const lines: string[] = []
    for (const key of ['permissions', 'menus'] as const) {
      const added = current[key].filter(option => !item[key].includes(option.code) && next[key].includes(option.code))
      const removed = current[key].filter(option => item[key].includes(option.code) && !next[key].includes(option.code))
      if (added.length) lines.push((key === 'permissions' ? '授予权限' : '显示菜单') + ' · ' + added.map(x => x.name).join('、'))
      if (removed.length) lines.push((key === 'permissions' ? '撤销权限' : '隐藏菜单') + ' · ' + removed.map(x => x.name).join('、'))
    }
    if (lines.length) changesByRole[item.code] = lines
  }
  return changesByRole
})
const dirty = computed(() => !!changes.value[selected.value])

// 菜单可先选。保存前逐项提示缺少的业务权限，避免一次导航选择无意扩大角色能力。
const requiredPermissions = computed(() => {
  if (!draft.value) return []
  const required = new Set(menus.value.filter(menu => draft.value.menus.includes(menu.code)).map(menu => menu.permission))
  for (const code of draft.value.permissions) {
    if (['UPLOAD_FILES', 'REQUEST_ACCESS'].includes(code)) required.add('MANAGE_FILES')
    if (code === 'EXPORT_AUDIT') required.add('VIEW_AUDIT')
    if (code === 'MANAGE_KNOWLEDGE') required.add('USE_KNOWLEDGE')
  }
  return permissions.value.filter(permission => required.has(permission.code) && !draft.value.permissions.includes(permission.code))
})

/** 分别复制权限和菜单数组。编辑草稿时保留服务器原值供比较和重置。 */
function copy(role: Role): Draft { return { permissions: [...role.permissions], menus: [...role.menus] } }
// 链接只能定位服务端目录中的角色。未指定角色的侧栏入口保留最近查看的岗位。
function selectFromRoute() {
  const roles = catalog.value?.roles ?? []
  const target = roles.find(item => item.code === route.query.role)
  if (target) selected.value = target.code
  else if (!selected.value) selected.value = roles[0]?.code ?? ''
}
watch(() => route.query.role, selectFromRoute)

/** 获取策略目录，为每个角色初始化草稿，再按路由选择岗位。 */
async function load() {
  const result = await read(signal => api<Catalog>('/role-policies', { signal }))
  if (!result) return
  for (const entry of result.roles) drafts.value[entry.code] = copy(entry)
  selectFromRoute()
}

/** 清除已处理的提示。版本冲突必须明确重载，普通的勾选操作无法使旧版本变成新版本。 */
function clearFeedback() {
  dismissImpact()
  if (!feedback.value?.conflict) delete responses.value[selected.value]
}

/** 只撤回此角色未保存的修改，保留服务器上的当前策略，不发起写入。 */
function reset(current: Role) {
  drafts.value[current.code] = copy(current)
  clearFeedback()
}

/** 撤去功能时同步去掉它依赖的菜单；新增功能后，由管理员明确选择要公开的入口。 */
function togglePermission(code: string, enabled: boolean) {
  const next = new Set(draft.value.permissions)
  if (enabled) next.add(code)
  else next.delete(code)
  if (!enabled) {
    if (code === 'VIEW_AUDIT') next.delete('EXPORT_AUDIT')
    if (code === 'USE_KNOWLEDGE') next.delete('MANAGE_KNOWLEDGE')
    if (code === 'MANAGE_FILES') { next.delete('UPLOAD_FILES'); next.delete('REQUEST_ACCESS') }
    const dependent = menus.value.filter(menu => menu.permission === code).map(menu => menu.code)
    draft.value.menus = draft.value.menus.filter(id => !dependent.includes(id))
  }
  draft.value.permissions = [...next]
  clearFeedback()
}

/** 仅更新菜单显隐，依赖权限交由 requiredPermissions 单独提示，不自动授予权限。 */
function toggleMenu(code: string, enabled: boolean) {
  draft.value.menus = enabled ? [...draft.value.menus, code] : draft.value.menus.filter(id => id !== code)
  clearFeedback()
}

/** 将复选框的原生事件转换为开关状态，便于权限和菜单共用事件处理方式。 */
function checked(event: Event) { return (event.target as HTMLInputElement).checked }

/** 首次提交只读影响。确认时原样带回核对值，未知结果先读回，禁止自动重复写角色。 */
async function save() {
  const current = role.value
  if (saving.value || matrix.value || !catalog.value || !current?.editable || !dirty.value || requiredPermissions.value.length || feedback.value?.conflict) return
  saving.value = true
  const confirmation = preview.value?.impactKey
  const path = '/role-policies/' + encodeURIComponent(current.code)
  const input = { ...draft.value, version: current.version }
  clearFeedback()
  const ticket = previewGeneration
  try {
    if (!confirmation) {
      const summary = await submitJson<Impact>(path + '/preview', input)
      if (ticket !== previewGeneration || selected.value !== current.code) return
      if (!/^[0-9a-f]{64}$/.test(summary.impactKey)) throw new Error('未能核对范围，请重新预览。')
      preview.value = summary
      await nextTick()
      impactTitle.value?.focus()
      return
    }
    const fresh = await updateJson<Role>(path, { ...input, impactKey: confirmation })
    replaceRole(fresh)
    responses.value[current.code] = { message: fresh.name + '的配置已保存。' }
  } catch (error) {
    if (confirmation && (!(error instanceof ApiError) || error.status >= 500)) {
      responses.value[current.code] = { failed: true, conflict: true, message: '未确认保存结果，请载入最新配置核对。' }
    } else if (ticket === previewGeneration || confirmation) report(current.code, error)
  } finally { saving.value = false }
}

/** 用服务端确认的版本同步基准和草稿，其余角色的未保存输入保持不变。 */
function replaceRole(fresh: Role) {
  if (!catalog.value) return
  catalog.value = { ...catalog.value, roles: catalog.value.roles.map(item => item.code === fresh.code ? fresh : item) }
  drafts.value[fresh.code] = copy(fresh)
}

/** 登录失效上报工作台。版本冲突记录到发起操作的角色，后续普通错误不能解除冲突。 */
function report(code: string, error: unknown) {
  if (error instanceof ApiError && error.status === 401) { emit('sessionExpired'); return }
  if (error instanceof ApiError && error.code === 'ROLE_IMPACT_CHANGED') {
    responses.value[code] = { failed: true, message: '成员或分享的实际影响已变化。草稿已保留，请重新预览。' }
    return
  }
  const changed = error instanceof ApiError && error.status === 409
  responses.value[code] = {
    failed: true, conflict: changed || responses.value[code]?.conflict,
    message: changed ? '这个角色已被其他管理员修改。载入最新配置会替换此角色的草稿。' : errorMessage(error),
  }
}

/** 按点击时的角色代码提取最新版本。重新读取整份目录后只替换该角色，防止误清其他草稿。 */
async function reloadRole() {
  if (saving.value) return
  const code = selected.value
  saving.value = true
  try {
    const latest = await api<Catalog>('/role-policies')
    const fresh = latest.roles.find(item => item.code === code)
    if (!fresh) throw new Error('角色已不可用。')
    replaceRole(fresh)
    responses.value[code] = { message: '已载入最新配置。' }
  } catch (error) { report(code, error) }
  finally { saving.value = false }
}
onMounted(load)
</script>

<template>
  <header class="page-intro policy-heading">
    <div>
      <h1>{{ matrix ? '权限矩阵' : '角色与权限' }}</h1>
      <p v-if="matrix">对比各岗位已保存的配置。选择角色名称可查看或调整该角色。</p>
      <p v-else>业务权限决定成员能执行的操作，菜单决定侧栏显示的入口。</p>
    </div>
    <RouterLink v-if="matrix" aria-current="false" class="secondary-button" :to="{ name: 'role-settings', query: { role: selected } }">返回角色配置</RouterLink>
    <RouterLink v-else aria-current="false" class="secondary-button" :to="{ name: 'role-settings', query: { view: 'matrix' } }">对比各角色权限</RouterLink>
  </header>
  <p v-if="busy" role="status">正在读取角色配置…</p>
  <div v-else-if="error" class="notice" role="alert">{{ error }} <button class="secondary-button" @click="load">重试</button></div>
  <p v-else-if="catalog && !catalog.roles.length" role="status">暂无可查看的工作区角色。</p>
  <template v-else-if="catalog && matrix">
    <p v-if="Object.values(responses).some(item => item.conflict)" class="draft-hint" role="status">
      部分角色的配置已被其他管理员更新。此处显示上次载入的版本，请返回角色配置核对冲突。
    </p>
    <p v-else-if="Object.keys(changes).length" class="draft-hint" role="status">
      {{ Object.keys(changes).length }} 个角色有未保存的修改。矩阵不含草稿，返回角色配置可继续编辑。
    </p>
    <RoleMatrix :roles="catalog.roles" :permissions="catalog.permissions" :menus="displayMenus" />
  </template>
  <div v-else-if="catalog && role && draft" class="policy-layout">
    <section class="panel role-list" aria-labelledby="roles-title">
      <h2 id="roles-title">工作区角色 <span>{{ catalog.roles.length }}</span></h2>
      <button v-for="item in catalog.roles" :key="item.code" type="button" :aria-pressed="item.code === selected" :disabled="saving"
        @click="router.replace({ name: 'role-settings', query: { role: item.code } })">
        <span>{{ item.name }}</span>
        <small v-if="responses[item.code]?.conflict" class="draft-hint">版本冲突</small>
        <small v-else-if="changes[item.code]" class="draft-hint">未保存</small>
        <small v-else>{{ item.editable ? item.permissions.length + ' 项权限 · ' + item.menus.length + ' 个菜单' : '固定角色' }}</small>
      </button>
    </section>
    <form class="panel policy-editor" @submit.prevent="save">
      <header class="role-heading"><h2>{{ role.name }}</h2><span>{{ role.editable ? '配置版本 ' + role.version : '固定角色 · 只读' }}</span></header>
      <p v-if="!role.editable" class="menu-hint">{{ role.name }}拥有固定的管理权限。可从角色列表选择其他岗位进行调整。</p>
      <fieldset :disabled="saving" v-if="role.editable">
        <legend>业务权限 <span aria-hidden="true">{{ draft.permissions.length }} / {{ permissions.length }}</span></legend>
        <div class="permission-options">
          <label v-for="option in permissions" :key="option.code" class="policy-option" :class="{ missing: requiredPermissions.includes(option) }">
            <input type="checkbox" :checked="draft.permissions.includes(option.code)"
              @change="togglePermission(option.code, checked($event))" />
            <span>{{ option.name }}<small>{{ descriptions[option.code] }}</small></span>
          </label>
        </div>
      </fieldset>
      <fieldset v-if="role.editable" :disabled="saving">
        <legend>可见菜单 <span aria-hidden="true">{{ draft.menus.length }} / {{ menus.length }}</span></legend>
        <p class="menu-hint">快捷入口随所属菜单显示。知识库的资料范围由成员资格和文件查看权决定。</p>
        <div class="menu-options">
          <label v-for="option in menus" :key="option.code" class="policy-option">
            <input type="checkbox" :checked="draft.menus.includes(option.code)" :aria-label="option.name"
              :aria-describedby="option.shortcuts ? 'shortcuts-' + option.code : undefined"
              @change="toggleMenu(option.code, checked($event))" />
            <span>{{ option.name }}<small v-if="option.shortcuts" :id="'shortcuts-' + option.code">{{ option.shortcuts }}</small></span>
          </label>
        </div>
      </fieldset>
      <template v-if="!role.editable">
        <section><h3>已授予的业务权限</h3><p>{{ permissions.filter(item => role?.permissions.includes(item.code)).map(item => item.name).join('、') }}</p></section>
        <section><h3>可见菜单</h3><p>{{ menus.filter(item => role?.menus.includes(item.code)).map(item => item.name).join('、') }}</p>
          <p class="menu-hint">权限矩阵随「角色与权限」菜单显示。</p>
        </section>
      </template>
      <footer v-else class="policy-actions">
        <div v-if="dirty" class="draft-summary">
          <strong>待保存 · {{ role.name }}</strong>
          <p v-for="line in changes[role.code]" :key="line">{{ line }}</p>
        </div>
        <p v-if="requiredPermissions.length" class="notice" role="status">要保存当前选择，还需在“业务权限”勾选{{ requiredPermissions.map(item => '「' + item.name + '」').join('、') }}。</p>
        <p v-else-if="draft.permissions.includes('USE_KNOWLEDGE') && !draft.menus.includes('TEAM_KNOWLEDGE') && !draft.menus.includes('CAMPUS_KNOWLEDGE')" class="menu-hint">已授予使用知识库的权限。要在侧栏显示入口，请在“可见菜单”勾选相应知识库。</p>
        <p v-if="!preview && role.permissions.includes('MANAGE_FILES') && !draft.permissions.includes('MANAGE_FILES')" class="notice">
          保存后，失去文件与分享权限的成员所创建的有效分享将终止。
        </p>
        <p v-if="dirty && !draft.menus.length" class="menu-hint">保存后，仅拥有此角色的成员登录时将看到空工作区。</p>
        <section v-if="preview" class="impact" aria-labelledby="impact-title">
          <strong id="impact-title" ref="impactTitle" tabindex="-1">变更影响 · {{ role.name }}</strong>
          <p>该角色有 {{ preview.accounts }} 个在用账号。合并其他角色后，{{ preview.menuChanges }} 人的菜单会变化。</p>
          <p v-if="!preview.changedAccounts">成员的实际业务权限不变。</p>
          <template v-else>
            <p>{{ preview.changedAccounts }} 人的业务权限会变化，以下按功能分别计数。</p>
            <ul>
              <template v-for="item in permissions" :key="item.code">
                <li v-if="preview.gained[item.code]">新增{{ item.name }} · {{ preview.gained[item.code] }} 人</li>
                <li v-if="preview.lost[item.code]">失去{{ item.name }} · {{ preview.lost[item.code] }} 人</li>
              </template>
            </ul>
          </template>
          <p v-if="preview.endingShares" class="notice">将终止 {{ preview.endingShares }} 条分享及其凭证。恢复角色权限也不会重新启用旧分享。</p>
          <p v-else>没有分享会被终止。</p>
        </section>
        <p v-if="feedback" :class="feedback.failed ? 'notice' : 'success-notice'" :role="feedback.failed ? 'alert' : 'status'">{{ feedback.message }}</p>
        <div class="workflow-actions"><button class="primary-button" :disabled="!dirty || saving || feedback?.conflict || requiredPermissions.length > 0">{{ saving ? '正在处理…' : preview ? '确认保存' : '预览影响' }}</button>
          <button v-if="preview" type="button" class="secondary-button" @click="dismissImpact">返回编辑</button>
          <button v-if="feedback?.conflict" type="button" class="secondary-button" :disabled="saving" @click="reloadRole">载入最新配置</button>
          <button v-else-if="dirty" type="button" class="secondary-button" :disabled="saving" @click="reset(role)">还原修改</button>
        </div>
      </footer>
    </form>
  </div>
</template>

<style scoped>
.impact { display: grid; gap: 8px; padding: 14px; border-left: 3px solid var(--accent); background: var(--raised); border-radius: 6px; }
.impact strong { scroll-margin: 2rem; }
.impact ul { margin: 0; padding-left: 1.25rem; }
.impact p { margin: 0; }
.policy-heading, .role-heading, .role-list h2 {
  display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap;
}
.policy-layout { display: grid; grid-template-columns: minmax(185px, .29fr) minmax(0, 1fr); gap: 16px; align-items: start; }
.role-list { padding: 10px; display: grid; gap: 4px; }
.role-list h2 { margin: 6px 10px 10px; font-size: .83rem; color: var(--muted); font-weight: 540; }
.role-list button {
  display: grid; text-align: start; gap: 4px; padding: 12px; color: inherit; font-size: .9rem;
  border: 1px solid transparent; border-radius: 8px; background: transparent; cursor: pointer;
  transition: background-color 140ms ease, border-color 140ms ease; overflow-wrap: anywhere;
}
.role-list button:hover:enabled { background: var(--raised); }
.role-list button[aria-pressed=true] {
  color: var(--accent); font-weight: 600;
  background: color-mix(in srgb, var(--accent) 8%, var(--surface));
  border-color: color-mix(in srgb, var(--accent) 24%, var(--surface));
}
.role-list small, .role-heading span, .menu-hint, .policy-option small, .policy-editor legend span {
  color: var(--muted); font-size: .8rem; font-weight: 400; font-variant-numeric: tabular-nums;
}
.role-list .draft-hint, p.draft-hint { color: var(--amber); }
p.draft-hint { font-size: .875rem; }
.policy-editor { display: grid; gap: 20px; padding: clamp(16px, 2vw, 24px); }
.role-heading h2 { font-size: 1.25rem; font-weight: 610; }
.policy-editor h3 { font-size: 1rem; margin: 0 0 8px; }
.policy-editor section p { font-size: .875rem; line-height: 1.8; }
.policy-editor fieldset { min-width: 0; margin: 0; border: 0; padding: 0; }
.policy-editor legend { width: 100%; font-size: .94rem; font-weight: 610; padding: 0 0 8px; margin-bottom: 8px; border-bottom: 1px solid var(--border); }
.policy-editor legend span { margin-inline-start: 6px; }
.permission-options, .menu-options { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 208px), 1fr)); gap: 4px 12px; }
.menu-hint { line-height: 1.6; }
.menu-options { margin-block-start: 8px; }
.policy-option {
  display: grid; grid-template-columns: 18px minmax(0,1fr); align-items: start; gap: 10px;
  min-height: 40px; padding: 10px 8px; font-size: .9rem; line-height: 20px; border-radius: 6px; cursor: pointer;
}
.policy-option:hover, .policy-option:focus-within { background: var(--raised); }
.policy-option input { width: 17px; height: 17px; margin: 1px 0 0; accent-color: var(--accent); cursor: inherit; }
.policy-option:has(:disabled) { color: var(--quiet); cursor: default; }
.policy-option small { display: block; line-height: 1.5; margin-top: 3px; }
.policy-option.missing { color: var(--amber); background: color-mix(in srgb, var(--amber) 8%, var(--surface)); }
.policy-actions { display: grid; gap: 12px; border-top: 1px solid var(--border); padding-top: 16px; font-size: .875rem; }
.draft-summary { display: grid; gap: 4px; color: var(--muted); }
.draft-summary strong { color: var(--text); font-weight: 580; }
@media(max-width: 960px) {
  .policy-layout { grid-template-columns: minmax(0, 1fr); }
  .role-list { grid-template-columns: repeat(auto-fit, minmax(min(100%, 8rem), 1fr)); }
  .role-list button { padding: 8px; }
  .role-list h2 { grid-column: 1/-1; margin-bottom: 4px; }
}
@media(max-width: 730px) {
  .policy-option { min-height: 44px; }
  .role-list button { font-size: .86rem; }
  .role-list small { font-size: .76rem; }
}
</style>
