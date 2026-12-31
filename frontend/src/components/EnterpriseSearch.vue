<script setup lang="ts">
/**
 * 文件列表和文件详情共用的正文搜索。目录只指当前一层，详情默认限定当前文件。
 * 表单、问题和响应仅存在于当前打开的弹窗。打开来源时仅把再次核对过的文件、版本交回上层。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, useId, watch } from 'vue'
import { ApiError, securityLevelNames, SessionRestored } from '../api/workflow'
import type { SecurityLevel } from '../api/workflow'
import { queryEnterpriseFiles, resolveEnterpriseSource, searchFormats } from '../api/enterpriseSearch'
import type { CloudAttempt, SearchFormat, SearchQuestion, SearchResult, SearchScope, SearchSource } from '../api/enterpriseSearch'
import WorkspaceGlyph from './WorkspaceGlyph.vue'

const props = defineProps<{ folderId?: string; fileId?: string }>()
const emit = defineEmits<{
  openSource: [fileId: string, versionId: string]
  sessionExpired: []
}>()

const id = useId()
const opened = ref(false)
const dialog = ref<HTMLDialogElement>()
const input = ref<HTMLInputElement>()
const feedback = ref<HTMLElement>()
const question = ref('')
const scope = ref<SearchScope>('READABLE')
const level = ref<SecurityLevel | ''>('')
const format = ref<SearchFormat | ''>('')
const cloud = ref(false)
const tooLong = computed(() => question.value.trim().length > 512)
const receipt = shallowRef<SearchResult>()
const attempt = ref<CloudAttempt | 'UNKNOWN'>()
const message = ref('')
const task = ref<'query' | 'source'>()
let current: AbortController | undefined

// 只有能确定的限制才在选择时提示。实际是否获批、是否可读仍以服务端对整个范围的判断为准。
const localOnly = computed(() => {
  if (level.value === 'CONFIDENTIAL' || level.value === 'RESTRICTED') return '这个密级的文件只在本机搜索。'
  if (format.value && format.value !== 'txt') return '这个类型的文件只在本机搜索。'
  return ''
})
const explanations: Record<string, string> = {
  SENSITIVE_QUESTION: '问题可能含敏感信息。',
  PROTECTED_SCOPE: '范围内有机密或高度机密文件。',
  INCOMPLETE_SCOPE: '部分文件还不能搜索正文。',
  NOT_APPROVED: '范围内有文件未获准使用云端。',
  VECTOR_UNAVAILABLE: '部分文件还不能用于云端问答。',
  MODEL_UNAVAILABLE: '云端辅助暂时不可用。',
  NO_EVIDENCE: '没有找到能回答问题的可靠依据。',
}
// 区分“最后展示了什么”和“此前可能发过什么”。未收到回执时不能擅自推断对方未接收。
const attempts = {
  NONE: '本次未尝试向云端发送内容。',
  QUESTION: '仅尝试发送遮盖敏感信息后的问题，云端可能已收到。未发送文件摘录。',
  CONTEXT: '已尝试发送遮盖敏感信息后的问题和文件摘录，云端可能已收到。',
  UNKNOWN: '无法确认发送进度。云端可能已收到遮盖敏感信息后的问题和文件摘录。',
} as const
const explanation = computed(() => {
  const result = receipt.value
  if (!result || result.route === 'HYBRID' || result.reason === 'LOCAL_SELECTED' || !result.scopeCount) return ''
  return Object.hasOwn(explanations, result.reason) ? explanations[result.reason] : '本次显示本机搜索结果。'
})

/** 按回执中的引文顺序排出回答，每个原句与出处放在一起。其他匹配段保留原编号，不重复列出已引用段。 */
const groups = computed(() => {
  const result = receipt.value
  if (!result) return []
  const rows = result.sources.map((source, i) => ({ source, ordinal: i + 1 }))
  const cited = result.citations.map(n => rows[n - 1]!)
  const other = rows.filter(row => !result.citations.includes(row.ordinal))
  return [
    { title: '回答依据', rows: cited },
    { title: cited.length ? '其他相关摘录' : '相关摘录', rows: other },
  ].filter(group => group.rows.length)
})

/** 编辑问题或范围会立即废弃旧结果与本次同意。取消本机等待不能收回已经交给提供商的内容。 */
function invalidate() {
  current?.abort()
  current = undefined
  task.value = undefined
  receipt.value = undefined
  attempt.value = undefined
  message.value = ''
  cloud.value = false
}

