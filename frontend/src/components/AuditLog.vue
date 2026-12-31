<script setup lang="ts">
import { computed, nextTick, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AuditExport from './AuditExport.vue'
import PaginationControls from './PaginationControls.vue'
import { api, ApiError, errorMessage, securityLevelNames } from '../api/workflow'
import type { Audit, Page } from '../api/workflow'
import { displayTime, permissionText } from './workflowLabels'
import { actionLabels, auditActor, auditObjectName, auditReason, auditSearchIds, outcomeLabels, policyText, reasonLabels } from './auditLabels'

// 审计页只负责呈现和检索已有事件。编号保留给追踪使用，列表优先展示操作和涉及的业务对象。
const emit = defineEmits<{ sessionExpired: [] }>()
const props = defineProps<{
  canExport?: boolean    // 仅展示可导出入口，服务端检查查阅与导出两项权限
  canOpenEvents?: boolean // 有普通审计入口及权限时允许从拒绝事件查看完整经过
  deniedOnly?: boolean  // 拒绝事件专页固定使用 DENIED，通用检索页允许选择其他结果
}>()
const route = useRoute()
const router = useRouter()

/** 筛选框允许保留尚未提交的修改，翻页时始终使用上一次已应用的条件。 */
interface Filters {
  q: string;        // 操作人、文件名或业务编号等检索词
  action: string;   // 动作代码，空值表示不限
  outcome: string;  // 成功、拒绝或失败的结果代码
  from: string;     // 起始日，包含当天
  to: string        // 截止日，发起查询时转换为次日零点
}
const emptyFilters = (): Filters => ({ q: '', action: '', outcome: props.deniedOnly ? 'DENIED' : '', from: '', to: '' })
const filters = ref(emptyFilters())
const applied = ref(emptyFilters())
// 仅把公开的筛选维度带到地址栏，检索词可能包含文件名或追踪编号，留在当前页。
let submitted: Filters | undefined
const filterDescription = computed(() => {
  const { action, outcome, from, to, q } = applied.value
  const range = from === to ? from : [from || '不限起始', to || '不限结束'].join(' 至 ')
  return [actionLabels[action], outcomeLabels[outcome], range, q.trim() && '已按关键词筛选'].filter(Boolean).join(' · ')
})
const canClear = computed(() => [applied.value, filters.value].some(item =>
  item.q || item.action || item.from || item.to || (!props.deniedOnly && item.outcome)))
const exportLabels: Record<string,string> = {
  Q: '关键词', CATEGORY: '类别', ACTION: '动作', OUTCOME: '结果', RISK: '风险',
  ACTOR: '操作人', FROM: '起始时间', TO: '结束时间',
}
const edited = computed(() => (Object.keys(applied.value) as (keyof Filters)[])
  .some(key => filters.value[key].trim() !== applied.value[key].trim()))
const size = 50
const page = ref(1)
const total = ref(0)
// 联查时临时改用业务编号检索。原筛选、未提交的草稿及行位置分别保留，返回时仍可继续编辑。
const related = ref<{
  kind: string;  // 联查入口的类型，如文件或申请
  id: string     // 本次联查提交给检索接口的业务编号
}>()
// 拒绝事件页既可只查拒绝，也能按权限展开完整过程。导出提示与请求都取已生效的结果条件，
// 不把未提交的关键字、原始编号或页码带进确认文案。
const exportScope = computed(() => {
  if (!related.value) return filterDescription.value
  const title = related.value.kind === '完整授权过程' ? related.value.kind : related.value.kind + '关联事件'
  return title + ' · ' + (outcomeLabels[applied.value.outcome] || '全部处理结果')
})
// 从拒绝事件临时展开完整过程时，当前列表和导出包含全部结果。再次检索仍按原页面限制，只查拒绝事件。
const fullFromDenied = computed(() => props.deniedOnly && related.value?.kind === '完整授权过程')
let original: {
  filters: Filters;  // 联查前已经生效的条件，返回时按它重新读取
  draft: Filters;    // 尚在编辑的筛选条件，只用于恢复表单
  page: number;      // 原结果所在的页码
  scroll: number;    // 原页面的纵向滚动距离
  rowId: string      // 需重新展开并聚焦的审计事件编号
} | undefined
let generation = 0
let active = true
onUnmounted(() => { active = false; generation++ })
const entries = ref<Audit[]>([])
const message = ref('')
const loading = ref(false)
const classificationLabels = { AVAILABLE: '建议可用', UNAVAILABLE: '建议不可用', NOT_REQUESTED: '未关联建议' }
const auditTime = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium',
})

