<script setup lang="ts">
import { nextTick, onMounted, onUnmounted, ref } from 'vue'
import PaginationControls from './PaginationControls.vue'
import { api, ApiError, errorMessage, securityLevelNames } from '../api/workflow'
import type { Audit, Page } from '../api/workflow'
import { actionLabels, auditObjectName, auditSearchIds, outcomeLabels, reasonLabels } from './auditLabels'

// 审计页只负责呈现和检索已有事件。编号保留给追踪使用，列表优先展示操作和涉及的业务对象。
const emit = defineEmits<{ sessionExpired: [] }>()
interface Filters { q: string; outcome: string; from: string; to: string }
const emptyFilters = (): Filters => ({ q: '', outcome: '', from: '', to: '' })
const filters = ref(emptyFilters())
let applied = emptyFilters()
const size = 50
const page = ref(1)
const total = ref(0)
const related = ref<{ kind: string; id: string }>()
let original: { filters: Filters; draft: Filters; page: number; scroll: number; rowId: string } | undefined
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

async function find(at = page.value) {
  const ticket = ++generation
  loading.value = true
  message.value = ''
  entries.value = []
  page.value = at
  try {
    const params = new URLSearchParams({ page: String(at), size: String(size), q: applied.q.trim() })
    if (applied.outcome) params.set('outcome', applied.outcome)
    if (applied.from) params.set('from', boundary(applied.from))
    if (applied.to) params.set('to', boundary(applied.to, true))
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

function search() {
  related.value = undefined
  original = undefined
  applied = { ...filters.value }
  void find(1)
}

/** 联查以服务端已给出的业务编号单独检索；保留原结果位置和已展开的行。 */
async function follow(kind: string, id: string, rowId: string) {
  original ??= { filters: { ...applied }, draft: { ...filters.value }, page: page.value, scroll: window.scrollY, rowId }
  related.value = { kind, id }
  applied = { ...emptyFilters(), q: id }
  filters.value = { ...applied }
  await find(1)
  if (active) document.getElementById('audit-title')?.focus()
}

async function back() {
  if (!original) return
  const previous = original
  original = undefined
  related.value = undefined
  applied = previous.filters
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
onMounted(() => find())
</script>

<template>
  <header class="page-intro"><h1>审计工作台</h1></header>
  <section class="panel workflow-panel" aria-labelledby="audit-title">
    <h2 id="audit-title" tabindex="-1">审计记录</h2>
    <form class="inline-form" @submit.prevent="search">
      <label>检索审计记录<input v-model="filters.q" type="search" maxlength="180" placeholder="文件名、操作者或追踪编号" /></label>
      <label>处理结果<select v-model="filters.outcome"><option value="">全部结果</option><option v-for="(label, code) in outcomeLabels" :key="code" :value="code">{{ label }}</option></select></label>
      <label>开始日期（上海）<input v-model="filters.from" type="date" :max="filters.to || undefined" /></label>
      <label>结束日期（上海）<input v-model="filters.to" type="date" :min="filters.from || undefined" /></label>
      <button class="secondary-button" :disabled="loading">检索</button>
    </form>
    <div v-if="related" class="workflow-actions"><span>正在查看此{{ related.kind }}的事件</span><button class="secondary-button" :disabled="loading" @click="back">返回原查询</button></div>
    <p v-if="message" class="notice" role="alert">审计记录读取失败。{{ message }} <button class="secondary-button" @click="find()">重试</button></p>
    <div v-if="entries.length" class="table-scroll">
      <table class="audit-table">
        <thead><tr><th scope="col">操作</th><th scope="col">操作者</th><th scope="col">处理结果</th><th scope="col">涉及对象</th></tr></thead>
        <tbody>
          <tr v-for="entry in entries" :key="entry.id">
            <td>
              {{ actionLabels[entry.action] ?? '其他操作' }}
              <small><time :datetime="entry.occurredAt">{{ auditTime.format(new Date(entry.occurredAt)) }}</time></small>
            </td>
            <td>{{ entry.actorName ?? '—' }}</td>
            <td>
              <template v-if="entry.reasonCode && isCompletedQuestion(entry)">{{ reasonLabels[entry.reasonCode] }}</template>
              <template v-else>
                {{ outcomeLabels[entry.outcome] ?? '其他结果' }}
                <small v-if="entry.reasonCode">{{ reasonLabels[entry.reasonCode] ?? '原因见追踪详情' }}</small>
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
                  <button v-if="entry.targetId" class="secondary-button" @click="follow('文件', entry.targetId, entry.id)">查看此文件的事件</button>
                  <button v-if="entry.accessRequestId" class="secondary-button" @click="follow('申请', entry.accessRequestId, entry.id)">查看此申请的事件</button>
                  <button v-if="entry.shareId" class="secondary-button" @click="follow('分享', entry.shareId, entry.id)">查看此分享的事件</button>
                </div>
                <dl class="audit-details">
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
    <p v-else-if="!message" role="status">{{ loading ? '正在检索…' : '未找到审计记录。' }}</p>
    <PaginationControls v-if="!loading && !message" :page="page" :size="size" :total="total" @change="find" />
  </section>
</template>

<style scoped>
.audit-table {
  min-width: 34rem;
  table-layout: fixed;
}

.audit-table th:nth-child(1),
.audit-table th:nth-child(3) { width: 26%; }
.audit-table th:nth-child(2) { width: 16%; }
.audit-object { overflow-wrap: anywhere; }
.audit-object details { margin-block: 3px; }

.audit-object summary {
  width: fit-content;
  color: var(--muted);
  cursor: pointer;
  font-size: 0.875rem;
}

.audit-object summary:hover,
.audit-object summary:focus-visible { color: inherit; }

.audit-details {
  margin: 8px 0 0;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  font-size: 0.8rem;
}

.audit-details > div + div { margin-top: 6px; }
.audit-details dt { color: var(--muted); }
.audit-details dd { margin: 2px 0 0; }
</style>
