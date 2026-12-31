<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { ApiError } from '../api/workflow'
import type { FileView } from '../api/workflow'
import { getFileRetention, setFileRetention } from '../api/fileLifecycle'
import type { Retention } from '../api/fileLifecycle'
import { dateInput, shanghaiInstant } from './workflowLabels'

/**
 * 文件详情中的所有者操作。首次展开才读取保留计划。父页面换账号、文件或版本时按 key 重建，
 * 组件卸载后旧请求即使已到达服务器，也不能向其他文件写入提示或继续打开确认框。
 */
const props = defineProps<{ file: FileView }>()
const emit = defineEmits<{ expired: []; stale: []; noticesChanged: [] }>()
const plan = ref<Retention>()
const day = ref('')
const time = ref('')
const busy = ref<'read' | 'write'>()
const feedback = ref('')
const warning = ref('')
const stale = ref(false)
const dialog = ref<HTMLDialogElement>()
const nextDeadline = ref<string | null>(null)
const lifetime = new AbortController()
const signal = () => AbortSignal.any([lifetime.signal, AbortSignal.timeout(15_000)])
onBeforeUnmount(() => { lifetime.abort(); dialog.value?.close() })

// 以秒展示，避免把既有的 12:30:45 误读为 12:30:00。新计划输入精确到分钟。
const clock = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium' })
const show = (value: string) => clock.format(new Date(value))
const current = computed(() => plan.value?.retentionUntil
  ? '保留至 ' + show(plan.value.retentionUntil) + '（上海时间）'
  : '未设置到期归档')

function accept(value: Retention) {
  plan.value = value
  const parts = value.retentionUntil ? dateInput(new Date(value.retentionUntil)) : ''
  day.value = parts.slice(0, 10)
  time.value = parts.slice(11)
}

/** 只展示可操作的反馈。拒绝和未知结果都不直接回显响应内容，也不凭失败提示猜测文件是否存在。 */
function failed(error: unknown, writing: boolean) {
  if (lifetime.signal.aborted) return
  if (error instanceof ApiError) {
    if (error.status === 401) return emit('expired')
    if (error.code === 'RETENTION_CHANGED') {
      plan.value = undefined
      warning.value = '保留期已被修改，请重新读取后再设置。'
      return
    }
    if (error.status === 403 || error.status === 404 || error.status === 409) {
      plan.value = undefined
      stale.value = true
      if (error.code === 'VERSION_CHANGED') warning.value = '文件已换版，请刷新后核对新版本。'
      else if (error.code === 'FILE_ARCHIVED') warning.value = '保留期已到，归档完成后可在“已归档”中查看记录。'
      else warning.value = '暂时无法管理这份文件的保留期，请刷新文件。'
      return
    }
    if (writing && (error.status === 400 || error.status === 422)) {
      warning.value = '请将保留期限设在当前时间之后。'
      return
    }
  }
  plan.value = undefined
  warning.value = writing ? '暂时无法确认设置结果，请重新读取保留期。' : '未能读取保留期，请重试。'
}

async function load() {
  if (busy.value) return
  busy.value = 'read'
  feedback.value = warning.value = ''
  try {
    const result = await getFileRetention(props.file, signal())
    if (!lifetime.signal.aborted) accept(result)
  } catch (error) {
    failed(error, false)
  } finally {
    busy.value = undefined
  }
}

function onToggle(event: Event) {
  if ((event.currentTarget as HTMLDetailsElement).open && !plan.value && !warning.value) void load()
}

/** 分开选择日期与时刻，窄屏也能看清年份和分钟。空值属于未填完，不能等同于主动取消归档。 */
function prepare(cancel: boolean) {
  if (!plan.value || busy.value || (cancel && !plan.value.retentionUntil)) return
  feedback.value = warning.value = ''
  try {
    nextDeadline.value = cancel ? null : shanghaiInstant(day.value + 'T' + time.value).toISOString()
  } catch {
    warning.value = '请核对日期和时间。'
    return
  }
  if (nextDeadline.value && plan.value.retentionUntil
      && dateInput(new Date(nextDeadline.value)) === dateInput(new Date(plan.value.retentionUntil))) {
    warning.value = '保留期没有变化。'
    return
  }
  dialog.value?.showModal()
}

