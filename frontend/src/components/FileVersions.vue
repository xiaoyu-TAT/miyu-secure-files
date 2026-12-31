<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { api, ApiError, downloadVersion, errorMessage, isBusinessId, request, securityLevelNames } from '../api/workflow'
import type { FileVersion, FileView, SecurityLevel } from '../api/workflow'
import { below, minimumLevel, isLevel, requiredAdvice, useLevelCheck } from '../api/levelAdvice'
import type { LevelResult } from '../api/levelAdvice'
import LevelAdvice from './LevelAdvice.vue'
import { byteCount, displayTime, memberLabel } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'
import FileProtection from './FileProtection.vue'
import VersionComparison from './VersionComparison.vue'

/**
 * 明确展开后才请求历史。写入始终使用详情所显示的版本编号，遇到冲突要求刷新再选。
 * 恢复旧版会新建版本，历史下载不通过当前下载链接，文件名附加版本号便于核对。
 */
const props = defineProps<{ file: FileView; canUpload: boolean }>()
const emit = defineEmits<{
  sessionExpired: []
  reload: [message: string]
  warning: [message: string]
  invalidatePreview: []
  versionCreated: [previous: string, created: FileVersion, message: string]
}>()
const expired = () => emit('sessionExpired')
const { data: versions, busy: loading, error, read } = useWorkspaceRead<FileVersion[]>(expired)
const endpoint = '/files/' + encodeURIComponent(props.file.id) + '/versions'
const open = ref(false)
const mode = ref<FileVersion | 'upload'>()
const busy = ref(false)
const selected = ref<File>()
const { checkingFile, checkLevel, cancelCheck } = useLevelCheck(expired)
const advice = shallowRef<LevelResult>()
const currentLevel = computed(() => isLevel(props.file.securityLevel) ? props.file.securityLevel : undefined)
const nextLevel = ref<SecurityLevel>()
const raisesLevel = computed(() => below(currentLevel.value, nextLevel.value))
const levelReady = computed(() => !!currentLevel.value && !!nextLevel.value && !checkingFile.value &&
  !advice.value?.blocked && !below(nextLevel.value, currentLevel.value) && !below(nextLevel.value, minimumLevel(advice.value)))
const note = ref('')
const confirmed = ref(false)
const notice = ref('')
const uncertain = ref(false)
const receipt = ref('')
const restoreHeading = ref<HTMLElement>()
const uploadButton = ref<HTMLButtonElement>()
let restoreButton: HTMLButtonElement | undefined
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

/** 列表可能比详情先发现当前版已损坏。这时交回详情统一关闭预览、分享与下载，重新核对权限和版本。 */
async function load(retain = false) {
  const list = await read(signal => api<FileVersion[]>(endpoint, { signal }), retain)
  if (active && props.file.integrityStatus !== 'FAILED' && list?.some(item =>
    item.current && item.id === props.file.currentVersionId && item.integrityStatus === 'FAILED')) {
    emit('warning', '当前版本未通过检查，已暂停取件。请联系管理员核对原件。')
  }
  return list
}

// 详情复查和历史复查独立触发。只在历史已读取或正在读取时同步，不能为未打开的版本列表提前请求。
watch(() => props.file.integrityStatus, () => {
  if (versions.value || loading.value) void refreshProtection()
})
// 详情的版本或密级变化后不能沿用正在填写的影响确认。
watch([() => props.file.currentVersionId, currentLevel, canWrite], () => { if (mode.value) void choose() })
// 列表刷新时可用版本集合改变就清除旧差异，并中止基于旧选择的读取。新组合必须由本人重新核对。
const comparisonKey = computed(() => [props.file.id, ...comparable.value.map(item => item.id)].join('|'))
/** 复检回执只说明该任务的结果。重新读取同一文件的版本列表，以服务端现状决定能否交付和恢复。
 * 刷新时按版本编号保留组件，避免一个任务结束就丢掉其他版本仍在轮询的任务。
 */
