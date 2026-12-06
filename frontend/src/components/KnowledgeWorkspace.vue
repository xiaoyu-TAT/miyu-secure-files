<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { ApiError, askKnowledge, errorMessage, findCampusWebResults, summarizeCampusWebResults } from '../api/workflow'
import type { CampusWebAnswer, KnowledgeAnswer, KnowledgeScope } from '../api/workflow'
import HutbKnowledgeManagement from './HutbKnowledgeManagement.vue'

const props = defineProps<{ scope: KnowledgeScope }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const campus = computed(() => props.scope.id === 'hutb-public')
const question = ref('')
const questionField = ref<HTMLTextAreaElement>()
const submittedQuestion = ref('')
const response = ref<KnowledgeAnswer>()
const message = ref('')
const pending = ref(false)
const web = ref<CampusWebAnswer>()
const summary = ref<CampusWebAnswer>()
const webPhase = ref<'search' | 'summary'>()
const webCitations = computed(() => web.value?.citations.flatMap(cite => {
  const host = webSourceHost(cite.url)
  return host ? [{ ...cite, host }] : []
}) ?? [])
const summarySources = computed(() => summary.value?.citations.map(cite => cite.url) ?? [])
const webAnswer = computed(() => {
  const result = summary.value ?? web.value
  const hasVisibleSource = result?.citations.some(cite => webCitations.value.some(source => source.url === cite.url))
  return result?.status === 'ANSWERED' && hasVisibleSource ? result.answer : ''
})
const campusDate = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeZone: 'Asia/Shanghai' })
let activeRequest: AbortController | undefined

/** 页面只把普通 HTTP(S) 地址渲染为外链，并展示实际站点便于读者核对。 */
function webSourceHost(value: string): string {
  try {
    const url = new URL(value)
    return (url.protocol === 'https:' || url.protocol === 'http:') && !url.username && !url.password
      ? url.hostname : ''
  } catch {
    return ''
  }
}

function publishedDate(value: string) {
  if (!/^\d{4}-\d{2}-\d{2}T/.test(value)) return value
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : campusDate.format(date)
}

/** 保留上轮问题供读者调整，真正修改内容时再清空上一轮答复。 */
function reviseQuestion() {
  questionField.value?.focus()
  questionField.value?.select()
}

// 分开显示检索与答复模式。本机 AI 只整理资料条目，答复仍使用可核对的原句。
function answerMode(result: KnowledgeAnswer) {
  if (result.generation === 'LOCAL_MODEL') return '本机 AI 整理'
  if (result.generation === 'LOOPBACK_STUB') return '生成适配验收（本机替身）'
  if (result.generation === 'DEEPSEEK') return 'DeepSeek 生成式答复'
  if (result.generation === 'FALLBACK') return '已回退为摘取式答复'
  return '摘取式答复'
}

function resetAnswer() {
  activeRequest?.abort()
  activeRequest = undefined
  submittedQuestion.value = ''
  response.value = undefined
  web.value = undefined
  summary.value = undefined
  message.value = ''
  pending.value = false
  webPhase.value = undefined
}

watch(question, value => {
  if (submittedQuestion.value && value.trim() !== submittedQuestion.value) resetAnswer()
}, { flush: 'sync' })
watch(() => [props.scope.id, props.scope.canRead], resetAnswer, { flush: 'sync' })
// 上层按账号和知识库范围挂载工作台，切换会话或范围时不保留旧答复。
onBeforeUnmount(resetAnswer)

function handleAccessFailure(error: unknown) {
  if (!(error instanceof ApiError)) return false
  if (error.status === 401) {
    resetAnswer()
    emit('sessionExpired')
    return true
  }
  if (campus.value && (error.status === 403 || error.status === 404)) {
    resetAnswer()
    message.value = '当前无法访问此知识库。'
    return true
  }
  return false
}

async function loadWeb(current: string, controller: AbortController) {
  web.value = undefined
  summary.value = undefined
  webPhase.value = 'search'
  try {
    const found = await findCampusWebResults(current, controller.signal)
    if (activeRequest !== controller) return
    // 先呈现搜索返回的网页。即使摘要请求失败，仍保留标题、摘录和链接。
    web.value = found
    if (found.status !== 'FOUND' || !webCitations.value.length) return
    webPhase.value = 'summary'
    const result = await summarizeCampusWebResults(current, controller.signal)
    if (activeRequest === controller && result.status === 'ANSWERED') summary.value = result
  } catch (error) {
    if (activeRequest !== controller || handleAccessFailure(error)) return
    if (!web.value) web.value = { status: 'UNAVAILABLE', answer: '', citations: [] }
  } finally {
    if (activeRequest === controller) webPhase.value = undefined
  }
}

/** 知识库检索与公开网页各自显示进度。一般错误只影响出错的一边，权限异常清除整轮答复。 */
async function loadKnowledge(current: string, controller: AbortController) {
  try {
    const result = await askKnowledge(props.scope.id, current, controller.signal)
    if (activeRequest === controller) response.value = result
  } catch (error) {
    if (activeRequest !== controller || handleAccessFailure(error)) return
    message.value = errorMessage(error)
  } finally {
    if (activeRequest === controller) pending.value = false
  }
}

async function submit() {
  const current = question.value.trim()
  if (!current || activeRequest) return
  resetAnswer()
  submittedQuestion.value = current
  pending.value = true
  const controller = new AbortController()
  activeRequest = controller
  try {
    // 同一次提交在校园知识库也总是发起联网查询，避免本地查询结果阻断另一路。
    await Promise.all([loadKnowledge(current, controller), campus.value ? loadWeb(current, controller) : undefined])
  } finally {
    if (activeRequest === controller) activeRequest = undefined
  }
}
</script>