/** 问答请求处理成功时可能没有答复。直接写出问答结果，方便区分正常查无依据与拒绝或失败。 */
function isCompletedQuestion(entry: Audit) {
  return entry.action === 'KNOWLEDGE_QUESTION' && entry.outcome === 'SUCCESS' &&
    entry.reasonCode != null && Object.hasOwn(reasonLabels, entry.reasonCode)
}

/** 上海日期转为 UTC 边界。结束日用次日零点，包含当日所有微秒记录。 */
function boundary(date: string, nextDay = false) {
  const midnight = Date.parse(date + 'T00:00:00+08:00')
  return new Date(midnight + (nextDay ? 86_400_000 : 0)).toISOString()
}

/** 导出复用列表已经提交的范围。独立生成参数，避免把页码带入整批附件。 */
function selection() {
  const { action, outcome, from, to, q } = applied.value
  const params = new URLSearchParams({ q: q.trim() })
  if (action) params.set('action', action)
  if (outcome) params.set('outcome', outcome)
  if (from) params.set('from', boundary(from))
  if (to) params.set('to', boundary(to, true))
  return params
}

/** 取当前筛选条件下的指定页。每轮递增序号，迟到的响应和错误都不得覆盖新结果，页码越界时重查末页。 */
async function find(at = page.value) {
  const ticket = ++generation
  loading.value = true
  message.value = ''
  entries.value = []
  page.value = at
  try {
    const params = selection()
    params.set('page', String(at))
    params.set('size', String(size))
    const result = await api<Page<Audit>>(`/audit-events?${params}`)
    if (ticket !== generation) return
    const last = Math.max(1, Math.ceil(result.total / size))
    if (at > last) { await find(last); return }
    entries.value = result.items
    total.value = result.total
  } catch (error) {
    if (ticket !== generation) return
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else message.value = errorMessage(error)
  } finally { if (ticket === generation) loading.value = false }
}

/** 以新条件开始独立查询，退出关联追踪模式。复制筛选对象可避免输入时改写已应用条件。 */
function applyFilters(next: Filters) {
  related.value = undefined
  original = undefined
  filters.value = { ...next }
  applied.value = next
  void find(1)
}

/**
 * 日期、操作或结果改变时同步工作区快捷入口，重载也能复现这些公开条件。
 * 只改变关键词时地址没有变化，直接检索；其他情况由下方路由监听统一加载一次。
 */
async function search(clear = false) {
  const next = clear ? emptyFilters() : { ...filters.value }
  if (props.deniedOnly) next.outcome = 'DENIED'
  const { action, outcome, from, to } = next
  const query = { action: action || undefined, outcome: props.deniedOnly ? undefined : outcome || undefined,
    from: from || undefined, to: to || undefined }
  if (Object.entries(query).every(([key, value]) => route.query[key] === value)) {
    applyFilters(next)
    return
  }
  submitted = next
  try { await router.replace({ path: route.path, query }) }
  finally { if (submitted === next) submitted = undefined }
}

/** 联查以服务端已给出的业务编号单独检索；保留原结果位置和已展开的行。 */
async function follow(kind: string, id: string, rowId: string, full = false) {
  if (full && !props.canOpenEvents) return
  original ??= { filters: { ...applied.value }, draft: { ...filters.value }, page: page.value, scroll: window.scrollY, rowId }
  related.value = { kind, id }
  applied.value = { ...emptyFilters(), q: id }
  if (full) applied.value.outcome = ''
  filters.value = { ...applied.value }
  await find(1)
  if (active) document.getElementById('audit-title')?.focus()
}

/** 返回联查起点时重新读取该页。表格渲染后再展开原记录并恢复键盘焦点和滚动位置。 */
async function back() {
  if (!original) return
  const previous = original
  original = undefined
  related.value = undefined
  applied.value = previous.filters
  filters.value = previous.draft
  await find(previous.page)
  await nextTick()
  if (!active) return // 等待原查询期间离开审计页时，不能移动新页面的焦点或滚动位置。
  const details = document.getElementById('trace-' + previous.rowId) as HTMLDetailsElement | null
  if (details) {
    details.open = true
    details.querySelector('summary')?.focus({ preventScroll: true })
  }
  window.scrollTo(0, previous.scroll)
}

