<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { ApiError, askKnowledge, errorMessage } from '../api/workflow'
import type { KnowledgeAnswer, KnowledgeScope } from '../api/workflow'
import HutbKnowledgeManagement from './HutbKnowledgeManagement.vue'

const props = defineProps<{ scope: KnowledgeScope }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const campus = computed(() => props.scope.id === 'hutb-public')
const question = ref('')
const response = ref<KnowledgeAnswer>()
const message = ref('')
const pending = ref(false)
let activeRequest: AbortController | undefined

// 分开显示实际检索与答复模式。回环替身和本地摘取不能显示成远程模型已生成。
function answerMode(result: KnowledgeAnswer) {
  if (result.generation === 'LOOPBACK_STUB') return '生成适配验收（本机替身）'
  if (result.generation === 'DEEPSEEK') return 'DeepSeek 生成式答复'
  if (result.generation === 'FALLBACK') return '已回退为摘取式答复'
  return '摘取式答复'
}

onBeforeUnmount(() => {
  // 切换范围或账号会卸载当前工作台。终止旧请求，答复也不写入浏览器持久存储。
  activeRequest?.abort()
  activeRequest = undefined
})

async function submit() {
  const current = question.value.trim()
  if (!current || pending.value) return
  response.value = undefined
  message.value = ''
  pending.value = true
  const controller = new AbortController()
  activeRequest = controller
  try {
    const result = await askKnowledge(props.scope.id, current, controller.signal)
    if (activeRequest === controller) response.value = result
  } catch (error) {
    if (activeRequest !== controller) return
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else message.value = errorMessage(error)
  } finally {
    if (activeRequest === controller) {
      activeRequest = undefined
      pending.value = false
    }
  }
}
</script>

<template>
  <header class="page-intro"><h1>{{ scope.name }}</h1></header>
  <HutbKnowledgeManagement v-if="campus && scope.manage" @session-expired="emit('sessionExpired')" />
  <section v-if="scope.canRead" class="panel workflow-panel" aria-label="知识库问答">
    <p class="muted">{{ campus ? '摘自已发布的校方公开资料。办理时以校方最新正文为准。' : '仅检索当前有查看权限的合成资料。' }}</p>
    <form @submit.prevent="submit">
      <label>问题
        <textarea v-model="question" :placeholder="campus ? '例如：在读证明在哪里打印？' : '例如：报销需要哪些材料？'"
          rows="3" maxlength="160" required />
      </label>
      <button class="primary-button" :disabled="pending || !question.trim()">提问</button>
    </form>
    <p v-if="pending" role="status">正在查找可用依据…</p>
    <p v-else-if="message" class="notice" role="alert">{{ message }}</p>
    <p v-else-if="response?.status === 'INSUFFICIENT_EVIDENCE'" role="status">当前可用资料不足，无法确认。</p>
    <div v-else-if="response?.status === 'ANSWERED'">
      <h2>答复</h2>
      <p class="muted">{{ response.retrieval === 'SEMANTIC' ? '本机语义检索' : '词法检索' }} · {{ answerMode(response) }}</p>
      <ul aria-label="答复条目"><li v-for="item in response.answer" :key="item">{{ item }}</li></ul>
      <h2>来源</h2>
      <ul class="workflow-list" aria-label="来源引用">
        <li v-for="cite in response.citations" :key="cite.versionId">
          <!-- 校园资料用独立版本入口，原报销资料保留文件入口。两个入口均重新验证权限。 -->
          <RouterLink v-if="campus" :to="{ name: 'hutb-source', params: { documentId: cite.fileId, versionId: cite.versionId } }">
            {{ cite.title }}
          </RouterLink>
          <RouterLink v-else :to="{ name: 'file', params: { fileId: cite.fileId } }">{{ cite.title }}</RouterLink>
        </li>
      </ul>
    </div>
  </section>
</template>
