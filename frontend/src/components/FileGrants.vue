<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { api, ApiError, errorMessage, revoke, submitJson } from '../api/workflow'
import type { Acl, FileView, User } from '../api/workflow'
import { useWorkspaceRead } from './workspaceRead'
import GrantTerm from './GrantTerm.vue'
import MemberAccessSummary from './MemberAccessSummary.vue'
import type { Term } from './workflowLabels'
import { deadlineFor, displayTime, grantStateText, memberLabel, permissionText } from './workflowLabels'

/**
 * 文件授权与收件人邀请互相独立。本组件也可单独用于管理者按编号查阅和撤销，
 * 此时不请求文件详情，无法判断自己的内容权限，因此不展示授予入口。
 */
const props = defineProps<{ id: string; accountId: string; file?: FileView }>()
const emit = defineEmits<{ sessionExpired: []; accessChanged: [] }>()
const expire = () => emit('sessionExpired')
const { data: rows, error, busy: loading, read } = useWorkspaceRead<Acl[]>(expire)
const { data: members, error: searchError, busy: searching, read: find, clear } = useWorkspaceRead<User[]>(expire)
const adding = ref(false)
const checking = ref(false)
const inspected = ref<User>()
const checked = ref(false)
const selected = ref<User>()
const query = ref('')
const download = ref(false)
const term = ref<Term>('default')
const custom = ref('')
const confirming = ref('')
const busy = ref(false)
const notice = ref('')
const feedback = ref('')
const endpoint = '/files/' + encodeURIComponent(props.id) + '/acl'
const active = computed(() => rows.value?.filter(item => item.status === 'ACTIVE') ?? [])
const current = computed(() => active.value.filter(item => item.subjectId === selected.value?.id))
const views = computed(() => current.value.some(item => item.permissions.includes('VIEW')))
const downloads = computed(() => current.value.filter(item => item.permissions.includes('DOWNLOAD')))
const existingDownload = computed(() => downloads.value.map(item => item.expiresAt)
  .sort((a, b) => Date.parse(b) - Date.parse(a))[0])
const restores = computed(() => !views.value ? existingDownload.value : undefined)
const extra = computed(() => [...(views.value ? [] : ['VIEW']), ...(download.value && !downloads.value.length ? ['DOWNLOAD'] : [])])
const name = (item: Acl) => memberLabel({ name: item.subjectName, memberCode: item.memberCode })
const subjectOf = (item: Acl): User => ({ id: item.subjectId, name: item.subjectName, memberCode: item.memberCode })

/** 撤权只结束这一项。按账号区分其余有效授权，不读取本账号无权查看的邀请。 */
function effect(item: Acl) {
  const remaining = new Set(active.value.filter(row => row.id !== item.id && row.subjectId === item.subjectId)
    .flatMap(row => row.permissions))
  if (remaining.has('DOWNLOAD') && !remaining.has('VIEW')) return '对方仍有下载授权，但缺少查看权限时不能直接下载。'
  return remaining.size ? '其他授权仍允许' + permissionText([...remaining]) + '。' : '清单中没有其他有效的直接授权。'
}
function refresh() {
  confirming.value = ''
  checked.value = false
  return read(signal => api<Acl[]>(endpoint, { signal }))
}
onMounted(refresh)
function search() {
  if (busy.value) return
  return find(signal => api<User[]>('/directory/users?q=' + encodeURIComponent(query.value.trim()), { signal }))
}
watch(query, clear)
watch([selected, term, custom, download], () => { checked.value = false })
function reset() {
  adding.value = checking.value = false
  selected.value = undefined
  query.value = ''
  term.value = 'default'
  custom.value = confirming.value = notice.value = ''
  checked.value = download.value = false
  clear()
}

/** 只收到邀请的成员没有直接授权行，允许从人员目录查找。核对和新增授权共用检索，但操作分开。 */
function chooseMember(lookup: boolean) {
  reset()
  inspected.value = undefined
  feedback.value = ''
  checking.value = lookup
  adding.value = !lookup
  search()
}
function inspect(member: User) {
  reset()
  feedback.value = ''
  inspected.value = member
}

