<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, ApiError, errorMessage, submitJson } from '../api/workflow'
import type { FileView, Page, TrashEntry } from '../api/workflow'
import { byteCount, displayTime, memberLabel } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'
import FolderPicker from './FolderPicker.vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import PaginationControls from './PaginationControls.vue'

/**
 * 本人回收站。回收记录仅用于选择恢复位置，不能从这里预览、下载或恢复任何旧授权。
 * 提交传回原回收时刻，避免在另一窗口已经恢复并再次回收后误处理新记录。
 */
const emit = defineEmits<{ sessionExpired: [] }>()
const expired = () => emit('sessionExpired')
const { data, error, busy, read } = useWorkspaceRead<Page<TrashEntry>>(expired)
const search = ref('')
const query = ref('')
const page = ref(1)
const selected = ref<TrashEntry>()
const dialog = ref<HTMLDialogElement>()
const parent = ref<string | null>(null)
const name = ref('')
const ready = ref(false)
const saving = ref(false)
const problem = ref('')
const uncertain = ref(false)
const restored = ref<FileView>()
const heading = ref<HTMLElement>()
let active = true
async function load(n: number) {
  page.value = n
  const result = await read(async signal => {
    const url = '/trash?q=' + encodeURIComponent(query.value) + '&size=10&page='
    const first = await api<Page<TrashEntry>>(url + n, { signal })
    const last = Math.max(1, Math.ceil(first.total / first.size))
    return n > last ? api<Page<TrashEntry>>(url + last, { signal }) : first
  })
  if (result) page.value = result.page
}
function filter(clear = false) {
  if (clear) search.value = ''
  query.value = search.value.trim()
  restored.value = undefined
  void load(1)
}
async function choose(item: TrashEntry) {
  selected.value = item
  name.value = item.name
  parent.value = item.parentId
  problem.value = ''
  ready.value = uncertain.value = false
  await nextTick()
  dialog.value?.showModal()
}
function close() {
  dialog.value?.close()
  selected.value = undefined
}
async function restore() {
  const current = selected.value
  if (!current || saving.value || uncertain.value || !ready.value || !name.value.trim()) return
  saving.value = true
  problem.value = ''
  try {
    const result = await submitJson<FileView>('/trash/' + current.fileId + '/restorations', {
      name: name.value.trim(), parentId: parent.value, expectedDeletedAt: current.deletedAt,
    })
    if (!active) return
    // 恢复后只能引导到原条目。无效响应按结果未确认处理，不把其他编号或失效地址放进打开入口。
    if (!result?.name || result.id !== current.fileId || result.kind !== current.kind) throw new Error('恢复结果待核对。')
    close()
    restored.value = result
    await load(page.value)
    heading.value?.focus()
  } catch (cause) {
    if (!active) return
    if (cause instanceof ApiError && cause.status === 401) expired()
    else if (cause instanceof ApiError && cause.status < 500 && ![403,404,408].includes(cause.status)
      && !['STATE_CONFLICT', 'HTTP_ERROR'].includes(cause.code)) {
      problem.value = errorMessage(cause)
      if (cause.code === 'NAME_CONFLICT') problem.value += '。请修改名称或选择其他文件夹。'
    } else {
      uncertain.value = true
      problem.value = '无法确认该条目的当前状态，请关闭窗口并刷新回收站核对。'
    }
  } finally { saving.value = false }
}
onMounted(() => load(1))
onBeforeUnmount(() => { active = false; close() })
</script>

<template>
  <header class="page-intro">
    <h1 ref="heading" tabindex="-1">回收站</h1>
    <p>回收站保留所有版本，仍占用存储空间。恢复文件不会创建新版本。</p>
  </header>
  <section class="panel workflow-panel" aria-label="已回收条目">
    <form class="workflow-actions trash-search" role="search" @submit.prevent="filter()">
      <label>按名称查找<input v-model="search" type="search" maxlength="100" placeholder="输入文件或文件夹名称" /></label>
      <button class="secondary-button" :disabled="busy">查找</button>
      <button v-if="query" class="secondary-button" type="button" @click="filter(true)">清除筛选</button>
      <button class="icon-action" type="button" :disabled="busy" title="刷新回收站" aria-label="刷新回收站" @click="load(page)">
        <WorkspaceGlyph name="refresh" />
      </button>
    </form>
    <p v-if="restored" role="status" class="success-notice">已恢复“{{ restored.name }}”。
      <RouterLink v-if="restored.kind === 'FILE'" :to="{ name: 'file', params: { fileId: restored.id } }">打开文件</RouterLink>
      <RouterLink v-else :to="{ name: 'employee', query: { scope: 'PERSONAL', folder: restored.id } }">打开文件夹</RouterLink>
    </p>
    <p v-if="busy" role="status">正在加载回收记录…</p>
    <p v-else-if="error" class="notice" role="alert">{{ error }} <button class="secondary-button" @click="load(page)">重试</button></p>
    <template v-else-if="data">
      <ul v-if="data.items.length" class="workflow-list">
        <li v-for="item in data.items" :key="item.fileId">
          <div>
            <strong>{{ item.name }}</strong>
            <small>{{ item.kind === 'FILE' ? byteCount(item.sizeBytes) : '空文件夹' }} · 原位置 {{ item.originalPath }}</small>
            <small>{{ memberLabel(item.deletedBy) }} · {{ displayTime(item.deletedAt) }} 移入</small>
          </div>
          <button class="secondary-button" :aria-label="'恢复 ' + item.name" @click="choose(item)">恢复</button>
        </li>
      </ul>
      <p v-else>{{ query ? '没有符合条件的回收记录。' : '回收站是空的。' }}</p>
      <PaginationControls :page="data.page" :total="data.total" :size="data.size" :busy="busy" @change="load" />
    </template>
  </section>
  <dialog ref="dialog" class="item-dialog" aria-labelledby="restore-title" @cancel.prevent="!saving && close()">
    <form v-if="selected" class="workflow-panel" @submit.prevent="restore">
      <h2 id="restore-title">恢复{{ selected.kind === 'FILE' ? '文件' : '文件夹' }}</h2>
      <p>原位置为{{ selected.originalPath }}。若已不可用，请选择“我的空间”或其他文件夹。</p>
      <label>恢复后的名称<input v-model="name" required autofocus maxlength="255" :disabled="saving" /></label>
      <FolderPicker v-model="parent" :disabled="saving" @ready="ready = $event" @session-expired="expired" />
      <p v-if="selected.kind === 'FILE'">保留全部版本，当前版本不变。原授权、分享、指定申请资格和待审申请都不会恢复。</p>
      <p v-if="problem" class="notice" role="alert">{{ problem }}</p>
      <div class="workflow-actions">
        <button type="button" class="secondary-button" :disabled="saving" @click="close">取消</button>
        <button class="primary-button" :disabled="saving || !ready || !name.trim() || uncertain">确认恢复</button>
      </div>
    </form>
  </dialog>
</template>
<style scoped>
.trash-search { align-items: flex-end; }
.trash-search label { min-width: 0; flex: 1 1 220px; }
.workflow-list li > div { min-width: 0; overflow-wrap: anywhere; }
.workflow-list small { display: block; margin-top: 4px; }
</style>
