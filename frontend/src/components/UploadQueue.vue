<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import LevelAdvice from './LevelAdvice.vue'
import { below, minimumLevel, requiredAdvice, unsupported, useLevelCheck } from '../api/levelAdvice'
import type { LevelResult } from '../api/levelAdvice'
import { api, ApiError, errorMessage, securityLevelNames, uploadFile, uploadLookupTerm, uploadUnconfirmed } from '../api/workflow'
import type { Capabilities, FileView, Page, SecurityLevel, User } from '../api/workflow'
import { byteCount, displayTime, memberLabel } from './workflowLabels'

/**
 * 多选后只在当前组件保存本次文件。每次发送一份，逐件记录回执。用户可停在两件之间，
 * 不把取消等待解释为“服务端已取消”。离开页面后的在途结果不能影响另一位用户。
 */
const props = defineProps<{
  files: File[]
  parentId: string | null
  samePlace: boolean
  visible: boolean
  limits?: Capabilities
  designate: boolean
  applicant?: User
}>()
const emit = defineEmits<{
  sending: [busy: boolean]
  settled: []
  clear: []
  sessionExpired: []
}>()
const labels = { ready: '待上传', sending: '上传中', saved: '已上传', failed: '上传失败', unknown: '待核对' }
interface Row {
  key: number
  file: File
  name: string
  level: SecurityLevel | ''
  advice?: LevelResult  // 只属于本行原件。合成场景的编号不会传给多选队列。
  status: keyof typeof labels
  message?: string
  id?: string
  recipient?: string
  candidate?: FileView
  conflict?: string      // 记录服务端拒绝的原名称，避免将旧冲突提示套到新名称上
}
const rows = ref<Row[]>(props.files.map((file, key) => ({ file, key, name: file.name, level: '', status: 'ready' })))
const confirmed = ref(false)
const busy = ref(false)
const checking = ref<number>()
const stop = ref(false)
const discard = ref(false)
const notice = ref('')
const { checkingFile, checkLevel, cancelCheck } = useLevelCheck(() => emit('sessionExpired'))
const analyzing = ref(false)
const locked = computed(() => busy.value || checking.value != null || discard.value || analyzing.value)
const saved = computed(() => rows.value.filter(row => row.status === 'saved').length)
const unknown = computed(() => rows.value.filter(row => row.status === 'unknown').length)
const failed = computed(() => rows.value.filter(row => row.status === 'failed').length)
const waiting = computed(() => rows.value.filter(row => row.status === 'ready'))
const available = computed(() => waiting.value.filter(row => !issue(row) && !row.advice?.blocked))
const unchecked = computed(() => available.value.filter(row => !row.advice && !unsupported(row.file)))
const suggested = computed(() => available.value.filter(row => below(row.level, row.advice?.level)))
const size = computed(() => available.value.reduce((sum, row) => sum + row.file.size, 0))
const target = computed(() => props.designate ? props.applicant : undefined)
const allowed = computed(() => !locked.value && props.visible && props.samePlace && !!props.limits &&
  (!props.designate || !!target.value) && confirmed.value)
let active = true
let pending: AbortController | undefined
onBeforeUnmount(() => { active = false; pending?.abort() })
watch([() => props.designate, () => target.value?.id, () => target.value?.memberCode], resetConfirmation)
watch([() => props.visible, () => props.samePlace], ([visible, same]) => {
  if (!visible || !same) {
    cancelCheck()
    stop.value = true
    resetConfirmation()
  }
})

