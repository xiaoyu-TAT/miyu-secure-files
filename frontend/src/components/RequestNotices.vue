<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ApiError, findNoticeResult, isBusinessId, listRequestNotices, submitRequestNotice } from '../api/workflow'
import type { Page, Profile, RequestNotice } from '../api/workflow'
import { displayTime } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'
import PaginationControls from './PaginationControls.vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'

/**
 * 申请前的交接与已经提交的申请分开。只读取服务端给本人的最小字段，不尝试打开无权查看的文件。
 * 文件号末段只给对方口头核对。真正提交要使用同一行的完整文件号、版本及当前会话身份。
 */
const props = defineProps<{ profile: Profile; noticeCount?: number }>()
const emit = defineEmits<{ sessionExpired: []; submitted: [requestId: string]; changed: [] }>()
const { data, busy, error, read, clear } = useWorkspaceRead<Page<RequestNotice>>(() => emit('sessionExpired'))
const selected = ref<{ fileId: string; versionId: string }>()
const reason = ref('')
const download = ref(false)
const sending = ref(false)
const feedback = ref('')
const uncertain = ref(false)
const title = ref<HTMLElement>()
let page = 1
let active = true
let originalRequest: string | undefined
let deferredCount: number | undefined
let controller: AbortController | undefined

function matches(row: RequestNotice) {
  return row.fileId === selected.value?.fileId && row.versionId === selected.value.versionId
}

function reset() {
  selected.value = undefined
  originalRequest = undefined
  reason.value = feedback.value = ''
  download.value = uncertain.value = false
}

/** 翻页不带走用途。后台刷新仅在同一份交接仍在本页时保留草稿，不把旧的确认套到另一文件上。 */
async function load(at: number, focus = false) {
  if (document.hidden || sending.value) return
  if (page !== at) reset()
  const result = await read(async signal => {
    const current = await listRequestNotices(at, signal)
    const last = Math.max(1, Math.ceil(current.total / current.size))
    return at > last ? listRequestNotices(last, signal) : current
  }, page === at)
  if (!active) return
  if (result) {
    page = result.page
    if (selected.value && !result.items.some(matches)) {
      reset()
      feedback.value = '这份交接已变更。请核对申请记录或联系发送人。'
    }
  }
  // 读取失败时 read 已隐藏全部旧行。相同账号重试成功后只恢复原文件、原版本的草稿和核对状态。
  // 临时网络故障不能让仍在核对的申请重新变成普通提交按钮。组件卸载时草稿自然清除。
  if (refreshDeferred()) return
  if (focus || feedback.value) {
    await nextTick()
    title.value?.focus()
  }
}

/**
 * 计数与分页可能来自不同快照。列表尚在读取时只记最后一次计数，结束后至多重读一次。
 * 无新计数时不反复比对；同一页变更造成旧计数不匹配也不会形成循环。
 */
function refreshDeferred() {
  if (busy.value || sending.value || document.hidden || !active) return false
  const count = deferredCount
  deferredCount = undefined
  if (count === undefined || count === data.value?.total || error.value) return false
  refresh()
  return true
}
function refresh() { void load(page) }
function visibility() {
  if (document.hidden) clear()
  else refresh()
}
watch(() => props.noticeCount, value => {
  // 计数只是刷新信号。列表初始化时独立读取，即使提醒服务失败也能继续办事。
  deferredCount = value
  refreshDeferred()
})
onMounted(() => {
  refresh()
  document.addEventListener('visibilitychange', visibility)
})
onBeforeUnmount(() => {
  active = false
  controller?.abort()
  document.removeEventListener('visibilitychange', visibility)
})
defineExpose({ refresh })

async function begin(row: RequestNotice) {
  if (sending.value || busy.value || selected.value) return
  reset()
  selected.value = { fileId: row.fileId, versionId: row.versionId }
  await nextTick()
  document.getElementById('notice-permissions')?.focus()
}