/** 写入只发一次。发生超时或状态冲突时先显示文案、回读当前授权，绝不自动补发。 */
async function save(item?: Acl) {
  if (busy.value || loading.value || !rows.value) return
  notice.value = feedback.value = ''
  const subject = selected.value
  let expiresAt
  if (!item) {
    if (!subject || !extra.value.length || (restores.value && !checked.value)) return
    try { expiresAt = deadlineFor(term.value, custom.value) }
    catch (cause) { notice.value = errorMessage(cause); return }
  }
  busy.value = true
  try {
    if (item) {
      await revoke(props.id, item.id)
      inspected.value = subjectOf(item)
      feedback.value = '已撤销' + name(item) + '的这项授权。其他授权和独立邀请仍按各自的期限和权限生效。'
      if (item.subjectId === props.accountId) emit('accessChanged')
    } else if (subject) {
      const created = await submitJson<Acl>(endpoint, {
        subjectType: 'USER', subjectId: subject.id, permissions: download.value ? ['VIEW', 'DOWNLOAD'] : ['VIEW'],
        expiresAt, confirmDownloadUntil: restores.value,
      })
      // 只有这名成员的实际授权可用于成功提示。异常响应沿用待核对分支并刷新列表，不重复提交。
      if (!created?.id || created.subjectId !== subject.id || !Array.isArray(created.permissions)
        || !created.permissions.length || !Number.isFinite(Date.parse(created.expiresAt))) throw new Error('授权结果待核对。')
      feedback.value = '已授予 ' + name(created) + ' ' + permissionText(created.permissions) + '，有效至 ' + displayTime(created.expiresAt) + '。'
    }
    reset()
    await refresh()
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 401) return expire()
    // 回执丢失时不能沿用撤权前的访问汇总，也不能把网络错误当作写入失败。
    // refresh 会先清空授权清单，使成员汇总在本轮清单返回后重新挂载并按身份复查。
    const uncertain = !(cause instanceof ApiError) || cause.status >= 500 || cause.status === 408 || cause.code === 'HTTP_ERROR'
    if (item && uncertain) inspected.value = subjectOf(item)
    notice.value = uncertain ? (item ? '撤销结果待核对。请查看最新授权和成员访问详情。' : '授权结果待核对。请先查看最新授权清单。')
      : errorMessage(cause)
    await refresh()
    if (cause instanceof ApiError && [403, 404].includes(cause.status) && cause.code !== 'DELEGATION_LIMIT') emit('accessChanged')
  } finally { busy.value = false }
}
</script>