/** 预检只排除当前可以确定的问题。实际内容格式、重名、权限和剩余配额由服务端复核。 */
function issue(row: Row) {
  if (row.status !== 'ready' && row.status !== 'failed') return ''
  if (!row.file.size) return '空文件，请移除后重新选择。'
  if (props.limits && row.file.size > props.limits.maxUploadBytes) return '超过单个文件上限。'
  if (!row.name.trim() || row.name.trim() !== row.name || row.name.length > 255 || /[\\/\u0000-\u001f\u007f]/.test(row.name)) {
    return '请检查文件名、首尾空格和长度。'
  }
  const suffix = (name: string) => name.includes('.') ? name.slice(name.lastIndexOf('.') + 1).toLowerCase() : ''
  if (suffix(row.file.name) !== suffix(row.name)) return '请保留原文件扩展名。'
  if (props.limits && !props.limits.allowedExtensions.includes(suffix(row.name))) return '此文件类型不支持上传。'
  return ''
}

function resetConfirmation() {
  confirmed.value = false
  notice.value = ''
}

/** 限定为本次仍可编辑、仍在原目录的原件。按顺序检查，取消、失权或检测故障后不再发送下一件。 */
async function analyze(only?: Row) {
  if (locked.value || !props.visible || !props.samePlace || !props.limits) return
  const selected = only ? [only] : unchecked.value
  resetConfirmation()
  analyzing.value = true
  try {
    for (const row of selected) {
      if (!active || !props.visible || !props.samePlace || issue(row) || !['ready','failed'].includes(row.status)) break
      const result = await checkLevel(row.file)
      if (!active || !result || !props.visible || !props.samePlace) break
      row.advice = result
      if (result.blocked) break
    }
  } finally {
    if (active) analyzing.value = false
  }
}

function adopt(row: Row, level: SecurityLevel) {
  if (locked.value || !props.samePlace || row.advice?.level !== level || !below(row.level, level)) return
  row.level = level
  resetConfirmation()
}

/** 一次填入只补空项和偏低项。已单独确认的更严选项不会因清单操作而下降。 */
function adoptAll() {
  for (const row of suggested.value) if (row.advice?.level) adopt(row, row.advice.level)
}

function needsReview(row: Row) {
  return !row.level || row.advice?.blocked || below(row.level, minimumLevel(row.advice))
}

/** 只批量填入待上传项，保留已提交、待核对和失败项各自的原密级。 */
function setLevels(event: Event) {
  const field = event.target as HTMLSelectElement
  if (!locked.value && Object.hasOwn(securityLevelNames, field.value)) {
    resetConfirmation()
    const level = field.value as SecurityLevel
    let kept = 0
    for (const row of available.value) {
      if (below(level, row.level || undefined) || below(level, minimumLevel(row.advice))) kept++
      else row.level = level
    }
    if (kept) notice.value = kept + ' 份文件已有更高密级或建议，未统一改动。请逐件核对。'
  }
  field.value = ''
}
function remove(row: Row) {
  if (locked.value || !['ready','failed'].includes(row.status)) return
  rows.value = rows.value.filter(current => current.key !== row.key)
  resetConfirmation()
  if (!rows.value.length) emit('clear')
}