async function refreshProtection() {
  const latest = await load(true)
  if (!active || (!latest && !error.value)) return
  const chosen = mode.value
  if (chosen && chosen !== 'upload' && !versions.value?.some(v => v.id === chosen.id && v.integrityStatus !== 'FAILED')) {
    choose()
    if (latest) notice.value = '所选版本暂时不能用于创建新版，请核对文件检查结果。'
  }
}
function toggle() {
  open.value = !open.value
  if (open.value && !versions.value) void load()
}
/** 确认区位于列表前方。键盘从旧版进入时先读清来源，取消后回到同一行。 */
async function choose(next?: FileVersion | 'upload', event?: MouseEvent) {
  const previous = mode.value
  if (event?.currentTarget instanceof HTMLButtonElement) restoreButton = event.currentTarget
  mode.value = next
  note.value = notice.value = receipt.value = ''
  selected.value = undefined
  resetLevel()
  await nextTick()
  if (!active) return
  if (next && next !== 'upload' && mode.value && mode.value !== 'upload' && mode.value.id === next.id) restoreHeading.value?.focus()
  if (!next && previous && !mode.value) {
    if (previous === 'upload') uploadButton.value?.focus()
    else restoreButton?.focus()
    restoreButton = undefined
  }
}
function pick(event: Event) {
  selected.value = (event.target as HTMLInputElement).files?.[0]
  notice.value = ''
  resetLevel()
}

function resetLevel() {
  cancelCheck()
  advice.value = undefined
  nextLevel.value = currentLevel.value
  confirmed.value = false
}

/** 换版先沿用原密级，员工主动选择才分析新原件。恢复历史版本不在浏览器读取旧正文。 */
async function analyzeContent() {
  const file = selected.value
  if (!file || busy.value || checkingFile.value || mode.value !== 'upload' || stale.value) return
  confirmed.value = false
  const result = await checkLevel(file)
  if (result && active && selected.value === file && mode.value === 'upload' && !stale.value) advice.value = result
}

