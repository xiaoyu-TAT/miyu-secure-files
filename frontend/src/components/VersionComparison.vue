<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ApiError, downloadVersion, type FileVersion } from '../api/workflow'
import { useWorkspaceRead } from './workspaceRead'
import type { Comparison } from './xlsxComparison'

/**
 * 文件详情只向本组件传入同一文件可供选择的版本，按版本号从新到旧排列。
 * 每次主动核对都重新下载两版。结果仅供此视图使用，切换选择和卸载时取消原请求。
 */
const props = defineProps<{ fileId: string; versions: FileVersion[] }>()
const emit = defineEmits<{ sessionExpired: []; reload: [message: string]; damaged: [cause: ApiError, id: string] }>()
const beforeId = ref(props.versions[1].id)
const afterId = ref(props.versions[0].id)
const { data, busy, error, clear, read } = useWorkspaceRead<Comparison>(() => emit('sessionExpired'))
const page = ref(1)
const size = 10
const pages = computed(() => Math.ceil((data.value?.differences.length ?? 0) / size))
const visible = computed(() => data.value?.differences.slice((page.value - 1) * size, page.value * size))
watch([beforeId, afterId], clear)

/** 第一次失权即停止。第二次拒绝时不解析第一版，也不回显上一次核对的结果。 */
function compare() {
  const before = props.versions.find(v => v.id === beforeId.value)
  const after = props.versions.find(v => v.id === afterId.value)
  if (busy.value || !before || !after || before.id === after.id) return
  page.value = 1
  void read(async signal => {
    const { compareWorkbooks, maxWorkbookBytes } = await import('./xlsxComparison')
    if (before.sizeBytes > maxWorkbookBytes || after.sizeBytes > maxWorkbookBytes) {
      throw new Error('核对时每版文件不能超过 2 MiB。')
    }
    let reading = before.id
    try {
      signal.throwIfAborted()
      const first = await downloadVersion(props.fileId, before.id, signal)
      signal.throwIfAborted()
      reading = after.id
      const second = await downloadVersion(props.fileId, after.id, signal)
      signal.throwIfAborted()
      return await compareWorkbooks(first, second, signal)
    } catch (cause) {
      // 交付时首次发现损坏，按本次正在读取的版本同步详情或历史列表，不把另一版一起隔离。
      if (!signal.aborted && cause instanceof ApiError && cause.code === 'FILE_INTEGRITY_FAILED') {
        emit('damaged', cause, reading)
      }
      // 失权时刷新文件详情，避免页面继续提供已经失效的版本操作。
      if (!signal.aborted && cause instanceof ApiError && [403, 404].includes(cause.status)) {
        emit('reload', '版本或权限已变化，本次核对已停止。')
      }
      throw cause
    }
  })
}
</script>

<template>
  <section class="comparison" aria-labelledby="comparison-title">
    <h3 id="comparison-title">核对两版表格</h3>
    <p>按“业务编号”逐行核对单元格的值，忽略显示格式。两版首行列名须相同，行列顺序可不同。</p>
    <form class="inline-form" @submit.prevent="compare">
      <label>基准版本
        <select v-model="beforeId">
          <option v-for="version in versions" :key="version.id" :value="version.id">版本 {{ version.number }}</option>
        </select>
      </label>
      <label>对照版本
        <select v-model="afterId">
          <option v-for="version in versions" :key="version.id" :value="version.id">版本 {{ version.number }}</option>
        </select>
      </label>
      <button class="primary-button" :disabled="busy || beforeId === afterId">{{ busy ? '正在核对…' : '开始核对' }}</button>
      <button v-if="busy || data || error" type="button" class="secondary-button" @click="clear">
        {{ busy ? '取消核对' : '清除结果' }}
      </button>
    </form>
    <p v-if="beforeId === afterId">请选择两个不同版本。</p>
    <p v-else>核对时会分别检查两版的下载权限，记录下载，再在本机比对。每版限 2 MiB、单张工作表、2,000 行数据和 64 列。</p>
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <template v-if="data">
      <p role="status" class="summary">
        新增 {{ data.added }} · 删除 {{ data.removed }} · 改动 {{ data.modified }} · 未变 {{ data.same }}
      </p>
      <ul v-if="data.differences.length" aria-label="表格差异" class="changes">
        <li v-for="row in visible" :key="row.id">
          <strong>{{ row.kind }} · {{ row.id }}</strong>
          <div v-for="field in row.changes" :key="field.column" class="field">
            <span>{{ field.column }}</span>
            <span>原值 <bdi>{{ field.before || '（空）' }}</bdi></span>
            <span>新值 <bdi>{{ field.after || '（空）' }}</bdi></span>
          </div>
        </li>
      </ul>
      <p v-else>两版记录一致。</p>
      <div v-if="pages > 1" class="workflow-actions" aria-label="差异分页">
        <button class="secondary-button" :disabled="page === 1" @click="page--">上一页</button>
        <span>第 {{ page }} / {{ pages }} 页</span>
        <button class="secondary-button" :disabled="page === pages" @click="page++">下一页</button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.comparison { display: grid; gap: 10px; border-block: 1px solid var(--border); padding: 16px 0; margin-bottom: 14px; }
.comparison h3 { font-size: .96rem; margin: 0; }
.comparison p { font-size: .84rem; }
.comparison .summary { color: var(--text); font-weight: 600; }
.changes { list-style: none; margin: 0; padding: 0; overflow-wrap: anywhere; }
.changes li { padding: 10px 0; border-top: 1px solid var(--border); }
.field { display: grid; grid-template-columns: 1fr 2fr 2fr; gap: 6px; color: var(--muted); padding-top: 6px; }
.field bdi { color: var(--text); white-space: pre-wrap; }
@media (max-width: 640px) {
  .field { grid-template-columns: minmax(0, 1fr); }
  .inline-form { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .inline-form label { min-width: 0; }
  .inline-form button { min-height: 44px; }
}
@media (max-width: 360px) {
  .inline-form { grid-template-columns: minmax(0, 1fr); }
}
</style>