async function cancel() {
  const id = selected.value?.fileId
  reset()
  await nextTick()
  document.getElementById('request-from-' + id)?.focus()
}

/** 只在人的主动操作下提交。迟到或不可靠的响应只能转到本人记录核对，不能自动再发一份申请。 */
async function apply(row: RequestNotice, checkOnly = false) {
  if (sending.value || busy.value || !matches(row) || !reason.value.trim() || uncertain.value !== checkOnly) return
  const account = props.profile.id
  const work = new AbortController()
  controller = work
  const timer = window.setTimeout(() => work.abort(), 30_000)
  sending.value = true
  feedback.value = ''
  try {
    let id: string
    if (checkOnly) {
      // 只有本人、同一文件的申请才可导航。没有记录仍可能有正在提交的请求，不能宣称明确失败。
      const confirmed = await findNoticeResult(row, account, originalRequest, work.signal)
      if (!active || account !== props.profile.id) return
      if (!confirmed) {
        feedback.value = '还没查到这份申请。请稍后再核对，系统不会自动重新提交。'
        return
      }
      id = confirmed
    } else {
      id = await submitRequestNotice(row, account, download.value, reason.value, work.signal)
    }
    if (!active || account !== props.profile.id) return
    emit('changed')
    emit('submitted', id)
  } catch (cause) {
    if (!active || account !== props.profile.id) return
    if (cause instanceof ApiError && cause.status === 401) return emit('sessionExpired')
    if (checkOnly) {
      feedback.value = '暂时无法核对这份申请。请稍后再试，或查看本人的申请记录。'
      return
    }
    if (cause instanceof ApiError && [403, 404, 409].includes(cause.status) && cause.code !== 'REQUEST_PENDING') {
      reset()
      feedback.value = cause.code === 'VERSION_CHANGED'
        ? '文件已换版，这份申请没有提交。请向发送人核对新版。'
        : cause.code === 'ALREADY_AUTHORIZED'
          ? '你已获得部分或全部权限。请到“授权给我的”核对，仍需下载时再申请。'
          : '这份交接已不可用。请查看申请记录，或联系发送人。'
      emit('changed')
      sending.value = false
      await load(page, true)
      return
    }
    if (cause instanceof ApiError && cause.status === 400) {
      feedback.value = '申请未提交。请检查权限和申请理由后重试。'
      return
    }
    uncertain.value = true
    if (cause instanceof ApiError && cause.code === 'REQUEST_PENDING') {
      const id = cause.details?.accessRequestId
      if (!isBusinessId(id)) {
        reset()
        feedback.value = '已有待审申请，请到“申请记录”核对进度。'
        emit('changed')
        sending.value = false
        await load(page, true)
        return
      }
      originalRequest = id
      feedback.value = '已有申请在审批中，请核对这笔申请的进度。'
    } else {
      feedback.value = '暂时无法确认申请结果，请先核对这份文件最近的申请。'
    }
  } finally {
    window.clearTimeout(timer)
    if (controller === work) {
      controller = undefined
      sending.value = false
      if (!refreshDeferred() && active && !document.hidden && !data.value && !busy.value && !error.value) refresh()
    }
  }
}
</script>

