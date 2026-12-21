<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { api, ApiError, downloadVersion, errorMessage, submitJson } from '../api/workflow'
import type { FileVersion, FileView } from '../api/workflow'
import { byteCount, displayTime, memberLabel } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'
import VersionComparison from './VersionComparison.vue'

/**
 * 明确展开后才请求历史。写入始终使用详情所显示的版本编号，遇到冲突要求刷新再选。
 * 恢复旧版会新建版本，历史下载不通过当前下载链接，文件名附加版本号便于核对。
 */
const props = defineProps<{ file: FileView; canUpload: boolean }>()
const emit = defineEmits<{ sessionExpired: []; reload: [message: string] }>()
const expired = () => emit('sessionExpired')
const { data: versions, busy: loading, error, read } = useWorkspaceRead<FileVersion[]>(expired)
const endpoint = '/files/' + encodeURIComponent(props.file.id) + '/versions'
const open = ref(false)
const mode = ref<FileVersion | 'upload'>()
const busy = ref(false)
const selected = ref<File>()
const note = ref('')
const confirmed = ref(false)
const notice = ref('')
const uncertain = ref(false)
const receipt = ref('')
const canWrite = computed(() => props.file.permissions.includes('EDIT') && props.canUpload)
const stale = computed(() => !!versions.value && !versions.value.some(v => v.current && v.id === props.file.currentVersionId))
const extension = computed(() => props.file.name.slice(props.file.name.lastIndexOf('.')))
/** 排序副本用于默认选择最近两版。页面根据详情决定是否显示入口，最终以每次版本下载的校验为准。 */
const comparable = computed(() => {
  if (extension.value.toLowerCase() !== '.xlsx' || !props.file.permissions.includes('VIEW')
    || !props.file.permissions.includes('DOWNLOAD')) return []
  return (versions.value ?? []).filter(v => v.integrityStatus !== 'FAILED').sort((a, b) => b.number - a.number)
})
let active = true
onBeforeUnmount(() => { active = false })

function load() {
  return read(signal => api<FileVersion[]>(endpoint, { signal }))
}
function toggle() {
  open.value = !open.value
  if (open.value && !versions.value) void load()
}
function choose(next?: FileVersion | 'upload') {
  mode.value = next
  note.value = notice.value = receipt.value = ''
  selected.value = undefined
  confirmed.value = false
}
function pick(event: Event) {
  selected.value = (event.target as HTMLInputElement).files?.[0]
  confirmed.value = false
}
async function failed(cause: unknown, write: boolean) {
  if (!active) return
  if (cause instanceof ApiError && cause.status === 401) return expired()
  if (cause instanceof ApiError && [403,404].includes(cause.status)) { emit('reload', ''); return }
  // 两种检测回执均发生在版本写入之前。保留实际原因，重试必须再次确认。
  if (write && cause instanceof ApiError && ((cause.status === 503 && cause.code === 'FILE_SCAN_UNAVAILABLE')
    || (cause.status === 422 && cause.code === 'FILE_THREAT_DETECTED'))) {
    confirmed.value = false
    notice.value = errorMessage(cause)
    return
  }
  if (write && (!(cause instanceof ApiError) || cause.status >= 500 || cause.status === 409)) {
    uncertain.value = true
    confirmed.value = false
    notice.value = cause instanceof ApiError && cause.code === 'VERSION_CHANGED'
      ? '文件已换版，请刷新详情后按最新版本操作。' : '未能确认更新结果，请先刷新详情核对版本记录。'
    return
  }
  notice.value = errorMessage(cause)
}
async function save() {
  const target = mode.value
  if (!target || !canWrite.value || stale.value || !confirmed.value || busy.value || uncertain.value) return
  busy.value = true
  notice.value = ''
  const expectedCurrentVersionId = props.file.currentVersionId
  try {
    let created: FileVersion
    if (target === 'upload') {
      if (!selected.value) return
      const body = new FormData()
      body.set('file', selected.value)
      body.set('expectedCurrentVersionId', expectedCurrentVersionId)
      body.set('note', note.value.trim())
      created = await api<FileVersion>(endpoint, { method: 'POST', body })
    } else {
      created = await submitJson<FileVersion>(endpoint + '/' + target.id + '/restorations', {
        expectedCurrentVersionId, note: note.value.trim(),
      })
    }
    if (active) emit('reload', '已生成版本 ' + created.number + '，原分享已终止。')
  } catch (cause) { await failed(cause, true) }
  finally { busy.value = false }
}

