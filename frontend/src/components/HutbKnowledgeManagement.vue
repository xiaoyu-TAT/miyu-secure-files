<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, ApiError, errorMessage, updateJson } from '../api/workflow'

const emit = defineEmits<{ sessionExpired: [] }>()
type Status = 'DRAFT' | 'PUBLISHED' | 'REMOVED'
type DocumentRow = { id: string; versionId: string; revision: number; status: Status; title: string; topic: string }
type Catalog = { documents: DocumentRow[]; members: Array<{ id: string; name: string; active: boolean }> }
type Imported = { added: number; changed: number; unchanged: number }

const base = '/knowledge-bases/hutb-public/management'
const catalog = ref<Catalog>()
const topic = ref('')
const busy = ref(false)
const message = ref('')
const failure = ref('')
const topics = computed(() => [...new Set(catalog.value?.documents.map((entry) => entry.topic))].sort())
const visible = computed(() => catalog.value?.documents.filter((entry) => !topic.value || entry.topic === topic.value) ?? [])
const states: Record<Status, string> = { DRAFT: '待发布', PUBLISHED: '已发布', REMOVED: '已移出' }

async function perform(change?: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  message.value = ''
  failure.value = ''
  try {
    if (change) await change()
    catalog.value = await api<Catalog>(base)
    if (topic.value && !topics.value.includes(topic.value)) topic.value = ''
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else failure.value = errorMessage(error)
  } finally {
    busy.value = false
  }
}

async function synchronize() {
  await perform(async () => {
    // 服务端使用预配置目录。管理界面不提交文件路径，避免把普通文件入口当作语料源。
    const result = await api<Imported>(base + '/import', { method: 'POST' })
    message.value = '同步完成。新增 ' + result.added + '，换版 ' + result.changed + '，未变 ' + result.unchanged + '。'
  })
}

async function setStatus(entry: DocumentRow) {
  const published = entry.status !== 'PUBLISHED'
  await perform(async () => {
    // 提交当前看到的版本，避免旧管理页面把未审阅的更新直接发布。
    await updateJson(base + '/sources/' + entry.id + '/versions/' + entry.versionId, { published })
    message.value = published ? '当前版本已发布。' : '资料已从检索移出。'
  })
}

async function setMember(account: Catalog['members'][number]) {
  await perform(async () => {
    await updateJson(base + '/members/' + account.id, { enabled: !account.active })
    message.value = account.active ? '已撤销成员查看权。' : '已授予成员查看权。'
  })
}

onMounted(() => perform())
</script>

<template>
  <section class="panel workflow-panel" aria-label="校园知识库管理">
    <h2>资料管理</h2>
    <p class="muted">同步本机清单。新增和换版需发布，已移出的资料保留原状态。</p>
    <button type="button" class="primary-button" :disabled="busy" @click="synchronize">同步桌面语料</button>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="failure" class="notice" role="alert">{{ failure }}</p>
    <template v-if="catalog">
      <label>资料分类
        <select v-model="topic">
          <option value="">全部分类</option>
          <option v-for="item in topics" :key="item">{{ item }}</option>
        </select>
      </label>
      <ul class="workflow-list" aria-label="校园资料">
        <li v-for="entry in visible" :key="entry.id">
          <div><strong>{{ entry.title }}</strong><br><small>{{ entry.topic }} · 第 {{ entry.revision }} 版 · {{ states[entry.status] }}</small></div>
          <button class="secondary-button" type="button" :disabled="busy" @click="setStatus(entry)">
            {{ entry.status === 'PUBLISHED' ? '移出检索' : '发布此版' }}
          </button>
        </li>
      </ul>
      <p v-if="!visible.length" class="muted">当前分类暂无资料。</p>
      <h2>阅读成员</h2>
      <ul class="workflow-list" aria-label="阅读成员">
        <li v-for="account in catalog.members" :key="account.id">
          <strong>{{ account.name }}</strong>
          <button class="secondary-button" type="button" :disabled="busy" @click="setMember(account)">
            {{ account.active ? '撤销查看权' : '授予查看权' }}
          </button>
        </li>
      </ul>
    </template>
  </section>
</template>