/** 下钻链接只接受真实日历日期和已定义的处理结果、操作类型。 */
function calendarDate(value: unknown) {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return ''
  const timestamp = Date.parse(value + 'T00:00:00Z')
  return Number.isFinite(timestamp) && new Date(timestamp).toISOString().startsWith(value) ? value : ''
}

watch([() => route.path, () => route.query, () => route.hash, () => props.deniedOnly], () => {
  if (route.path !== '/auditor' && route.path !== '/audit/denied') return
  const preset = emptyFilters()
  preset.from = calendarDate(route.query.from)
  preset.to = calendarDate(route.query.to)
  if (preset.from && preset.to && preset.from > preset.to) preset.from = preset.to = ''
  const outcome = route.query.outcome
  if (!props.deniedOnly && typeof outcome === 'string' && Object.hasOwn(outcomeLabels, outcome)) preset.outcome = outcome
  const action = route.query.action
  if (typeof action === 'string' && Object.hasOwn(actionLabels, action)) preset.action = action
  // 从侧栏切换同一路径下的预设时清空旧关键词，避免误将原条件带入新页面。
  if (submitted && submitted.action === preset.action && submitted.outcome === preset.outcome &&
      submitted.from === preset.from && submitted.to === preset.to) preset.q = submitted.q
  // 告警页仅通过地址片段传内部编号。过滤掉自由文本、无关片段和无事件权限的调用者。
  const alert = /^#alert=([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$/i.exec(route.hash)
  if (alert && props.canOpenEvents && !props.deniedOnly) preset.q = alert[1]!
  related.value = original = undefined
  applyFilters(preset)
}, { immediate: true })
</script>