/** 发出请求前冻结本轮对象和密级。重试只接受一项明确失败的记录，永远不含成功和不明条目。 */
async function submit(retry?: Row) {
  if (!allowed.value) return
  if (retry && (retry.status !== 'failed' || issue(retry))) return
  const selected = retry ? [retry] : available.value
  if (!selected.length || selected.some(needsReview)) return
  const recipient = target.value
  stop.value = false
  busy.value = true
  emit('sending', true)
  resetConfirmation()
  try {
    for (const row of selected) {
      if (!active || !props.visible || !props.samePlace || stop.value || !row.level) break
      row.status = 'sending'
      row.recipient = recipient ? memberLabel(recipient) : ''
      row.message = ''
      pending = new AbortController()
      // 超时只终止浏览器的等待，已收到文件的服务端仍可能完成入库。
      const controller = pending
      const timer = window.setTimeout(() => controller.abort(), 120_000)
      try {
        const result = await uploadFile({ file: row.file, name: row.name, securityLevel: row.level,
          parentId: props.parentId, applicantId: recipient?.id, signal: controller.signal })
        if (!active) return
        row.id = result.id
        row.status = 'saved'
      } catch (error) {
        if (!active) return
        if (error instanceof ApiError && error.status === 401) {
          emit('sessionExpired')
          return
        }
        if (uploadUnconfirmed(error)) {
          row.status = 'unknown'
          row.message = '暂时无法确认是否已上传。请先核对原目录，系统不会重复上传。'
          stop.value = true
        } else {
          row.status = 'failed'
          row.message = errorMessage(error)
          // 检测服务、认证、权限或容量等全局条件不满足时，先停下。文件类型与同名冲突只影响当前项。
          if (error instanceof ApiError) {
            if (error.status === 422 && error.code === 'CLASSIFICATION_REVIEW_REQUIRED') {
              // 仅本行退回，保留其他行的独立回执。不能改用较严密级自动重传。
              row.advice = requiredAdvice(error)
              row.message = row.advice ? '' : '所选密级过低，文件未保存。请重新检查后选择更高密级。'
            }
            row.conflict = error.code === 'NAME_CONFLICT' ? row.name : undefined
            if ([403, 404, 429].includes(error.status) || ['QUOTA_EXCEEDED', 'POLICY_BLOCKED', 'FILE_SCAN_UNAVAILABLE'].includes(error.code)) stop.value = true
          }
        }
      } finally {
        window.clearTimeout(timer)
        pending = undefined
      }
    }
  } finally {
    if (active) {
      busy.value = false
      emit('sending', false)
      if (stop.value && waiting.value.length) notice.value = '已暂停。核对后可继续其余待上传文件。'
      emit('settled')
    }
  }
}

/** 核对不是写入重试。即使同名、同大小，旧文件也可能是另一份原件，不把候选自动标成成功。 */
async function inspect(row: Row) {
  if (locked.value || row.status !== 'unknown') return
  checking.value = row.key
  row.candidate = undefined
  row.message = ''
  // 查询前缀可以相同，下方必须另外比对原始全名和原目录。候选只供打开核对，不能自动记为成功。
  const params = new URLSearchParams({ scope: 'PERSONAL', kind: 'FILE', q: uploadLookupTerm(row.name), page: '1', size: '50' })
  if (props.parentId) params.set('parentId', props.parentId)
  const controller = pending = new AbortController()
  const timer = window.setTimeout(() => controller.abort(), 15_000)
  try {
    const list = await api<Page<FileView>>('/files?' + params, { signal: controller.signal })
    if (!active) return
    row.candidate = list.items.find(file => file.name === row.name && file.parentId === props.parentId)
    row.message = row.candidate ? '原目录有同名文件，请打开核对内容。'
      : list.total > list.items.length ? '匹配项较多，请在原目录核对完整文件名。'
      : '还没有找到同名文件，上传可能仍在进行。请稍后再次核对。'
  } catch (error) {
    if (!active) return
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else row.message = '核对失败，请重试。没有重新提交文件。'
  } finally {
    window.clearTimeout(timer)
    pending = undefined
    checking.value = undefined
  }
}
</script>