/** 只有主动打开才挂载表单，关闭即销毁输入框及结果节点，文件列表本身不保留搜索字段。 */
async function show() {
  if (opened.value) return
  scope.value = props.fileId ? 'FILE' : props.folderId ? 'FOLDER' : 'READABLE'
  opened.value = true
  await nextTick()
  if (!opened.value || !dialog.value?.isConnected) return
  dialog.value.showModal()
  dialog.value.scrollTop = 0
  input.value?.focus()
}

function close() {
  dialog.value?.close()
  opened.value = false
  invalidate()
  question.value = ''
  level.value = ''
  format.value = ''
}

watch([question, scope, level, format], invalidate, { flush: 'sync' })
watch([() => props.fileId, () => props.folderId], close, { flush: 'sync' })
onMounted(() => window.addEventListener('pagehide', close))
onBeforeUnmount(() => {
  window.removeEventListener('pagehide', close)
  close()
})

function failure(cause: unknown, opening: boolean) {
  // 同一账号已恢复，可以保留问题供本人核对。上次是否发送成功仍以独立的发送记录提示为准。
  if (cause instanceof SessionRestored) {
    return '登录已恢复，系统没有重发问题。请核对范围后重新搜索。'
      + (attempt.value === 'UNKNOWN' ? '如需云端辅助，请重新勾选。' : '')
  }
  if (cause instanceof ApiError) {
    if (cause.code === 'CLOUD_ATTEMPT_MISMATCH') return '云端处理记录与本次选择不符，已隐藏结果。请联系管理员核对。'
    if (cause.status === 401) {
      close()
      emit('sessionExpired')
      return ''
    }
    if (cause.status === 403) return '当前账号没有查看权限。请核对账号或联系文件所有者。'
    // 单文件的筛选不符与不可读共用 404。既不给出文件存在性的额外判断，也不误报已经失权。
    if (!opening && cause.status === 404 && scope.value === 'FILE' && (level.value || format.value)) {
      return '没找到符合条件的文件。请核对密级、文件类型和查看权限后重新搜索。'
    }
    if (cause.status === 404 || cause.status === 409) return '文件或权限已变化。请重新搜索。'
    if (cause.status === 400) return '请核对问题和搜索范围。'
    if (cause.code === 'INVALID_SEARCH_RESPONSE') return '搜索结果不完整。请重新搜索。'
  }
  return opening ? '没能核对来源。请重新搜索。' : '搜索服务暂时不可用，请稍后再试。'
}

/**
 * 迟到的响应不能写回已关闭或重新打开的弹窗。打开失败时清除整组旧结果，
 * 因为其他摘录也可能依赖同一项刚刚失效的权限。任何失败都不会自动重新提交问题。
 */
async function run(kind: 'query' | 'source',
  perform: (signal: AbortSignal) => Promise<SearchResult | { fileId: string; versionId: string }>) {
  if (current || !dialog.value?.open) return
  const controller = new AbortController()
  current = controller
  task.value = kind
  message.value = ''
  const requestedCloud = kind === 'query' && cloud.value && !localOnly.value
  if (kind === 'query') {
    receipt.value = undefined
    attempt.value = undefined
  }
  const timer = window.setTimeout(() => controller.abort(), 45000)
  try {
    const result = await perform(controller.signal)
    if (current !== controller) return
    if ('sources' in result) {
      attempt.value = result.attempt
      receipt.value = result
    }
    else {
      close()
      emit('openSource', result.fileId, result.versionId)
    }
  } catch (cause) {
    if (current !== controller) return
    if (requestedCloud) attempt.value = 'UNKNOWN'
    receipt.value = undefined
    message.value = failure(cause, kind === 'source')
  } finally {
    window.clearTimeout(timer)
    if (current === controller) {
      task.value = undefined
      current = undefined
      cloud.value = false
    }
  }
}

// 键盘提交后可直接移到首条出处。矮屏上只把首条依据移入可用区域，保留原条件以便调整。
watch([receipt, message], (_value, _previous, onCleanup) => {
  if (!dialog.value?.open || !feedback.value || (!receipt.value && !message.value)) return
  const modal = dialog.value
  const panel = feedback.value
  panel.focus({ preventScroll: true })
  const reveal = () => {
    if (!modal.open || feedback.value !== panel || document.activeElement !== panel) return
    const first = panel.querySelector('.source-row') || panel
    const bounds = modal.getBoundingClientRect()
    const extra = first.getBoundingClientRect().bottom + 14 - bounds.bottom
    // 极长摘录超过整屏时，优先让结果标题、实际覆盖数和第一行引文可见。
    const headroom = panel.getBoundingClientRect().top - bounds.top - 70
    if (extra > 0 && headroom > 0) modal.scrollTop += Math.min(extra, headroom)
  }
  reveal()
  // 键盘提交时，浏览器可能在本轮渲染结束后才完成输入框的原生滚动。下一帧只补齐仍被遮挡的部分。
  // 用户更换焦点、开始下一次搜索或关闭弹窗后，不再接管滚动。
  const frame = requestAnimationFrame(reveal)
  onCleanup(() => cancelAnimationFrame(frame))
}, { flush: 'post' })