<template>
  <header class="page-intro">
    <h1>{{ related?.kind === '完整授权过程' ? '完整授权过程' : deniedOnly ? '拒绝事件' : '事件检索' }}</h1>
    <p v-if="related?.kind === '完整授权过程'">当前展示此文件的全部关联事件，包括成功、拒绝与失败。</p>
    <p v-else-if="deniedOnly">按操作者、文件或追踪编号查找被拒绝的操作，展开记录查看原因。</p>
    <p v-else-if="applied.action === 'ROLE_POLICY_UPDATED'">权限变更记录按生效时间排列。展开追踪详情，核对角色版本、功能权限和可见菜单。</p>
    <p v-else-if="applied.outcome === 'FAILURE'">当前只显示失败事件。展开追踪详情，核对原因代码和请求编号。</p>
    <p v-else>按操作、处理结果或日期查找记录，展开追踪详情可联查相关事件。</p>
  </header>
  <section class="panel workflow-panel audit-panel" aria-labelledby="audit-title">
    <form class="inline-form audit-filters" :class="{ 'denied-only': deniedOnly }" @submit.prevent="search()">
      <label>检索审计记录<input v-model="filters.q" type="search" maxlength="180" placeholder="文件名、操作者或审批编号" /></label>
      <label>操作类型<select v-model="filters.action"><option value="">全部操作</option><option v-for="(label, code) in actionLabels" :key="code" :value="code">{{ label }}</option></select></label>
      <label v-if="!deniedOnly">处理结果<select v-model="filters.outcome"><option value="">全部结果</option><option v-for="(label, code) in outcomeLabels" :key="code" :value="code">{{ label }}</option></select></label>
      <label>开始日期（上海）<input v-model="filters.from" type="date" :max="filters.to || undefined" /></label>
      <label>结束日期（上海）<input v-model="filters.to" type="date" :min="filters.from || undefined" /></label>
      <button class="primary-button" :disabled="loading" :aria-describedby="fullFromDenied ? 'denied-search-hint' : undefined">
        {{ fullFromDenied ? '仅查拒绝事件' : '检索' }}
      </button>
      <p v-if="fullFromDenied" id="denied-search-hint">重新检索会退出完整授权过程，只显示符合条件的拒绝事件。</p>
    </form>
    <div class="audit-heading">
      <h2 id="audit-title" tabindex="-1">审计记录</h2>
      <span v-if="!loading && !message" class="audit-count">{{ total.toLocaleString('zh-CN') }} 条</span>
      <template v-if="related">
        <span>{{ exportScope }}</span>
        <button type="button" class="secondary-button" :disabled="loading" @click="back">返回原查询</button>
      </template>
      <template v-else>
        <span v-if="filterDescription" class="applied-filters">{{ filterDescription }}</span>
        <button v-if="canClear" type="button" class="reset-filters" :disabled="loading" @click="search(true)">清除筛选</button>
      </template>
      <AuditExport v-if="canExport && !loading && !message && total > 0" :params="selection().toString()" :total="total"
        :scope="exportScope" :dirty="edited" @session-expired="emit('sessionExpired')" />
    </div>
    <p v-if="message" class="notice" role="alert">审计记录读取失败。{{ message }} <button class="secondary-button" @click="find()">重试</button></p>
    <div v-if="entries.length" class="table-scroll">
      <table class="audit-table" aria-label="审计记录">
        <thead><tr><th scope="col">操作</th><th scope="col">操作者</th><th scope="col">处理结果</th><th scope="col">涉及对象</th></tr></thead>
        <tbody>
          <tr v-for="entry in entries" :key="entry.id">
            <td>
              <span>{{ actionLabels[entry.action] ?? '其他操作' }}</span>
              <small><time :datetime="entry.occurredAt">{{ auditTime.format(new Date(entry.occurredAt)) }}</time></small>
            </td>
            <td class="actor"><span class="mobile-label" aria-hidden="true">操作者</span>{{ auditActor(entry) }}</td>
            <td>
              <template v-if="entry.reasonCode && isCompletedQuestion(entry)">{{ reasonLabels[entry.reasonCode] }}</template>
              <template v-else>
                <span class="outcome" :data-value="entry.outcome">{{ outcomeLabels[entry.outcome] ?? '其他结果' }}</span>
                <small v-if="auditReason(entry)">{{ auditReason(entry) }}</small>
              </template>
              <small v-if="entry.classificationStatus">{{ classificationLabels[entry.classificationStatus] }}</small>
              <small v-if="entry.confirmedSecurityLevel">确认密级 · {{ securityLevelNames[entry.confirmedSecurityLevel] }}</small>
            </td>
            <td class="audit-object">
              <span v-if="auditObjectName(entry)">{{ auditObjectName(entry) }}</span>
              <small v-if="entry.action === 'KNOWLEDGE_QUESTION' && entry.knowledgeSources.length">
                引用了 {{ entry.knowledgeSources.length }} 份资料
              </small>
              <details :id="'trace-' + entry.id">
                <summary>查看追踪详情</summary>
                <div class="workflow-actions">
                  <button v-if="entry.targetId && canOpenEvents && related?.kind !== '完整授权过程'" class="secondary-button"
                    @click="follow('完整授权过程', entry.targetId, entry.id, true)">查看完整授权过程</button>
                  <button v-if="entry.targetId" class="secondary-button" @click="follow('文件', entry.targetId, entry.id)">查看此文件的{{ deniedOnly ? '拒绝事件' : '事件' }}</button>
                  <button v-if="entry.accessRequestId" class="secondary-button" @click="follow('申请', entry.accessRequestId, entry.id)">查看此申请的{{ deniedOnly ? '拒绝事件' : '事件' }}</button>
                  <!-- 文件审批单与访问申请、已发分享的编号不同。同一张单的提交和决定会写入不同事件，按单号单独核对。 -->
                  <button v-if="entry.aiReviewId && related?.id !== entry.aiReviewId" class="secondary-button"
                    @click="follow('云端处理', entry.aiReviewId, entry.id)">查看云端处理记录</button>
                  <button v-if="entry.destructionReviewId && related?.id !== entry.destructionReviewId" class="secondary-button"
                    @click="follow('归档销毁', entry.destructionReviewId, entry.id)">查看销毁记录</button>
                  <button v-if="entry.fileReviewId && related?.id !== entry.fileReviewId" class="secondary-button"
                    @click="follow('文件审批', entry.fileReviewId, entry.id)">查看本单{{ deniedOnly ? '拒绝事件' : '审批记录' }}</button>
                  <button v-if="entry.shareId" class="secondary-button" @click="follow('分享', entry.shareId, entry.id)">查看此分享的{{ deniedOnly ? '拒绝事件' : '事件' }}</button>
                </div>
                <dl class="audit-details">
                  <template v-if="entry.action === 'AUDIT_EXPORT'">
                    <div v-if="entry.exportRows != null"><dt>导出条数</dt><dd>{{ entry.exportRows }}</dd></div>
                    <div><dt>筛选维度</dt><dd>{{ entry.exportFilters?.map(key => exportLabels[key] ?? key).join('、') || '全部记录' }}</dd></div>
                  </template>
                  <template v-if="entry.action === 'ROLE_POLICY_UPDATED'">
                    <div v-if="entry.policyRoleId"><dt>角色编号</dt><dd><code>{{ entry.policyRoleId }}</code></dd></div>
                    <div v-if="entry.policyVersion != null"><dt>生效版本</dt><dd>{{ entry.policyVersion }}</dd></div>
                    <div v-if="entry.permissions"><dt>保存的功能权限</dt><dd>{{ policyText(entry.permissions) }}</dd></div>
                    <div v-if="entry.policyMenus"><dt>保存的菜单</dt><dd>{{ policyText(entry.policyMenus) }}</dd></div>
                  </template>
                  <div v-if="entry.permissions?.length && !entry.policyRoleId"><dt>授权动作</dt><dd>{{ permissionText(entry.permissions) }}</dd></div>
                  <div v-if="entry.expiresAt"><dt>关联截止时间</dt><dd>{{ displayTime(entry.expiresAt) }}</dd></div>
                  <div v-if="entry.versionId"><dt>版本编号</dt><dd><code>{{ entry.versionId }}</code></dd></div>
                  <div v-if="entry.sourceVersionId"><dt>来源版本</dt><dd><code>{{ entry.sourceVersionId }}</code></dd></div>
                  <div v-if="entry.checkId"><dt>校验任务</dt><dd><code>{{ entry.checkId }}</code></dd></div>
                  <div v-if="entry.alertId"><dt>告警编号</dt><dd><code>{{ entry.alertId }}</code></dd></div>
                  <div v-if="entry.previewPage"><dt>预览页码</dt><dd>{{ entry.previewPage }}</dd></div>
                  <div v-if="entry.viewAclId && entry.viewAclId !== entry.aclId"><dt>同时使用的查看授权</dt><dd><code>{{ entry.viewAclId }}</code></dd></div>
                  <div v-if="entry.viewAccessRequestId && entry.viewAccessRequestId !== entry.accessRequestId"><dt>查看申请编号</dt><dd><code>{{ entry.viewAccessRequestId }}</code></dd></div>
                  <div v-if="entry.subjectId"><dt>涉及成员编号</dt><dd><code>{{ entry.subjectId }}</code></dd></div>
                  <template v-for="[label, id] in auditSearchIds(entry)" :key="label">
                    <div v-if="id"><dt>{{ label }}</dt><dd><code>{{ id }}</code></dd></div>
                  </template>
                  <div v-if="entry.knowledgeScope"><dt>知识库编号</dt><dd><code>{{ entry.knowledgeScope }}</code></dd></div>
                  <template v-for="(source, index) in entry.knowledgeSources" :key="source.versionId">
                    <div><dt>资料 {{ index + 1 }} 编号</dt><dd><code>{{ source.fileId }}</code></dd></div>
                    <div><dt>资料 {{ index + 1 }} 版本编号</dt><dd><code>{{ source.versionId }}</code></dd></div>
                  </template>
                  <div><dt>操作代码</dt><dd><code>{{ entry.action }}</code></dd></div>
                  <div><dt>结果代码</dt><dd><code>{{ entry.outcome }}</code></dd></div>
                  <div v-if="entry.reasonCode"><dt>原因代码</dt><dd><code>{{ entry.reasonCode }}</code></dd></div>
                </dl>
              </details>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-else-if="!message" role="status" class="audit-empty">
      <p v-if="loading">正在检索…</p>
      <p v-else-if="deniedOnly && applied.outcome === 'DENIED'">未找到符合条件的拒绝事件。</p>
      <p v-else-if="related?.kind === '完整授权过程'">未找到此文件的关联事件。</p>
      <p v-else>未找到审计记录。</p>
      <p v-if="!loading && canClear && !related">可调整关键词、日期，或清除筛选条件后重试。</p>
    </div>
    <PaginationControls v-if="entries.length" :page="page" :size="size" :total="total" @change="find" />
  </section>
