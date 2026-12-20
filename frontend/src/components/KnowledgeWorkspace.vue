<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { ApiError, askKnowledge, errorMessage, findCampusWebResults, summarizeCampusWebResults } from '../api/workflow'
import type { CampusWebAnswer, KnowledgeAnswer, KnowledgeScope } from '../api/workflow'
import HutbKnowledgeManagement from './HutbKnowledgeManagement.vue'
import KnowledgeDirectory from './KnowledgeDirectory.vue'

/** 湖南工商大学知识库。成员可以提问、核对公开来源，管理员可在同一页面维护资料及成员。 */
const props = defineProps<{
  scope: KnowledgeScope  // 服务端确认的当前范围，包含知识库编号、阅读资格和维护资格
}>()
const emit = defineEmits<{ sessionExpired: [] }>()
// 只具备管理资格时直接展示管理工具，不加载问答和目录。只有阅读资格时忽略管理参数。
const route = useRoute()
const management = computed(() => props.scope.manage && (!props.scope.canRead || route.query.view === 'manage'))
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
// 摘要至少有一条引用能与当前可见来源匹配时才展示正文，让用户可以回到实际网页核对。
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

/** 带时刻的发布时间按上海日期显示。只有年份、日期或其他非标准说明时保留原文。 */
function publishedDate(value: string) {
  if (!/^\d{4}-\d{2}-\d{2}T/.test(value)) return value
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : campusDate.format(date)
}

/** 先让读者复核或编辑示例，点击提问时才按当前知识库的规则进行检索。 */
async function useExample(value: string) {
  question.value = value
  await nextTick()
  questionField.value?.focus()
}

// 分开显示检索与答复模式。本机 AI 只整理资料条目，答复仍使用可核对的原句。
function answerMode(result: KnowledgeAnswer) {
  if (result.generation === 'LOCAL_MODEL') return '本机 AI 整理'
  if (result.generation === 'FALLBACK') return '已回退为摘取式答复'
  return '摘取式答复'
}

/** 同时中止资料检索和校园网页请求，清除展示内容与进度，避免旧答复留在新问题下方。 */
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
// 从引用标签页切回会重新获取权限。仅在阅读资格变化或切换账号时清空，保留同一成员的当轮问题。
watch(() => props.scope.canRead, resetAnswer, { flush: 'sync' })
onBeforeUnmount(resetAnswer)

/** 登录失效通知上层。资料库拒绝访问或已不可用时清除本轮结果，返回值指示错误是否已处理。 */
function handleAccessFailure(error: unknown) {
  if (!(error instanceof ApiError)) return false
  if (error.status === 401) {
    resetAnswer()
    emit('sessionExpired')
    return true
  }
  if (error.status === 403 || error.status === 404) {
    resetAnswer()
    message.value = '当前无法访问此知识库。'
    return true
  }
  return false
}

/** 先检索公开网页，拿到可展示的来源再请求摘要。独立核对两次回执是否属于当前问题。 */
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
    const result = await askKnowledge(current, controller.signal)
    if (activeRequest === controller) response.value = result
  } catch (error) {
    if (activeRequest !== controller || handleAccessFailure(error)) return
    message.value = errorMessage(error)
  } finally {
    if (activeRequest === controller) pending.value = false
  }
}

/** 对同一问题只发起一轮查询，共用取消信号。校园查询要等两路任务结束后才解除当前提交标记。 */
async function submit() {
  const current = question.value.trim()
  if (!current || activeRequest) return
  resetAnswer()
  submittedQuestion.value = current
  pending.value = true
  const controller = new AbortController()
  activeRequest = controller
  try {
    // 同一次提交并行查询本地资料和公开网页，避免本地查询结果阻断另一路。
    await Promise.all([loadKnowledge(current, controller), loadWeb(current, controller)])
  } finally {
    if (activeRequest === controller) activeRequest = undefined
  }
}
</script>

<template>
  <header class="page-intro knowledge-heading">
    <h1>{{ scope.name }}</h1>
    <RouterLink v-if="scope.manage && scope.canRead" class="secondary-button"
      :to="{ path: route.path, query: management ? {} : { view: 'manage' } }">{{ management ? '返回问答' : '管理资料与成员' }}</RouterLink>
  </header>
  <HutbKnowledgeManagement v-if="management" @session-expired="emit('sessionExpired')" />
  <section v-show="!management" v-if="scope.canRead" class="panel workflow-panel" aria-label="知识库问答">
    <h2>资料问答</h2>
    <!-- 输入前说明数据去向，用同一个描述关联问题框。清洗仅覆盖可识别的模式，不能承诺匿名。 -->
    <p class="muted" id="search-scope">
      提问时，密屿会查询校园资料，并自动将清洗后的搜索词发送给 DeepSeek 搜索公开网页。知识库原文和账号资料留在本机。
      <strong>清洗可能有遗漏，请勿输入个人信息、内部资料或密码等凭据。</strong>
    </p>
    <form @submit.prevent="submit">
      <label>问题
        <textarea ref="questionField" v-model="question" placeholder="例如：校园网怎么连接？"
          rows="3" maxlength="160" aria-describedby="search-scope" required />
      </label>
      <button class="primary-button" :disabled="pending || !!webPhase || !question.trim()">提问</button>
    </form>
    <!-- 本地答复和外部网页返回的标题、摘录与摘要均按纯文本展示，保留原文中的标记和特殊字符。 -->
    <div v-if="pending || message || response" class="knowledge-result">
      <h2>知识库答复</h2>
      <p v-if="pending" role="status">正在查询知识库…</p>
      <p v-else-if="message" class="notice" role="alert">{{ message }}</p>
      <template v-else-if="response">
        <p v-if="response.status === 'INSUFFICIENT_EVIDENCE'" role="status">知识库中暂无匹配资料。</p>
        <template v-else>
          <ul aria-label="答复条目"><li v-for="item in response.answer" :key="item">{{ item }}</li></ul>
          <h3 id="knowledge-source-title">知识库来源</h3>
          <ul class="workflow-list" aria-labelledby="knowledge-source-title">
            <li v-for="cite in response.citations" :key="cite.versionId">
              <!-- 来源在新标签页打开，保留本轮答复。新页面恢复会话后由服务端重新验证查看权限。 -->
              <RouterLink :to="{ name: 'hutb-source', params: { documentId: cite.fileId, versionId: cite.versionId } }"
                target="_blank" rel="noopener">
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
  <p v-if="!management && !scope.canRead" class="notice">暂无阅读权限，请联系平台管理员核对成员资格。</p>
  <KnowledgeDirectory v-if="!management && scope.canRead"
    :draft="question" @example="useExample" @session-expired="emit('sessionExpired')" />
</template>

<style scoped>
.knowledge-heading { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; }
#search-scope strong { display: block; color: var(--text); font-weight: 600; }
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