function search() {
  const text = question.value.trim()
  if (!text || tooLong.value || task.value) return
  const targetId = scope.value === 'FILE' ? props.fileId : scope.value === 'FOLDER' ? props.folderId : undefined
  const request: SearchQuestion = {
    question: text, scope: scope.value, targetId,
    level: level.value || undefined, format: format.value || undefined,
    cloud: !localOnly.value && cloud.value,
  }
  void run('query', signal => queryEnterpriseFiles(request, signal))
}

function openSource(source: SearchSource) {
  void run('source', signal => resolveEnterpriseSource(source, signal))
}
</script>

<template>
  <button type="button" class="secondary-button search-trigger" aria-haspopup="dialog"
    data-testid="enterprise-search-trigger" @click="show">
    <WorkspaceGlyph name="search" />搜文件内容
  </button>

  <dialog v-if="opened" ref="dialog" class="item-dialog search-dialog" data-testid="enterprise-search-dialog"
    :aria-labelledby="id + '-title'" @cancel.prevent="close">
    <header class="search-heading">
      <h2 :id="id + '-title'">搜文件内容</h2>
      <button type="button" class="dismiss" aria-label="关闭搜索" @click="close">
        <WorkspaceGlyph name="close" />
      </button>
    </header>
    <form class="search-form inline-form" autocomplete="off" @submit.prevent="search">
      <label class="search-field">
        关键词或问题
        <input ref="input" v-model="question" type="text" autocomplete="off" autocapitalize="off"
          :spellcheck="false" enterkeyhint="search" required autofocus :aria-invalid="tooLong"
          :aria-describedby="tooLong ? id + '-length' : undefined"
          placeholder="哪些合同约定延期赔偿？" />
        <span v-if="tooLong" :id="id + '-length'" class="search-error" role="alert">问题太长，请缩短到 512 个字符以内。</span>
      </label>
      <div class="filters">
        <label class="search-field scope">
          搜索范围
          <select v-model="scope" :aria-describedby="scope === 'FOLDER' ? id + '-folder' : undefined">
            <option value="READABLE">全部可读文件</option>
            <option value="MINE">我的文件</option>
            <option v-if="folderId" value="FOLDER">当前文件夹</option>
            <option v-if="fileId" value="FILE">这份文件</option>
          </select>
        </label>
        <label class="search-field">
          密级
          <select v-model="level">
            <option value="">不限</option>
            <option v-for="(name, key) in securityLevelNames" :key="key" :value="key">{{ name }}</option>
          </select>
        </label>
        <label class="search-field">
          文件类型
          <select v-model="format">
            <option value="">不限</option>
            <option v-for="ext in searchFormats" :key="ext" :value="ext">{{ ext.toUpperCase() }}</option>
          </select>
        </label>
        <p v-if="scope === 'FOLDER'" :id="id + '-folder'" class="subtle">仅查当前文件夹，不含子文件夹。</p>
      </div>
      <div class="search-options">
        <label class="cloud-option">
          <input v-model="cloud" type="checkbox" :disabled="!!task || !!localOnly" :aria-describedby="id + '-privacy'" />
          本次使用云端辅助
        </label>
        <p :id="id + '-privacy'" class="subtle">
          <span v-if="cloud">云端可能收到遮盖敏感信息后的问题和文件摘录。发出后无法收回。</span>
          <template v-else-if="receipt?.route === 'HYBRID'">下次使用云端辅助时，请重新勾选。</template>
          <template v-else>{{ localOnly || '默认只在本机搜索。仅获批的公开或内部 TXT 文件可用云端辅助。' }}</template>
        </p>
        <button class="primary-button submit" type="submit" :disabled="!!task || !question.trim() || tooLong">搜索</button>
      </div>
    </form>

    <p v-if="task" class="waiting" role="status">{{ task === 'source' ? '正在核对来源…'
      : cloud ? '正在搜索文件内容。关闭窗口只能停止等待。' : '正在搜索文件内容…' }}</p>
    <section v-if="receipt || message" ref="feedback" class="search-feedback" tabindex="-1"
      :aria-label="message ? '搜索提示' : '搜索结果'">
      <p v-if="message" class="search-error" role="alert">{{ message }}</p>
      <template v-if="receipt">
        <div class="summary" role="status" data-testid="enterprise-search-status">
          <strong>{{ receipt.route === 'HYBRID' ? '云端辅助' : '本机结果' }}</strong>
          <span>可读 {{ receipt.scopeCount }} 份，已查 {{ receipt.searchableCount }} 份</span>
        </div>
        <p v-if="explanation" class="subtle">{{ explanation }}</p>
      </template>
      <p v-if="attempt" class="subtle attempt" :class="{ 'may-have-sent': attempt !== 'NONE' }"
        data-testid="enterprise-search-attempt">{{ attempts[attempt] }}</p>
      <template v-if="receipt">
        <p v-if="!receipt.scopeCount" class="empty">这个范围内没有可读文件。试试其他范围或筛选条件。</p>
        <p v-else-if="!receipt.searchableCount" class="empty">这些文件还不能搜正文。可以先按文件名查找。</p>
        <p v-else-if="!receipt.sources.length" class="empty">没找到相关内容。换个关键词或调整搜索范围。</p>
        <p v-else-if="receipt.searchableCount < receipt.scopeCount && receipt.reason !== 'INCOMPLETE_SCOPE'"
          class="subtle">其余文件还不能搜正文。</p>

        <div v-for="group in groups" :key="group.title" class="search-group">
          <h3>{{ group.title }}</h3>
          <article v-for="row in group.rows" :key="row.ordinal" class="source-row" data-testid="enterprise-search-source">
            <div class="source-heading">
              <span class="ordinal">[{{ row.ordinal }}]</span>
              <strong>{{ row.source.name }}</strong>
            </div>
            <p class="excerpt">{{ row.source.excerpt }}</p>
            <div class="source-footer">
              <span>{{ securityLevelNames[row.source.securityLevel] }} · 第 {{ row.source.versionNumber }} 版 · {{ row.source.location }}</span>
              <button type="button" :disabled="!!task" :aria-label="'查看来源 ' + row.ordinal" @click="openSource(row.source)">
                查看来源<WorkspaceGlyph name="chevron-right" />
              </button>
            </div>
          </article>
        </div>
      </template>
    </section>
  </dialog>