<template>
  <section v-if="data?.total || feedback || error || (busy && noticeCount)" class="panel workflow-panel arrivals"
    aria-labelledby="arrival-title">
    <div class="panel-heading">
      <h2 id="arrival-title" ref="title" tabindex="-1">可申请的文件</h2>
      <span v-if="data" class="muted">{{ data.total }} 份</span>
      <button type="button" class="icon-action" aria-label="刷新交接" title="刷新交接" :disabled="sending || busy"
        @click="refresh"><WorkspaceGlyph name="refresh" /></button>
    </div>
    <p v-if="error" class="notice" role="alert">无法读取新交接。{{ error }}
      <button type="button" class="secondary-button" @click="refresh">重试</button>
    </p>
    <p v-else-if="busy && !data" role="status">正在核对交接…</p>
    <p v-if="feedback && !selected" class="notice" role="status">{{ feedback }}</p>
    <template v-if="data?.total">
      <p class="muted">同事邀请你申请访问。这里不显示文件名，可用交接号向对方核对。</p>
      <ul class="arrivals-list">
        <li v-for="row in data.items" :key="row.fileId">
          <div class="sender">
            <strong>{{ row.ownerName }}</strong> <span>{{ row.ownerCode }}</span>
            <small>交接号 {{ row.fileId.slice(-8) }} · <time :datetime="row.createdAt">{{ displayTime(row.createdAt) }}</time></small>
          </div>
          <button v-if="!matches(row)" type="button" class="secondary-button" :id="'request-from-' + row.fileId"
            :aria-label="'申请访问，' + row.ownerName + '，交接号 ' + row.fileId.slice(-8)" :disabled="busy || !!selected"
            @click="begin(row)">申请访问</button>
          <form v-else class="application" aria-label="提交交接申请" @submit.prevent="apply(row, uncertain)">
            <label>申请权限
              <select id="notice-permissions" v-model="download" :disabled="sending || uncertain">
                <option :value="false">仅查看</option>
                <option :value="true">查看及下载</option>
              </select>
            </label>
            <p v-if="!row.previewAvailable" class="muted">此格式不能在线预览。仅查看可看文件信息，阅读内容需申请下载。</p>
            <label>申请理由<textarea v-model="reason" required rows="2" maxlength="500" :disabled="sending || uncertain"
              placeholder="说明工作用途，供主管审批"></textarea></label>
            <p v-if="feedback" role="alert" class="notice">{{ feedback }}</p>
            <div class="workflow-actions">
              <button type="submit" class="primary-button" :disabled="sending || busy || !reason.trim()">
                {{ sending ? (uncertain ? '正在核对…' : '正在提交…') : uncertain ? '核对申请结果' : '提交申请' }}
              </button>
              <button type="button" class="secondary-button" :disabled="sending" @click="cancel">{{ uncertain ? '关闭' : '取消' }}</button>
            </div>
          </form>
        </li>
      </ul>
      <PaginationControls v-if="data.total > data.size" :page="data.page" :size="data.size" :total="data.total"
        :busy="busy || sending || !!selected" @change="load($event, true)" />
    </template>
  </section>
</template>

<style scoped>
.arrivals { border-color: var(--accent-bg); }
.arrivals h2 { margin: 0; }
.arrivals .panel-heading { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.arrivals .icon-action {
  display: grid; place-items: center; margin-inline-start: auto; min-height: 44px; min-width: 44px;
  cursor: pointer; color: var(--muted); background: transparent; border: 0; border-radius: 7px;
}
.arrivals .icon-action:enabled:hover { color: var(--text); background: var(--raised); }
.arrivals .icon-action:disabled { cursor: wait; }
.arrivals .muted, .sender small, .sender span { font-size: .86rem; color: var(--muted); }
.arrivals-list { margin: 0; list-style: none; padding: 0; }
.arrivals-list li { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; padding-block: 14px; border-top: 1px solid var(--border); }
.arrivals-list li:last-child { padding-bottom: 0; }
.sender { flex: 1 1 180px; min-width: 0; overflow-wrap: anywhere; }
.sender small { display: block; margin-top: 5px; line-height: 1.65; }
.sender time { display: inline-block; }
.application { flex: 1 0 100%; display: grid; gap: 12px; min-width: 0; }
.application label { min-width: 0; }
.application select { width: min(16rem, 100%); }
.application textarea { width: 100%; }
.arrivals button, .application select { min-height: 44px; }
@media (max-width: 440px) {
  .sender { flex-basis: 100%; }
  .application select { width: 100%; }
}
</style>