<template>
  <section class="upload-queue" aria-labelledby="queue-title">
    <div class="queue-head">
      <h3 id="queue-title">上传清单</h3>
      <p role="status" aria-live="polite">{{ rows.length }} 份 · 已上传 {{ saved }} 份
        <template v-if="failed"> · 失败 {{ failed }} 份</template><template v-if="unknown"> · 待核对 {{ unknown }} 份</template>
      </p>
    </div>
    <p v-if="!samePlace" class="notice" role="alert">已切换目录。请回原目录继续，或清空本次选择。</p>
    <p v-if="notice" class="muted" role="status">{{ notice }}</p>
    <div v-if="!busy && samePlace && (unchecked.length || suggested.length || analyzing)" class="queue-actions">
      <button v-if="unchecked.length" type="button" class="primary-button"
        :disabled="locked || !limits" @click="analyze()">检查 {{ unchecked.length }} 份 TXT</button>
      <button v-if="suggested.length" type="button" class="secondary-button"
        :disabled="locked" @click="adoptAll">选用 {{ suggested.length }} 项建议</button>
      <small v-if="unchecked.length">检查会逐份发送到本机服务器，确认上传后才保存。也可手动选级。</small>
    </div>
    <div v-if="waiting.length && !busy" class="queue-head">
      <label>统一填入密级
        <select :disabled="locked || !available.length" @change="setLevels">
          <option value="">按文件分别设置</option>
          <option v-for="(label, code) in securityLevelNames" :key="code" :value="code">{{ label }}</option>
        </select>
      </label>
      <small>本次可上传 {{ available.length }} 份 · {{ byteCount(size) }}<template v-if="waiting.length > available.length"> · 将跳过 {{ waiting.length - available.length }} 份</template></small>
    </div>
    <p v-if="!busy && limits?.remainingBytes != null && size > limits.remainingBytes" role="alert" class="notice">
      待上传文件总大小超过剩余容量。可先移除部分文件，已上传的文件会保留。
    </p>
    <ul class="queue-list">
      <li v-for="row in rows" :key="row.key" :data-state="row.status">
        <div class="queue-file">
          <strong>{{ row.conflict && row.status === 'failed' ? row.file.name : row.name }}</strong>
          <small>{{ byteCount(row.file.size) }} · {{ issue(row) || row.advice?.blocked ? '暂不可上传' : labels[row.status] }}
            <template v-if="row.recipient"> · 申请人 {{ row.recipient }}</template>
            <template v-if="row.id && row.recipient && row.status === 'saved'"> · 交接号 {{ row.id.slice(-8) }}</template>
          </small>
          <label v-if="row.conflict && row.status === 'failed'">更改文件名
            <input v-model="row.name" type="text" maxlength="255" :disabled="locked" @input="resetConfirmation" />
          </label>
          <p v-if="issue(row)" class="row-message">{{ issue(row) }}</p>
          <p v-else-if="row.conflict && row.status === 'failed' && row.name !== row.conflict" class="muted">原名称“{{ row.conflict }}”已被占用。确认后可用新名称重试。</p>
          <p v-else-if="row.message" class="row-message">{{ row.message }}</p>
          <LevelAdvice v-if="!issue(row) && samePlace && (row.status === 'ready' || row.status === 'failed')"
            compact :file="row.file" :result="row.advice" :selected="row.level"
            :disabled="locked || !limits" :busy="checkingFile === row.file"
            @analyze="analyze(row)" @cancel="cancelCheck" @adopt="adopt(row, $event)" />
          <small v-if="row.candidate">同名文件 · {{ byteCount(row.candidate.sizeBytes) }} · {{ displayTime(row.candidate.updatedAt) }} 更新</small>
        </div>
        <div class="queue-actions">
          <template v-if="row.status === 'ready' || row.status === 'failed'">
            <select v-model="row.level" :aria-label="'密级，' + row.name" :disabled="locked || !!issue(row)" @change="resetConfirmation">
              <option value="">选择密级</option>
              <option v-for="(label, code) in securityLevelNames" :key="code" :value="code" :disabled="below(code, minimumLevel(row.advice))">{{ label }}</option>
            </select>
            <button v-if="row.status === 'failed'" type="button" class="secondary-button" :aria-label="'重试，' + row.name"
              :disabled="!allowed || needsReview(row) || !!issue(row) || row.name === row.conflict" @click="submit(row)">重试</button>
            <button type="button" class="secondary-button" :aria-label="'移除，' + row.name" :disabled="locked" @click="remove(row)">移除</button>
          </template>
          <template v-else>
            <small v-if="row.level">{{ securityLevelNames[row.level] }}</small>
            <button v-if="row.status === 'unknown'" type="button" class="secondary-button" :disabled="locked"
              :aria-label="'核对原目录，' + row.name" @click="inspect(row)">{{ checking === row.key ? '核对中…' : '核对原目录' }}</button>
            <RouterLink v-if="row.id || row.candidate" :to="{ name:'file', params:{ fileId:row.id || row.candidate?.id } }"
              :aria-label="'新窗口核对，' + row.name" target="_blank" rel="noopener">打开文件</RouterLink>
          </template>
        </div>
      </li>
    </ul>
    <template v-if="busy">
      <button type="button" class="secondary-button" :disabled="stop" @click="stop = true">
        {{ stop ? '等待当前文件完成…' : '当前文件完成后暂停' }}
      </button>
    </template>
    <template v-else-if="discard">
      <p>清空本次选择和上传结果？已上传的文件会保留，待核对的文件可能也已上传。</p>
      <div class="queue-actions">
        <button type="button" class="secondary-button" @click="discard = false">取消</button>
        <button type="button" class="secondary-button" @click="emit('clear')">确认清空选择</button>
      </div>
    </template>
    <template v-else>
      <p v-if="designate && !target && (available.length || failed)" class="muted">请先选择申请人，或取消指定。</p>
      <label v-if="available.length || failed" class="share-check">
        <input type="checkbox" v-model="confirmed" :disabled="locked || !samePlace || (designate && !target)" />
        我已核对待上传文件的密级及申请人{{ target ? '（' + memberLabel(target) + '）' : '（未指定）' }}
      </label>
      <p v-if="failed" class="muted">失败项请在对应行单独重试，已上传和待核对的文件不会再次提交。</p>
      <div class="queue-actions">
        <button v-if="available.length" type="button" class="primary-button"
          :disabled="!allowed || available.some(needsReview)" @click="submit()">上传 {{ available.length }} 份文件</button>
        <button type="button" class="secondary-button" :disabled="locked"
          @click="saved === rows.length ? emit('clear') : discard = true">{{ saved === rows.length ? '继续选择文件' : '清空选择' }}</button>
      </div>
      <small class="muted">关闭上传会暂停后续文件。刷新或离开工作台将清空本地选择，已上传的文件会保留。</small>
    </template>
  </section>