<template>
  <header class="page-intro"><h1>{{ scope.name }}</h1></header>
  <HutbKnowledgeManagement v-if="campus && scope.manage" @session-expired="emit('sessionExpired')" />
  <section v-if="scope.canRead" class="panel workflow-panel" aria-label="知识库问答">
    <p class="muted" id="search-scope">{{ campus ? '提问会查询校园资料，也会将清洗后的问题用于公开网页搜索。' : '仅在你有权查看的团队资料中查找答案。' }}</p>
    <form @submit.prevent="submit">
      <label>问题
        <textarea ref="questionField" v-model="question" :placeholder="campus ? '例如：校园网怎么连接？' : '例如：报销需要哪些材料？'"
          rows="3" maxlength="160" aria-describedby="search-scope" required />
      </label>
      <button class="primary-button" :disabled="pending || !!webPhase || !question.trim()">提问</button>
    </form>
    <div v-if="pending || message || response" class="knowledge-result">
      <h2 v-if="campus">知识库答复</h2>
      <p v-if="pending" role="status">{{ campus ? '正在查询知识库…' : '正在查找可用依据…' }}</p>
      <p v-else-if="message" class="notice" role="alert">{{ message }}</p>
      <template v-else-if="response">
        <template v-if="response.status === 'INSUFFICIENT_EVIDENCE'">
          <p role="status">{{ campus ? '知识库中暂无匹配资料。' : '当前可用资料不足，无法确认。' }}</p>
          <button v-if="!campus" type="button" class="secondary-button" @click="reviseQuestion">换个关键词再问</button>
        </template>
        <template v-else>
          <h2 v-if="!campus">答复</h2>
          <ul aria-label="答复条目"><li v-for="item in response.answer" :key="item">{{ item }}</li></ul>
          <h3 v-if="campus" id="knowledge-source-title">知识库来源</h3>
          <h2 v-else>来源</h2>
          <ul class="workflow-list" :aria-labelledby="campus ? 'knowledge-source-title' : undefined"
            :aria-label="campus ? undefined : '来源引用'">
            <li v-for="cite in response.citations" :key="cite.versionId">
              <!-- 来源在新标签页打开，保留本轮答复。新页面恢复会话后由服务端重新验证查看权限。 -->
              <RouterLink v-if="campus" :to="{ name: 'hutb-source', params: { documentId: cite.fileId, versionId: cite.versionId } }"
                target="_blank" rel="noopener">
                {{ cite.title }}
              </RouterLink>
              <RouterLink v-else :to="{ name: 'file', params: { fileId: cite.fileId } }" target="_blank" rel="noopener">
                {{ cite.title }}
              </RouterLink>
              <small v-if="cite.publishedAt">发布于 {{ publishedDate(cite.publishedAt) }}</small>
            </li>
          </ul>
          <details class="answer-method">
            <summary>答复方式</summary>
            <p class="muted">{{ response.retrieval === 'SEMANTIC' ? '本机语义检索' : '词法检索' }} · {{ answerMode(response) }}</p>
          </details>
        </template>
      </template>
    </div>
    <section v-if="webPhase || web" class="campus-web-answer" aria-labelledby="campus-web-title">
      <h2 id="campus-web-title">联网答复</h2>
      <p v-if="webPhase === 'search'" role="status">正在搜索公开网页…</p>
      <p v-else-if="web?.status === 'SKIPPED'" role="status">清洗后没有可用于联网搜索的内容。</p>
      <p v-else-if="web?.status === 'UNAVAILABLE'" role="status">暂时无法完成联网检索。</p>
      <p v-else-if="!webCitations.length" role="status">暂未找到可引用的公开网页。</p>
      <p v-else-if="webPhase === 'summary'" role="status">正在整理网页摘要…</p>
      <p v-else-if="webAnswer" class="campus-web-text" role="status">{{ webAnswer }}</p>
      <p v-else role="status">网页摘要暂时不可用，可打开下方来源查看原文。</p>
      <template v-if="webCitations.length">
        <h3 id="campus-web-source-title">联网来源</h3>
        <ul class="workflow-list campus-web-sources" aria-labelledby="campus-web-source-title">
          <li v-for="cite in webCitations" :key="cite.url">
            <a :href="cite.url" target="_blank" rel="noopener noreferrer">{{ cite.title }}</a>
            <small class="source-host">{{ cite.host }}</small>
            <small v-if="cite.publishedAt">发布于 {{ publishedDate(cite.publishedAt) }}</small>
            <small v-if="webAnswer && summarySources.includes(cite.url)">摘要依据</small>
            <p v-if="cite.snippet">{{ cite.snippet }}</p>
          </li>
        </ul>
      </template>
    </section>
  </section>
</template>

<style scoped>
.campus-web-answer { border-top: 1px solid var(--border); padding-top: 14px; }
.campus-web-answer h2, .knowledge-result h2 { margin-bottom: 8px; }
.campus-web-answer h3, .knowledge-result h3 { font-size: 14px; margin: 8px 0 4px; }
.campus-web-sources li { align-items: baseline; justify-content: flex-start; }
.campus-web-sources p { flex-basis: 100%; overflow-wrap: anywhere; }
.campus-web-sources .source-host { overflow-wrap: anywhere; }
.campus-web-text { white-space: pre-line; overflow-wrap: anywhere; }
.answer-method { margin-top: 12px; color: var(--muted); }
.answer-method summary { cursor: pointer; }
</style>