<template>
  <section class="panel workflow-panel" aria-labelledby="acl-title">
    <div class="panel-heading">
      <h2 id="acl-title">文件授权</h2>
      <div v-if="rows && !adding && !checking" class="workflow-actions">
        <button class="secondary-button" :disabled="busy" @click="chooseMember(true)">按成员核对</button>
        <button v-if="file" class="secondary-button" :disabled="busy" @click="chooseMember(false)">新增限时授权</button>
      </div>
    </div>
    <p v-if="file && !adding" class="muted">你给同事限时授权后，对方无需再申请，可从“授权给我的”打开文件。撤销直接授权不影响独立邀请。</p>
    <p v-if="!file">可核对直接授权和你发出的邀请。管理授权不代表能查看文件内容。</p>
    <p v-if="error" class="notice" role="alert">{{ error }} <button class="secondary-button" @click="refresh">刷新授权列表</button></p>
    <p v-if="loading" role="status">正在核对授权…</p>
    <p v-if="notice" class="notice" role="alert">{{ notice }}</p>
    <p v-if="feedback" class="success-notice" role="status">{{ feedback }}</p>
    <MemberAccessSummary v-if="inspected && rows" :key="inspected.id" :file-id="id" :member="inspected" :busy="busy"
      @close="inspected = undefined" @revoke-grant="save" @session-expired="expire"
      @writing="active => { busy = active; confirming = ''; feedback = '' }" />
    <div v-if="checking || (adding && file)" class="grant-editor">
      <form v-if="!selected" class="inline-form" @submit.prevent="search">
        <label>{{ checking ? '核对成员' : '授权成员' }}<input v-model="query" type="search" placeholder="姓名或成员号" maxlength="100" /></label>
        <button class="secondary-button" :disabled="searching">查找成员</button>
      </form>
      <p v-if="searchError" class="notice" role="alert">{{ searchError }} <button class="secondary-button" @click="search">重试查找</button></p>
      <p v-else-if="searching" role="status">正在查找成员…</p>
      <div v-else-if="!selected && members" class="workflow-actions member-options">
        <button v-for="person in members.filter(person => person.id !== file?.owner.id)" :key="person.id"
          class="secondary-button" @click="checking ? inspect(person) : selected = person">{{ memberLabel(person) }}</button>
        <p v-if="members.every(person => person.id === file?.owner.id)">没有可选成员，请更换关键词。</p>
      </div>
      <form v-if="selected && file" class="workflow-panel" @submit.prevent="save()">
        <div class="workflow-actions"><strong>{{ memberLabel(selected) }}</strong>
          <button type="button" class="secondary-button" :disabled="busy" @click="selected = undefined">换人</button></div>
        <div class="workflow-actions">
          <label>权限范围<select v-model="download" :disabled="busy">
            <option :value="false">仅查看</option>
            <option v-if="file.permissions.includes('DOWNLOAD')" :value="true">查看和下载</option>
          </select></label>
          <GrantTerm v-model:term="term" v-model:custom="custom" :days="7" :disabled="busy" />
        </div>
        <p v-if="!file.previewAvailable">此格式不能在线预览。仅查看只能打开文件详情，阅读原件还需要下载权限。</p>
        <p v-if="!extra.length" role="status">已具备所选权限，无需重复授权。</p>
        <template v-else>
          <p>本次将开通《{{ file.name }}》的{{ permissionText(extra) }}权限。已有权限的期限不变。</p>
          <p>若已满足对方申请的全部权限，待审申请将自动关闭。</p>
        </template>
        <label v-if="restores" class="restore"><input v-model="checked" type="checkbox" required :disabled="busy" />
          我已了解，开通查看权限也会恢复下载。两项权限同时有效时可下载，原下载权限截止到 {{ displayTime(restores) }}（上海时间）。</label>
        <button class="primary-button" :disabled="busy || !rows || !extra.length || (!!restores && !checked)">确认授权</button>
      </form>
      <button class="secondary-button" :disabled="busy" @click="reset">{{ checking ? '取消核对' : '取消授权操作' }}</button>
    </div>
    <ul v-if="rows?.length" class="workflow-list">
      <li v-for="row in rows" :key="row.id">
        <div class="grant-summary"><strong>{{ name(row) }}</strong>
          <span>{{ permissionText(row.permissions) }} · {{ grantStateText(row.status) }}</span>
          <small>{{ row.accessRequestId ? '主管批准' : '直接授予' }}<template v-if="row.grantedBy"> · 经办人 {{ memberLabel(row.grantedBy) }}</template></small>
          <small v-if="row.expiresAt"><template v-if="row.createdAt">{{ displayTime(row.createdAt) }} </template>至 {{ displayTime(row.expiresAt) }}
            <template v-if="row.revokedAt"> · {{ displayTime(row.revokedAt) }} 撤销</template></small>
          <details v-if="row.accessRequestId"><summary>技术详情</summary><small>申请编号 <code>{{ row.accessRequestId }}</code></small></details>
        </div>
        <div v-if="confirming === row.id" class="workflow-actions confirm">
          <p>撤销 {{ name(row) }} 的这项{{ permissionText(row.permissions) }}授权？{{ effect(row) }}如需撤销邀请，请单独处理。</p>
          <button class="secondary-button" :disabled="busy" @click="confirming = ''">取消</button>
          <button class="secondary-button" :disabled="busy" @click="save(row)">确认撤销授权</button>
        </div>
        <div v-else-if="!adding && !checking" class="workflow-actions">
          <button class="secondary-button" :disabled="busy" @click="inspect(subjectOf(row))">访问详情</button>
          <button v-if="row.status === 'ACTIVE'" class="secondary-button" :disabled="busy" @click="confirming = row.id">撤销授权</button>
        </div>
      </li>
    </ul>
    <p v-else-if="rows">暂无直接授权。</p>
  </section>
</template>

<style scoped>
.panel-heading { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.grant-editor, .grant-summary { display: grid; grid-template-columns: minmax(0, 1fr); min-width: 0; gap: 6px; overflow-wrap: anywhere; }
.grant-summary summary { color: var(--link); padding-block: 6px; font-size: .83rem; }
.grant-summary code { user-select: all; }
.grant-editor { gap: 14px; padding-block: 14px; border-block: 1px solid var(--border); }
.grant-editor button { justify-self: start; }
.member-options { max-height: 12rem; overflow-y: auto; }
.confirm { max-width: 30rem; }
.restore { display: flex; align-items: center; gap: 8px; }
.restore input { flex: none; width: 18px; min-height: 18px; }
@media (max-width: 520px) {
  .workflow-actions { min-width: 0; width: 100%; }
  .workflow-actions button { flex: 1 1 auto; min-width: 0; min-height: 44px; overflow-wrap: anywhere; }
  .grant-editor :deep(.grant-term), .grant-editor :deep(.grant-term label), .grant-editor .workflow-actions > label { width: 100%; }
  .grant-summary summary { min-height: 44px; padding-block: 11px; }
}
</style>
