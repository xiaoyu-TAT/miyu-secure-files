<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { api, ApiError, errorMessage } from '../api/workflow'
import PaginationControls from './PaginationControls.vue'

/** 目录只使用服务端按成员和原件版本筛出的结果。浏览器内筛选和分页不扩展可见范围。 */
interface Source {
  topic: string;     // 资料所属主题
  title: string;     // 在目录中显示并参与搜索的标题
  question: string;  // 选择后交给问答框的示例问题
  fileId: string;    // 来源原件的文件编号
  versionId: string  // 本条资料登记的原件版本，打开时校验
}

const props = defineProps<{
  scopeId: string  // 当前知识库标识，用来选择可见目录
  draft: string // 已输入的问题，选择不同示例时先确认
}>()
const emit = defineEmits<{
  example: [question: string];  // 把示例问题回填到上层输入框，由用户确认是否发送
  refreshed: [sources: Source[]] // 重读后由上层核对已展示的团队引用
  sessionExpired: []            // 登录已失效，通知工作台清理当前身份
}>()
const sources = ref<Source[]>([])
const topic = ref('')
const search = ref('')
const page = ref(1)
const pageSize = 5
const loading = ref(false)
const error = ref('')
let request: AbortController | undefined
const categories = computed(() => [...new Set(sources.value.map(item => item.topic))].sort((a, b) => a.localeCompare(b, 'zh-CN')))
const query = computed(() => search.value.trim().toLowerCase())
const filtered = computed(() => sources.value.filter(item =>
  (!topic.value || item.topic === topic.value) &&
  [item.title, item.topic, item.question].some(field => field.toLowerCase().includes(query.value))))
const rows = computed(() => filtered.value.slice((page.value - 1) * pageSize, page.value * pageSize))
watch([topic, search], () => { page.value = 1 })
const confirming = ref('')
const directory = ref<HTMLElement>()
let sourceButton: HTMLButtonElement | null = null
watch([topic, search, page, () => props.draft], () => { confirming.value = '' })

/** 示例只回填，不会提交问题。原草稿非空时先让使用者核对，取消后恢复键盘焦点。 */
async function choose(item: Source, event: MouseEvent) {
  if (!props.draft.trim() || props.draft === item.question) {
    emit('example', item.question)
    return
  }
  sourceButton = event.currentTarget as HTMLButtonElement
  confirming.value = item.versionId
  await nextTick()
  directory.value?.querySelector<HTMLButtonElement>('.replace-question button')?.focus()
}
async function cancelReplacement() {
  confirming.value = ''
  await nextTick()
  sourceButton?.focus()
}
function resetFilters() {
  topic.value = ''
  search.value = ''
  directory.value?.querySelector('input')?.focus()
}

/** 取消前一次目录查询，重新读取可见资料。只接收本轮响应，失败时显示原因并允许重试。 */
async function load() {
  request?.abort()
  const current = new AbortController()
  request = current
  error.value = ''
  loading.value = true
  confirming.value = ''
  // 切回窗口或重试时先移除旧目录，直到本轮查询完成再展示授权范围。
  sources.value = []
  try {
    const result = await api<Source[]>('/knowledge-bases/' + encodeURIComponent(props.scopeId) + '/topics', { signal: current.signal })
    if (current.signal.aborted) return
    sources.value = result
    emit('refreshed', result)
    if (!categories.value.includes(topic.value)) topic.value = ''
    page.value = Math.min(page.value, Math.max(1, Math.ceil(filtered.value.length / pageSize)))
  } catch (cause) {
    if (current.signal.aborted) return
    if (cause instanceof ApiError && cause.status === 401) emit('sessionExpired')
    else error.value = errorMessage(cause)
    emit('refreshed', [])
  } finally {
    if (!current.signal.aborted) loading.value = false
  }
}