</template>

<style scoped>
/* 弹窗保持工作台层级和配色。高度受当前视口约束，长摘录只在窗内滚动，关闭按钮始终可见。 */
.search-trigger { white-space: nowrap; }
.search-dialog {
  --space: clamp(15px, 3vw, 24px);
  /* 搜索结果由上面的焦点逻辑定位，避免浏览器按前一条表单提示再次补偿滚动。 */
  overflow-anchor: none;
  width: min(43rem, calc(100vw - 20px)); max-width: none; max-height: calc(100dvh - 24px);
  padding: 0 var(--space) var(--space); overscroll-behavior: contain; scroll-padding-top: 70px; text-align: left;
  font-size: .92rem; font-variant-numeric: tabular-nums; line-height: 1.5;
}
.search-dialog .search-heading {
  position: sticky; top: 0; z-index: 1; display: flex; align-items: center; justify-content: space-between;
  background: var(--surface); padding: 10px 0; margin: 0 0 4px; gap: 12px;
}
.search-dialog h2 { font-size: 1.18rem; margin: 0; color: var(--text); }
.search-dialog .dismiss {
  width: 44px; height: 44px; margin-right: -8px; display: grid; place-items: center;
  padding: 0; border-radius: 9px; border: none; background: transparent; color: var(--muted); cursor: pointer;
}
.search-dialog .dismiss:hover { background: var(--raised); color: var(--text); }
.search-dialog .search-form { display: grid; gap: 14px; }
.search-dialog .filters { display: grid; grid-template-columns: minmax(0, 1.5fr) repeat(2, minmax(0, 1fr)); gap: 8px 12px; }
.search-dialog .filters p { grid-column: 1 / -1; }
.search-dialog .search-field {
  min-width: 0; display: grid; gap: 6px; color: var(--muted); font-size: .84rem; line-height: 1.4;
}
.search-dialog .search-field :is(input, select) {
  width: 100%; min-height: 44px; min-width: 0; margin: 0; padding: 8px 10px;
  font-size: .94rem; background: var(--field); color: var(--text); border: 1px solid var(--control-border); border-radius: 8px;
}
.search-dialog .search-field input::placeholder { color: var(--quiet); }
@media (forced-colors: none) {
  .search-dialog .search-field select:not([multiple]):not([size]) {
    appearance: none; padding-right: 30px;
    background-image: linear-gradient(45deg, transparent 50%, var(--muted) 50%),
      linear-gradient(135deg, var(--muted) 50%, transparent 50%);
    background-size: 5px 5px; background-repeat: no-repeat;
    background-position: right 16px top 52%, right 11px top 52%;
  }
}
.search-dialog .search-options {
  display: grid; gap: 0 16px; grid-template-columns: minmax(0, 1fr) auto; align-items: center;
}
.search-dialog .cloud-option {
  display: inline-flex; align-items: center; gap: 8px; min-height: 44px; width: fit-content;
  font-size: .91rem; color: var(--text); cursor: pointer;
}
.search-dialog .cloud-option input[type='checkbox'] { width: 18px; min-height: 18px; height: 18px; margin: 0; accent-color: var(--accent); }
.search-dialog .cloud-option:has(:disabled) { color: var(--muted); cursor: default; }
.search-dialog .subtle { color: var(--muted); font-size: .83rem; line-height: 1.55; margin: 0; }
.search-dialog .subtle span { color: var(--amber); }
.search-dialog .attempt { margin-top: 5px; }
.search-dialog .attempt.may-have-sent { color: var(--amber); }
.search-dialog .submit { grid-column: 2; grid-row: 1 / span 2; min-width: 5.2rem; min-height: 44px; }
.search-dialog .waiting, .search-dialog .search-error, .search-dialog .empty { margin: 14px 0 0; color: var(--muted); }
.search-dialog .search-error { color: var(--danger); }
.search-dialog .search-feedback {
  margin-top: 18px; padding-top: 16px; border-top: 1px solid var(--border); scroll-margin-top: 72px; outline-offset: 6px;
}
.search-dialog .summary, .search-dialog .source-footer {
  display: flex; gap: 6px 14px; flex-wrap: wrap; justify-content: space-between; align-items: center;
}
.search-dialog .summary { font-size: .87rem; color: var(--muted); margin-bottom: 7px; }
.search-dialog .summary strong, .search-dialog .ordinal { color: var(--accent); }
.search-dialog .ordinal { flex: 0 0 auto; white-space: nowrap; }
.search-dialog .search-group h3 { font-size: .92rem; margin: 18px 0 6px; }
.search-dialog .source-row { padding: 14px 0 6px; border-top: 1px solid var(--border); }
.search-dialog .source-heading { display: flex; align-items: baseline; gap: 9px; }
.search-dialog .source-heading strong { min-width: 0; font-size: .96rem; }
.search-dialog .excerpt { color: var(--text); margin: 8px 0 0; white-space: pre-wrap; font-size: .93rem; line-height: 1.7; }
.search-dialog .source-footer { color: var(--muted); font-size: .82rem; gap: 0 8px; }
.search-dialog .source-footer button {
  display: inline-flex; align-items: center; min-height: 44px; padding: 0; cursor: pointer;
  font-size: .87rem; color: var(--accent); background: transparent; border: 0; gap: 3px;
}
.search-dialog .source-footer button:hover { text-decoration: underline; text-underline-offset: 4px; }
.search-dialog .source-footer button:disabled { opacity: .6; cursor: default; }
.search-dialog .source-footer button svg { width: 14px; height: 14px; flex-basis: 14px; }

@media (max-width: 730px) {
  .search-trigger { min-height: 44px; }
  .search-dialog .search-field :is(input, select) { font-size: 1rem; }
}
@media (max-width: 540px) {
  .search-dialog .filters { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px 8px; }
  .search-dialog .scope { grid-column: 1 / -1; }
  .search-dialog .search-options { gap: 6px 8px; }
  .search-dialog .search-options p { grid-column: 1 / -1; }
  .search-dialog .submit { grid-row: 1; min-width: 4.25rem; }
}
@media (max-height: 700px) {
  /* 矮屏优先留足行高与触控面积，只缩减分组间距，让题目和首条依据可以同时露出。 */
  .search-dialog .search-heading { padding: 6px 0; margin: 0; }
  .search-dialog .search-form, .search-dialog .filters { row-gap: 8px; }
  .search-dialog .search-feedback { margin-top: 10px; padding-top: 10px; }
  .search-dialog .search-group h3 { margin-top: 12px; }
  .search-dialog .source-row { padding-top: 10px; }
}
@media (max-width: 374px) {
  .search-trigger { padding-inline: 8px; font-size: .82rem; }
  .search-trigger svg { display: none; }
}
</style>
