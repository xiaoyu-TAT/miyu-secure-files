<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, ApiError, errorMessage } from '../api/workflow'

type OfficialSource = {
  title: string; url: string; published: string; applicable: string; checkedOn: string; scope: string; uncertainty: string
}
type Detail = { revision: number; document: { title: string; topic: string; facts: string[]; sources: OfficialSource[] } }
const props = defineProps<{ documentId: string; versionId: string }>()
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
