<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { api, ApiError, errorMessage } from '../api/workflow'
import PaginationControls from './PaginationControls.vue'

/** 目录只使用服务端按成员和原件版本筛出的结果。浏览器内筛选和分页不扩展可见范围。 */
interface Source { topic: string; title: string; question: string; fileId: string; versionId: string }
const props = defineProps<{ scopeId: string }>()
const emit = defineEmits<{ example: [question: string]; sessionExpired: [] }>()
const sources = ref<Source[]>([])
const topic = ref('')
const search = ref('')
const page = ref(1)
const pageSize = 5
const loading = ref(false)
const error = ref('')
let request: AbortController | undefined
const categories = computed(() => [...new Set(sources.value.map(item => item.topic))].sort((a, b) => a.localeCompare(b, 'zh-CN')))
const filtered = computed(() => sources.value.filter(item =>
  (!topic.value || item.topic === topic.value) && item.title.toLowerCase().includes(search.value.trim().toLowerCase())))
const rows = computed(() => filtered.value.slice((page.value - 1) * pageSize, page.value * pageSize))
watch([topic, search], () => { page.value = 1 })

async function load() {
  request?.abort()
  const current = new AbortController()
  request = current
  error.value = ''
  loading.value = true
  // 切回窗口或重试时先移除旧目录，直到本轮查询完成再展示授权范围。
  sources.value = []
  try {
    const result = await api<Source[]>('/knowledge-bases/' + encodeURIComponent(props.scopeId) + '/topics', { signal: current.signal })
    if (current.signal.aborted) return
    sources.value = result
    if (!categories.value.includes(topic.value)) topic.value = ''
    page.value = Math.min(page.value, Math.max(1, Math.ceil(filtered.value.length / pageSize)))
  } catch (cause) {
    if (current.signal.aborted) return
    if (cause instanceof ApiError && cause.status === 401) emit('sessionExpired')
    else error.value = errorMessage(cause)
  } finally {
    if (!current.signal.aborted) loading.value = false
  }
}

function visibleAgain() { if (!document.hidden) void load() }
onMounted(() => { void load(); document.addEventListener('visibilitychange', visibleAgain) })
onBeforeUnmount(() => { request?.abort(); document.removeEventListener('visibilitychange', visibleAgain) })
</script>

<template>
  <section class="panel workflow-panel knowledge-directory" aria-label="可查资料">
    <header><h2>可查资料</h2><p v-if="!loading && !error" class="muted">{{ sources.length }} 份资料 · {{ categories.length }} 个主题</p></header>
    <p v-if="loading" role="status">正在读取资料目录…</p>
    <p v-else-if="error" class="notice" role="alert">目录读取失败。{{ error }}
      <button type="button" class="secondary-button" @click="load">重新读取</button></p>
    <p v-else-if="!sources.length" role="status">当前账号暂无可查资料。</p>
    <template v-else>
      <div class="workflow-actions directory-filters">
        <label>资料主题<select v-model="topic"><option value="">全部主题</option>
          <option v-for="category in categories" :key="category">{{ category }}</option></select></label>
        <label>查找资料<input v-model="search" type="search" placeholder="输入文件名或关键词" /></label>
      </div>
      <ul v-if="rows.length" class="workflow-list">
        <li v-for="item in rows" :key="item.versionId">
          <div>
            <RouterLink :to="scopeId === 'hutb-public'
              ? { name: 'hutb-source', params: { documentId: item.fileId, versionId: item.versionId } }
              : { name: 'file', params: { fileId: item.fileId }, query: { version: item.versionId } }" target="_blank" rel="noopener">{{ item.title }}</RouterLink>
            <small>{{ item.topic }}</small>
          </div>
          <button type="button" class="secondary-button" :aria-label="'填入示例问题：' + item.question"
            @click="emit('example', item.question)">使用示例问题</button>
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
.knowledge-directory .workflow-list small { display: block; }
.knowledge-directory .workflow-list button { flex-shrink: 0; }
</style>