</template>

<style scoped>
.upload-queue, .queue-file { display: grid; gap: 12px; min-width: 0; }
.upload-queue { border-top: 1px solid var(--border); padding-block-start: 16px; }
.queue-head, .queue-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.queue-head { justify-content: space-between; }
.queue-head h3, .queue-head p, .queue-file p { margin: 0; }
.queue-head p, .queue-file small, .queue-actions small, .queue-file p { color: var(--muted); font-size: .84rem; }
.queue-head label { display: flex; align-items: center; gap: 12px; }
.upload-queue select { width: auto; max-width: 100%; }
.queue-list { margin: 0; padding: 0; list-style: none; }
.queue-list li { display: flex; align-items: center; justify-content: space-between; gap: 14px; border-top: 1px solid var(--border); padding: 14px 0; }
.queue-list li:last-child { border-bottom: 1px solid var(--border); }
.queue-file { flex: 1; gap: 4px; overflow-wrap: anywhere; }
.queue-actions { flex-shrink: 0; }
.queue-list [data-state=saved] small { color: var(--accent); }
.queue-file .row-message { color: var(--amber); font-size: .88rem; }
.queue-actions a { color: var(--link); text-decoration: underline; text-underline-offset: 3px; }
@media (max-width: 760px) {
  .queue-list li { flex-direction: column; align-items: stretch; gap: 8px; }
  .queue-head label { display: grid; gap: 6px; width: 100%; }
  .queue-actions button, .queue-actions a, .upload-queue select { min-height: 44px; }
  .queue-actions a { display: inline-flex; align-items: center; }
}
</style>