async function take(version: FileVersion) {
  if (busy.value || !props.file.permissions.includes('DOWNLOAD')) return
  busy.value = true
  notice.value = receipt.value = ''
  try {
    const data = await downloadVersion(props.file.id, version.id)
    if (!active) return
    const link = document.createElement('a')
    const url = URL.createObjectURL(data)
    link.href = url
    link.download = props.file.name.slice(0, -extension.value.length) + '-v' + version.number + extension.value
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(url), 1000)
    receipt.value = '已开始下载版本 ' + version.number + '。'
  } catch (cause) { await failed(cause, false) }
  finally { busy.value = false }
}
</script>

<template>
  <section class="panel workflow-panel" aria-labelledby="versions-title">
    <div class="version-heading">
      <h2 id="versions-title">版本历史</h2>
      <button class="secondary-button" :disabled="busy" :aria-expanded="open" aria-controls="version-list" @click="toggle">
        {{ open ? '收起版本' : '查看版本' }}
      </button>
      <button v-if="canWrite && !mode" class="secondary-button" :disabled="busy || uncertain || stale"
        @click="choose('upload')">上传新版本</button>
    </div>
    <p v-if="notice" class="notice" role="alert">{{ notice }}</p>
    <p v-if="receipt" role="status" class="success-notice">{{ receipt }}</p>
    <div v-if="stale || uncertain" class="workflow-actions">
      <p v-if="stale">当前版本已变化，请先刷新核对。</p><button class="secondary-button" @click="emit('reload', '')">刷新文件详情</button>
    </div>
    <form v-if="mode && !stale && !uncertain" class="workflow-panel version-form" @submit.prevent="save">
      <label v-if="mode === 'upload'">选择新版本文件（{{ extension }}）
        <input type="file" :accept="extension" required :disabled="busy" @change="pick" />
      </label>
      <strong v-else>以版本 {{ mode.number }} 的内容创建新版本</strong>
      <label>版本说明（可选）<input v-model="note" :disabled="busy" maxlength="500" placeholder="例如，更新本月交付数量" /></label>
      <p>当前为版本 {{ file.versionNumber }}。新旧版本均计入容量，文件名不变。有效的文件授权继续适用，原分享与领取凭证终止，待审申请关闭。</p>
      <label class="acknowledge"><input v-model="confirmed" type="checkbox" required :disabled="busy" />已核对权限和分享影响</label>
      <div class="workflow-actions">
        <button class="secondary-button" type="button" :disabled="busy" @click="choose()">取消</button>
        <button class="primary-button" :disabled="busy || !confirmed || (mode === 'upload' && !selected)">
          {{ mode === 'upload' ? '确认上传新版本' : '确认恢复为新版本' }}</button>
      </div>
    </form>
    <div id="version-list" v-show="open">
      <p v-if="loading" role="status">正在核对历史版本…</p>
      <p v-if="error" role="alert" class="notice">{{ error }} <button class="secondary-button" @click="load">重试读取版本</button></p>
      <!-- 收起版本时卸载核对区，清空明细并中止在途读取。 -->
      <VersionComparison v-if="open && !mode && !busy && !uncertain && !stale && comparable.length >= 2"
        :key="file.id" :file-id="file.id" :versions="comparable" @session-expired="expired" @reload="emit('reload', $event)" />
      <ul v-if="versions" class="workflow-list">
        <li v-for="item in versions" :key="item.id">
          <div>
            <strong>版本 {{ item.number }}{{ item.current ? ' · 当前' : '' }}</strong> · {{ byteCount(item.sizeBytes) }}
            <small>{{ displayTime(item.createdAt) }} · {{ memberLabel(item.uploadedBy) }}</small>
            <p v-if="item.note">{{ item.note }}</p>
            <p v-if="item.integrityStatus === 'FAILED'" class="notice">完整性校验失败，已停止交付。</p>
            <details><summary>版本编号与摘要</summary>
              <p>{{ item.id }}</p><p>SHA-256 {{ item.sha256 }}</p>
              <p v-if="item.restoreFromId">恢复自 {{ item.restoreFromId }}</p>
            </details>
          </div>
          <div v-if="item.integrityStatus !== 'FAILED'" class="workflow-actions">
            <button v-if="file.permissions.includes('DOWNLOAD')" class="secondary-button" :disabled="busy"
              @click="take(item)">下载版本 {{ item.number }}</button>
            <button v-if="canWrite && !item.current" class="secondary-button" :disabled="busy || !!mode || stale || uncertain"
              @click="choose(item)">恢复版本 {{ item.number }}</button>
          </div>
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped>
.version-heading { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.version-heading h2 { margin-right: auto; }
.version-form { border-top: 1px solid var(--border); padding-top: 16px; }
.version-form .acknowledge { display: flex; align-items: center; gap: 8px; }
.acknowledge input { width: 18px; min-height: 18px; }
.workflow-list small { display: block; }
.workflow-list li > div { min-width: 0; overflow-wrap: anywhere; }
summary { cursor: pointer; color: var(--link); }
</style>