/** 用户从原件页返回时，资料或成员范围可能已变化，因此重新核对目录。 */
function visibleAgain() { if (!document.hidden) void load() }
onMounted(() => { void load(); document.addEventListener('visibilitychange', visibleAgain) })
onBeforeUnmount(() => { request?.abort(); document.removeEventListener('visibilitychange', visibleAgain) })
</script>

<template>
  <section ref="directory" class="panel workflow-panel knowledge-directory" aria-label="可查资料">
    <header><h2>可查资料</h2><p v-if="!loading && !error" class="muted">{{ sources.length }} 份资料 · {{ categories.length }} 个主题</p></header>
    <p v-if="loading" role="status">正在读取资料目录…</p>
    <p v-else-if="error" class="notice" role="alert">目录读取失败。{{ error }}
      <button type="button" class="secondary-button" @click="load">重新读取</button></p>
    <p v-else-if="!sources.length" role="status">当前账号暂无可查资料。</p>
    <template v-else>
      <div class="workflow-actions directory-filters">
        <label>资料主题<select v-model="topic"><option value="">全部主题</option>
          <option v-for="category in categories" :key="category">{{ category }}</option></select></label>
        <label>查找资料<input v-model="search" type="search" placeholder="标题、主题或示例问题" /></label>
      </div>
      <div v-if="topic || query" class="directory-count">
        <span role="status">找到 {{ filtered.length }} 份资料</span>
        <button class="secondary-button" type="button" @click="resetFilters">清除筛选</button>
      </div>
      <ul v-if="rows.length" class="workflow-list">
        <li v-for="item in rows" :key="item.versionId">
          <div>
            <RouterLink :to="scopeId === 'hutb-public'
              ? { name: 'hutb-source', params: { documentId: item.fileId, versionId: item.versionId } }
              : { name: 'file', params: { fileId: item.fileId }, query: { version: item.versionId } }" target="_blank" rel="noopener">{{ item.title }}</RouterLink>
            <small>{{ item.topic }}<span v-if="item.question"> · {{ item.question }}</span></small>
          </div>
          <div v-if="confirming === item.versionId" class="replace-question" role="group" aria-label="替换当前问题" @keydown.esc="cancelReplacement">
            <span>替换当前问题？</span>
            <button type="button" class="secondary-button" @click="cancelReplacement">取消</button>
            <button type="button" class="primary-button" @click="emit('example', item.question)">确认替换</button>
          </div>
          <button v-else-if="item.question" type="button" class="secondary-button" :aria-label="'填入示例问题：' + item.question"
            @click="choose(item, $event)">填入问题</button>
        </li>
      </ul>
      <p v-else role="status">没有符合条件的资料。</p>
      <PaginationControls v-if="filtered.length > pageSize" :page="page" :size="pageSize" :total="filtered.length" @change="page = $event" />
    </template>
  </section>
</template>

<style scoped>
.knowledge-directory header { display: flex; align-items: baseline; flex-wrap: wrap; gap: .4rem .8rem; }
.knowledge-directory header p { margin: 0; }
.directory-filters { align-items: end; margin-block: .8rem; }
.directory-filters label { flex: 1 1 12rem; }
.knowledge-directory .workflow-list li { align-items: center; gap: .65rem; }
.knowledge-directory .workflow-list li > div { min-width: 0; }
.knowledge-directory .workflow-list a { overflow-wrap: anywhere; }
.knowledge-directory .workflow-list small { display: block; margin-top: .2rem; overflow-wrap: anywhere; }
.directory-count, .replace-question { display: flex; flex-wrap: wrap; align-items: center; gap: .5rem; }
.directory-count { justify-content: space-between; color: var(--muted); margin-bottom: .5rem; }
.replace-question { flex-shrink: 0; max-width: 100%; }
@media (max-width: 640px) {
  .knowledge-directory .workflow-list li { flex-wrap: wrap; justify-content: flex-start; }
  .knowledge-directory .workflow-list li > div { width: 100%; }
}
.knowledge-directory .workflow-list button { flex-shrink: 0; }
</style>
