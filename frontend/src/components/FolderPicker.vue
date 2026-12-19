<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api } from '../api/workflow'
import type { FileView, Page } from '../api/workflow'
import { useWorkspaceRead } from './workspaceRead'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import PaginationControls from './PaginationControls.vue'

/**
 * 按需读取目录的直接子目录。路径来自本人接口，前端禁用自己，服务端再次校验所有祖先。
 * 目标目录由明确点击选择。读取失败不会将传入的位置静默改为根目录。
 */
const props = defineProps<{ exclude?: string; disabled?: boolean }>()
const parent = defineModel<string | null>({ required: true })
const emit = defineEmits<{ sessionExpired: []; ready: [ok: boolean] }>()
const expire = () => emit('sessionExpired')
const { data, read, error, busy } = useWorkspaceRead<{ path: { id: string; name: string }[], folders: Page<FileView> }>(expire)
const folder = ref(parent.value)
const ready = computed(() => !!data.value && !busy.value)
async function open(id: string | null, page = 1) {
  if (props.disabled) return
  emit('ready', false)
  folder.value = id
  const query = new URLSearchParams({ scope: 'PERSONAL', kind: 'FOLDER', page: String(page), size: '8', sort: 'NAME_ASC' })
  if (id) query.set('parentId', id)
  const valid = await read(async signal => {
    const [path, folders] = await Promise.all([
      id ? api<{ id: string; name: string }[]>('/folders/' + encodeURIComponent(id) + '/path', { signal }) : [],
      api<Page<FileView>>('/files?' + query, { signal }),
    ])
    return { path, folders }
  })
  if (valid) {
    parent.value = id
    emit('ready', true)
  }
}
onMounted(() => open(folder.value))
</script>

<template>
  <div class="destination">
    <div class="trail" aria-label="目标目录">
      <span>目标位置</span>
      <button type="button" :disabled="disabled" @click="open(null)">我的空间</button>
      <template v-for="item in data?.path" :key="item.id">
        <WorkspaceGlyph name="chevron-right" /><button type="button" :disabled="disabled" @click="open(item.id)">{{ item.name }}</button>
      </template>
    </div>
    <p v-if="busy" role="status">正在查找文件夹…</p>
    <p v-if="error" role="alert" class="notice">目标目录不可用。{{ error }}
      <button type="button" class="secondary-button" @click="open(folder)">重试</button></p>
    <template v-if="ready && data">
      <div v-if="data.folders.items.length" class="folders">
        <button v-for="item in data.folders.items" :key="item.id" type="button" :disabled="disabled || item.id === exclude"
          @click="open(item.id)"><WorkspaceGlyph name="FILES" />{{ item.name }}<WorkspaceGlyph name="chevron-right" /></button>
      </div>
      <small v-else>此位置没有下级文件夹。</small>
      <PaginationControls v-if="data.folders.total > data.folders.size" :page="data.folders.page" :size="data.folders.size"
        :total="data.folders.total" :busy="disabled" @change="open(folder, $event)" />
    </template>
  </div>
</template>

<style scoped>
.destination { min-width: 0; padding: 10px 12px; border: 1px solid var(--border); border-radius: 9px; }
.trail { display: flex; flex-wrap: wrap; align-items: center; gap: 2px; color: var(--muted); font-size: .84rem; margin-bottom: 4px; }
.trail button, .folders button { color: var(--link); background: none; border: 0; padding: 6px; min-height: 34px; cursor: pointer; overflow-wrap: anywhere; }
.folders button { display: flex; align-items: center; gap: 10px; width: 100%; text-align: left; color: var(--text); border-radius: 6px; min-height: 38px; }
.folders button:not(:disabled):hover, .trail button:hover { background: var(--raised); }
.folders button:disabled { opacity: .55; cursor: default; }
.folders svg:last-child { margin-left: auto; }
.folders { max-height: min(26vh, 220px); overflow: auto; }
</style>