function adoptLevel(level: SecurityLevel) {
  if (busy.value || below(level, currentLevel.value) || level !== advice.value?.level) return
  nextLevel.value = level
  confirmed.value = false
}
async function failed(cause: unknown, write: boolean, versionId?: string) {
  if (!active) return
  if (cause instanceof ApiError && cause.status === 401) return expired()
  if (cause instanceof ApiError && [403,404].includes(cause.status)) { emit('reload', ''); return }
  if (write && cause instanceof ApiError && cause.status === 409 && cause.code === 'LEVEL_CONFIRMATION_REQUIRED') {
    // 服务器已明确拒绝写入。原件、来源版本和说明可以保留，授权影响必须重新核对。
    // 不完整的冲突回执不能凭猜测替用户升密或自动续交。
    confirmed.value = false
    const required = requiredAdvice(cause)
    if (!required?.level || !below(nextLevel.value, required.level)) {
      uncertain.value = true
      notice.value = '未能核对新密级，请刷新文件详情后重试。'
      return
    }
    advice.value = required
    nextLevel.value = required.level
    return
  }
  // 历史取件或恢复读回时也可能首次发现原件异常。此时后端已阻断交付，刷新对应版本的复检入口。
  if (cause instanceof ApiError && cause.code === 'FILE_INTEGRITY_FAILED') {
    if (versionId === props.file.currentVersionId) {
      // 即使列表刷新也遇到故障，详情也必须清除当前正文和分享入口。
      emit('warning', errorMessage(cause))
      return
    }
    await refreshProtection()
    notice.value = errorMessage(cause)
    return
  }
  // 两种检测回执均发生在版本写入之前。保留实际原因，重试必须再次确认。
  if (write && cause instanceof ApiError && ((cause.status === 503 && cause.code === 'FILE_SCAN_UNAVAILABLE')
    || (cause.status === 422 && cause.code === 'FILE_THREAT_DETECTED'))) {
    confirmed.value = false
    notice.value = errorMessage(cause)
    return
  }
  if (write && (!(cause instanceof ApiError) || cause.status >= 500 || cause.status === 409
    || cause.status === 408 || cause.code === 'HTTP_ERROR')) {
    // 旧原件可能已被换下。先收起正文，但保留本页的核对提示，不能把普通刷新当成新版本回执。
    emit('invalidatePreview')
    uncertain.value = true
    confirmed.value = false
    notice.value = cause instanceof ApiError && cause.code === 'VERSION_CHANGED'
      ? '版本或密级已变化，请刷新详情后重新核对。' : '未能确认更新结果，请先刷新详情核对版本记录。'
    return
  }
  notice.value = errorMessage(cause)
}
async function save() {
  const target = mode.value
  // 同一版也可能在确认期间获准降级。原档位和新档位分别提交，防止把沿用误当成升密。
  const expectedSecurityLevel = currentLevel.value
  const confirmedSecurityLevel = nextLevel.value
  if (!target || !canWrite.value || stale.value || !confirmed.value || busy.value || loading.value || uncertain.value ||
      !expectedSecurityLevel || !confirmedSecurityLevel || !levelReady.value) return
  busy.value = true
  notice.value = ''
  const expectedCurrentVersionId = props.file.currentVersionId
  const previousNumber = props.file.versionNumber
  try {
    let response: Response
    if (target === 'upload') {
      if (!selected.value) return
      const body = new FormData()
      body.set('file', selected.value)
      body.set('expectedCurrentVersionId', expectedCurrentVersionId)
      body.set('expectedSecurityLevel', expectedSecurityLevel)
      body.set('confirmedSecurityLevel', confirmedSecurityLevel)
      body.set('note', note.value.trim())
      response = await request(endpoint, { method: 'POST', body })
    } else {
      response = await request(endpoint + '/' + target.id + '/restorations', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ expectedCurrentVersionId, expectedSecurityLevel, confirmedSecurityLevel, note: note.value.trim() }),
      })
    }
    // 只有文件所有者可以换版，两条路径都会在原版之后追加一条新记录。受理中、跳号或混入其他
    // 来源的回执都不能授权详情页切换版本。历史恢复返回的新编号也不能沿用被复制的旧版编号。
    if (response.status !== 201) throw new Error('请先核对版本记录。')
    const created: FileVersion = await response.json()
    if (created?.current !== true || !isBusinessId(created.id) || created.id === expectedCurrentVersionId
      || created.uploadedBy?.id !== props.file.owner.id || previousNumber === null
      || !Number.isSafeInteger(created.number) || created.number !== previousNumber + 1
      || (target === 'upload' ? created.restoreFromId != null : created.restoreFromId !== target.id || created.id === target.id)) {
      throw new Error('请先核对版本记录。')
    }
    if (active) emit('versionCreated', expectedCurrentVersionId, created, '已生成版本 ' + created.number + (raisesLevel.value
      ? '，原授权和分享已终止。需要访问的同事须重新申请。' : '，原分享已终止。'))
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
  } catch (cause) { await failed(cause, false, version.id) }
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
      <button v-if="canWrite && !mode" ref="uploadButton" class="secondary-button" :disabled="busy || uncertain || stale"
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
      <strong v-else ref="restoreHeading" tabindex="-1">将版本 {{ mode.number }} 的内容恢复为新版本</strong>
      <LevelAdvice :file="selected" :busy="!!checkingFile" :disabled="busy" :result="advice"
        :selected="nextLevel" :current="currentLevel" @analyze="analyzeContent" @cancel="cancelCheck" @adopt="adoptLevel" />
      <label v-if="currentLevel">新版密级（当前为{{ securityLevelNames[currentLevel] }}）
        <select v-model="nextLevel" :disabled="busy" @change="confirmed = false">
          <option v-for="(label, code) in securityLevelNames" :key="code" :value="code"
            :disabled="below(code, currentLevel) || below(code, minimumLevel(advice))">{{ label }}</option>
        </select>
      </label>
      <p v-else role="alert" class="notice">无法确认当前密级，请刷新详情后重试。</p>
      <label>版本说明（可选）<input v-model="note" :disabled="busy" maxlength="500" placeholder="例如，更新本月交付数量" /></label>
      <p>当前为版本 {{ file.versionNumber }}。原文件名和历史版本保留，新旧版本都占用存储空间。</p>
      <p v-if="raisesLevel && nextLevel" class="notice" role="status">
        提高至{{ securityLevelNames[nextLevel] }}后，原有文件授权将撤销。同事需要重新申请访问。
      </p>
      <p>待审申请将关闭。旧分享不能再领取，已领取的资格也会失效。<template v-if="!raisesLevel">密级不变时，原有文件授权继续有效。</template></p>
      <label class="acknowledge"><input v-model="confirmed" type="checkbox" required
        :disabled="busy || !levelReady || (mode === 'upload' && !selected)" />已核对权限和分享影响</label>
      <div class="workflow-actions">
        <button class="secondary-button" type="button" :disabled="busy" @click="choose()">取消</button>
        <button class="primary-button" :disabled="busy || loading || !levelReady || !confirmed || (mode === 'upload' && !selected)">
          {{ mode === 'upload' ? '确认上传新版本' : '确认恢复为新版本' }}</button>
      </div>
    </form>
    <div id="version-list" v-show="open">
      <p v-if="loading" role="status">正在核对历史版本…</p>
      <p v-if="error" role="alert" class="notice">{{ error }} <button class="secondary-button" @click="load()">重试读取版本</button></p>
      <!-- 收起版本时卸载核对区，清空明细并中止在途读取。 -->
      <VersionComparison v-if="open && !mode && !busy && !uncertain && !stale && comparable.length >= 2"
        :key="comparisonKey" :file-id="file.id" :versions="comparable" @session-expired="expired"
        @damaged="(cause, id) => failed(cause, false, id)" @reload="emit('warning', $event)" />
      <ul v-if="versions" class="workflow-list">
        <li v-for="item in versions" :key="item.id">
          <div class="version-info">
            <strong>版本 {{ item.number }}{{ item.current ? ' · 当前' : '' }}</strong> · {{ byteCount(item.sizeBytes) }}
            <small>保存于 <time :datetime="item.createdAt">{{ displayTime(item.createdAt) }}</time>（上海时间） · {{ memberLabel(item.uploadedBy) }}</small>
            <p v-if="item.note">{{ item.note }}</p>
            <!-- 版本编号与保存时校验值仍向原有读者开放，只有有管理权限的人能主动复查历史版。 -->
            <FileProtection :file="file" :history="item"
              :locked="loading || busy || !!mode || stale || uncertain" @changed="refreshProtection"
              @session-expired="expired" @stale="emit('reload', '')" />
          </div>
          <div v-if="item.integrityStatus !== 'FAILED'" class="workflow-actions">
            <button v-if="file.permissions.includes('DOWNLOAD')" class="secondary-button" :disabled="busy || loading"
              @click="take(item)">下载版本 {{ item.number }}</button>
            <button v-if="canWrite && !item.current" class="secondary-button" :disabled="busy || loading || !!mode || stale || uncertain"
              @click="choose(item, $event)">用版本 {{ item.number }} 创建新版</button>
          </div>
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped>
.version-heading { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.version-heading h2 { margin-right: auto; }
.version-form { border-top: 1px solid var(--border); padding-top: 16px; min-width: 0; overflow-wrap: anywhere; }
.version-form .acknowledge { display: flex; align-items: center; gap: 8px; }
.acknowledge input { width: 18px; min-height: 18px; }
.workflow-list small { display: block; margin-top: 4px; }
.workflow-list li > div { min-width: 0; overflow-wrap: anywhere; }
.version-info { flex: 1 1 20rem; }
@media (max-width: 520px) {
  .workflow-list .workflow-actions, .version-form .workflow-actions { width: 100%; }
  .workflow-actions button { flex: 1 1 auto; min-height: 44px; }
}
</style>