</template>

<style scoped>
.audit-panel { container-type: inline-size; gap: 12px; }
.audit-filters {
  display: grid;
  grid-template-columns: minmax(210px, 1.5fr) minmax(13rem, 1fr) minmax(100px, .65fr) repeat(2, minmax(152px, .9fr)) auto;
  gap: 12px;
}
.audit-filters.denied-only { grid-template-columns: 1.5fr minmax(13rem, 1fr) repeat(2, minmax(152px, .9fr)) auto; }
.audit-filters label { min-width: 0; }
#denied-search-hint { grid-column: 1 / -1; color: var(--muted); font-size: .84rem; }
.audit-heading { display: flex; align-items: center; gap: 8px 12px; flex-wrap: wrap; margin-top: 4px; min-height: 36px; }
.audit-heading span, .audit-empty p + p { color: var(--muted); font-size: .8125rem; }
.audit-heading .applied-filters { color: var(--text); }
.audit-count { font-variant-numeric: tabular-nums; }
.audit-heading button { margin-left: auto; }
.reset-filters { min-height: 36px; padding: 4px 8px; font-size: .8125rem; border: 0; background: transparent; color: var(--accent); border-radius: 6px; cursor: pointer; }
.reset-filters:hover { background: var(--raised); }
.reset-filters:disabled { color: var(--quiet); cursor: default; }
.audit-empty { padding: 36px 8px; text-align: center; border-top: 1px solid var(--border); }
.audit-empty p:first-child { color: var(--text); }
.audit-empty p + p { margin-top: 8px; }
.audit-table { table-layout: fixed; overflow-wrap: anywhere; }
.audit-table th:nth-child(1), .audit-table th:nth-child(3) { width: 23%; }
.audit-table th:nth-child(2) { width: 16%; }
.audit-table tbody tr:hover, .audit-table tbody tr:has(details[open]) { background: color-mix(in srgb, var(--surface) 54%, var(--raised)); }
.audit-table time { font-variant-numeric: tabular-nums; }
.mobile-label { display: none; }
.outcome { display: inline-flex; align-items: center; gap: 6px; font-size: .9rem; }
.outcome::before { content: ''; inline-size: 7px; block-size: 7px; border-radius: 50%; background: currentColor; }
.outcome[data-value="SUCCESS"] { color: var(--success); }
.outcome[data-value="DENIED"] { color: var(--amber); }
.outcome[data-value="FAILURE"] { color: var(--danger); }
.audit-object details { margin-top: 2px; }
.audit-object .workflow-actions:not(:empty) { margin-top: 8px; }
.audit-object .workflow-actions .secondary-button { padding: 8px 10px; min-height: 36px; font-size: .8125rem; }

