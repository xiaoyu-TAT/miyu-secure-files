<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, ApiError, errorMessage } from '../api/workflow'

/** 校园知识库引用详情。公开出处与整理后的条目分开展示，便于核对适用范围和时效。 */
type OfficialSource = {
  title: string;       // 校方公开信息标题
  url: string;         // 访问原始网页的地址
  published: string;   // 原信息标注的发布时间
  applicable: string;  // 适用的时间、范围或条件
  checkedOn: string;   // 最近核验日期
  scope: string;       // 该来源能够支持的内容范围
  uncertainty: string  // 使用这条依据时需要注意的限制
}

type Detail = {
  revision: number;                     // 当前引用对应的版次
  // 该版本的整理条目及其公开依据
  document: {
    title: string;             // 资料标题
    topic: string;             // 所属专题
    facts: string[];           // 可供阅读的改写条目
    sources: OfficialSource[]  // 支撑这些条目的公开来源
  }
}

const props = defineProps<{
  documentId: string;  // 引用链接中的资料编号
  versionId: string    // 本轮答复所依据的确切版本
}>()
const emit = defineEmits<{ sessionExpired: [] }>()
const detail = ref<Detail>()
const status = ref('')
const pending = ref(true)
const request = new AbortController()

onMounted(async () => {
  try {
    // 每次打开引用都请求原版本。服务端单独核验成员、发布状态与当前版本。
    detail.value = await api<Detail>('/knowledge-bases/hutb-public/sources/' + encodeURIComponent(props.documentId)
      + '/versions/' + encodeURIComponent(props.versionId), { signal: request.signal })
  } catch (error) {
    if (request.signal.aborted) return
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else status.value = errorMessage(error)
  } finally {
    pending.value = false
  }
})
onBeforeUnmount(() => request.abort())
</script>

<template>
  <RouterLink to="/knowledge/hutb-public">返回湖南工商大学知识库</RouterLink>
  <p v-if="pending" role="status">正在核对来源权限…</p>
  <p v-else-if="status" class="notice" role="alert">{{ status }}</p>
  <template v-else-if="detail">
    <header class="page-intro">
      <h1>{{ detail.document.title }}</h1>
      <p class="muted">{{ detail.document.topic }} · 第 {{ detail.revision }} 版</p>
    </header>
    <section class="panel workflow-panel" aria-label="公开资料来源">
      <ul aria-label="改写条目"><li v-for="line in detail.document.facts" :key="line">{{ line }}</li></ul>
      <h2>校方公开来源</h2>
      <ul class="workflow-list">
        <li v-for="source in detail.document.sources" :key="source.url">
          <div>
            <a :href="source.url" rel="noreferrer">{{ source.title }}</a>
            <p class="muted">发布 {{ source.published }} · 核验 {{ source.checkedOn }}（上海）</p>
            <p>{{ source.scope }}。适用 {{ source.applicable }}。{{ source.uncertainty }}</p>
          </div>
        </li>
      </ul>
    </section>
  </template>
</template>