/** 确认前只改本地草稿。服务端核对版本和修订号后才能采用新时间，冲突时不能套用新修订号重发。 */
async function save() {
  if (!dialog.value?.open || !plan.value || busy.value) return
  const currentPlan = plan.value
  const deadline = nextDeadline.value
  busy.value = 'write'
  dialog.value.close()
  try {
    const result = await setFileRetention(currentPlan, deadline, signal())
    if (lifetime.signal.aborted) return
    accept(result)
    feedback.value = deadline === null ? '已取消到期归档。' : '保留期已更新。'
    emit('noticesChanged')
  } catch (error) {
    failed(error, true)
  } finally {
    busy.value = undefined
  }
}
</script>

<template>
  <details class="panel retention" @toggle="onToggle">
    <summary>文件保留期<span v-if="plan">{{ current }}</span></summary>
    <div class="workflow-panel">
      <p v-if="busy" role="status">{{ busy === 'read' ? '正在读取保留期…' : '正在保存保留期…' }}</p>
      <p v-if="feedback" role="status" class="success-notice">{{ feedback }}</p>
      <p v-if="warning" role="alert" class="notice">{{ warning }}</p>
      <div v-if="!plan && !busy && warning" class="workflow-actions">
        <button v-if="stale" type="button" class="secondary-button" @click="emit('stale')">刷新文件</button>
        <button v-else type="button" class="secondary-button" @click="load">重新读取保留期</button>
      </div>
      <form v-if="plan" @submit.prevent="prepare(false)">
        <p>到期后文件将归档，同事不能再打开。你仍可在“已归档”中取回归档时的版本。换版不会延长保留期。</p>
        <p class="time-zone">按上海时间设置</p>
        <div class="fields">
          <label>截止日期<input v-model="day" type="date" required max="9999-12-31" :disabled="!!busy" /></label>
          <label>截止时间<input v-model="time" type="time" required :disabled="!!busy" /></label>
        </div>
        <div class="workflow-actions">
          <button class="primary-button" :disabled="!!busy">{{ plan.retentionUntil ? '更改保留期' : '设置保留期' }}</button>
          <button v-if="plan.retentionUntil" type="button" class="secondary-button" :disabled="!!busy" @click="prepare(true)">取消到期归档</button>
          <button type="button" class="secondary-button" :disabled="!!busy" @click="load">刷新保留期</button>
        </div>
      </form>
    </div>
    <dialog ref="dialog" class="item-dialog" aria-labelledby="retention-question">
      <div class="workflow-panel">
        <h2 id="retention-question">{{ nextDeadline ? '按这个时间归档？' : '取消到期归档？' }}</h2>
        <strong>{{ file.name }} · 版本 {{ file.versionNumber }}</strong>
        <template v-if="nextDeadline">
          <p>上海时间 <time :datetime="nextDeadline">{{ show(nextDeadline) }}</time> 到期。</p>
          <p>届时现有授权和邀请将失效，待审批的申请将关闭。</p>
          <p>如果云端处理的截止时间更晚，保存后会立即结束该申请或许可。延长保留期也不会恢复。</p>
          <p>归档后你可取回归档时的版本，也可申请销毁全部版本。销毁完成前仍占用空间。</p>
        </template>
        <p v-else>取消后不再按原定时间归档。已有授权和邀请仍按各自的期限到期。</p>
        <div class="workflow-actions">
          <button type="button" autofocus class="secondary-button" @click="dialog?.close()">返回</button>
          <button type="button" class="primary-button" @click="save">{{ nextDeadline ? '确认保留期' : '确认取消归档' }}</button>
        </div>
      </div>
    </dialog>
  </details>
</template>

<style scoped>
.retention { padding: 0; overflow-wrap: anywhere; min-width: 0; }
summary { color: var(--text); font-weight: 600; cursor: pointer; padding: 16px 20px; line-height: 1.6; }
summary span { margin-inline-start: 10px; font-size: .86rem; color: var(--muted); font-weight: 400; }
.retention > .workflow-panel { padding-top: 0; }
.fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(12rem, 100%), 1fr)); gap: 12px; max-width: 35rem; }
.time-zone { font-size: .9rem; margin-bottom: -6px; }
time { white-space: nowrap; }
.fields label { min-width: 0; }
.fields input { min-height: 44px; }
@media (max-width: 560px) {
  summary span { display: block; margin-inline-start: 1.1rem; }
  .retention button { min-height: 44px; }
}
</style>