.audit-object summary {
  width: fit-content;
  color: var(--accent);
  cursor: pointer;
  font-size: .8125rem;
  padding: 4px 0;
}

.audit-object summary:hover,
.audit-object summary:focus-visible { color: inherit; }

.audit-details {
  margin: 8px 0 0;
  padding: 8px 0;
  border-top: 1px solid var(--border);
  font-size: 0.8rem;
}

.audit-details > div + div { margin-top: 6px; }
.audit-details dt { color: var(--muted); }
.audit-details dd { margin: 2px 0 0; }
.audit-details code { user-select: all; }

/* 根据审计面板的实际宽度调整，不让侧栏展开后仍按整屏宽度排列日期与长编号。 */
@container (max-width: 980px) {
  /* 拒绝事件页没有结果选择器，第三列会显示操作类型，与普通检索的第二列同样需要容纳长选项。 */
  .audit-filters, .audit-filters.denied-only { grid-template-columns: repeat(2, minmax(0, 1fr)) minmax(13rem, .8fr); }
  .audit-filters.denied-only label:first-child { grid-column: span 2; }
}
@container (max-width: 640px) {
  .audit-filters, .audit-filters.denied-only { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
  .audit-filters label:first-child, .audit-filters.denied-only label:nth-child(2), .audit-filters button { grid-column: 1 / -1; }
  .audit-filters input { padding-inline: 6px; }
  .audit-heading button, .audit-object .workflow-actions .secondary-button { min-height: 44px; }
  .audit-table, .audit-table tbody { display: block; }
  .audit-table thead { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
  .audit-table tr { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, .84fr); gap: 4px 12px; border-top: 1px solid var(--border); padding: 14px 0 6px; }
  .audit-table td { border: none; padding: 0; min-width: 0; }
  .audit-table td:first-child { font-weight: 600; }
  .audit-table td:first-child small { font-weight: 400; }
  .audit-table td:nth-child(3) { grid-column: 2; grid-row: 1; text-align: right; }
  .audit-table .actor, .audit-table .audit-object { grid-column: 1 / -1; }
  .audit-table .actor { display: flex; gap: 8px; font-size: .8125rem; color: var(--muted); }
  .mobile-label { display: inline; flex: none; }
  .audit-object summary { padding: 10px 0; min-height: 44px; }
}
/* “历史查看（详情或预览）”等操作名需要为文案和原生下拉箭头同时留出宽度。 */
@container (max-width: 435px) {
  .audit-filters label:has(select) { grid-column: 1 / -1; }
}
@container (max-width: 320px) {
  .audit-filters label:has(input[type="date"]) { grid-column: 1 / -1; }
}
</style>
