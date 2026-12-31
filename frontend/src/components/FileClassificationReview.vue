<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { ApiError, securityLevelNames } from '../api/workflow'
import type { FileView, SecurityLevel } from '../api/workflow'
import { findLevelReview, lowerLevels, requestLevelReview } from '../api/fileLifecycle'
import type { LevelReviewInput } from '../api/fileLifecycle'
import type { FileReview } from '../api/shareReviews'
import { requestStateText } from './workflowLabels'

/**
 * 文件所有者可申请降低当前版本的密级。这里只提交申请，不能代替审批人批准。
 * 父页面在账号、文件、版本或密级变化时重建此组件，旧表单和确认框不会带入新版本。
 */
const props = defineProps<{ file: FileView; showShares: boolean }>()
const emit = defineEmits<{ expired: []; stale: []; noticesChanged: [] }>()
const choices = computed(() => lowerLevels(props.file.securityLevel))
const original = computed(() => securityLevelNames[props.file.securityLevel as SecurityLevel])
const target = ref<SecurityLevel>()
const reason = ref('')
const dialog = ref<HTMLDialogElement>()
const busy = ref<'send' | 'check'>()
const warning = ref('')
const receipt = ref<FileReview>()
const stale = ref(false)
const existing = ref(false)
const uncertain = ref<LevelReviewInput>()
const retry = ref(false)
const lifetime = new AbortController()
const signal = () => AbortSignal.any([lifetime.signal, AbortSignal.timeout(15_000)])
const progress = computed(() => ({ path: props.showShares ? '/shares' : '/employee', query: { tab: 'reviews' } }))
onBeforeUnmount(() => { lifetime.abort(); dialog.value?.close() })

/** 只有收到经过文件、版本、申请人和目标密级核对的回执，才可从待核对切换为明确结果。 */
function accept(row: FileReview) {
  receipt.value = row
  reason.value = ''
  uncertain.value = undefined
  warning.value = ''
  emit('noticesChanged')
}

function prepare() {
  if (busy.value || uncertain.value || receipt.value || existing.value || stale.value) return
  warning.value = ''
  if (!target.value || !choices.value.includes(target.value) || !reason.value.trim()) {
    warning.value = '请选择申请密级并填写理由。'
    return
  }
  dialog.value?.showModal()
}

function confirm() {
  if (!dialog.value?.open || busy.value || !target.value) return
  dialog.value.close()
  void submit({
    expectedCurrentVersionId: props.file.currentVersionId, expectedSecurityLevel: props.file.securityLevel as SecurityLevel,
    operationId: crypto.randomUUID(), targetLevel: target.value, reason: reason.value.trim(),
  })
}

/** 已知冲突不重新发起。网络中断或无法核对回执时保存原操作号和内容，在本组件内等待本人检查。 */
async function submit(input: LevelReviewInput) {
  if (busy.value || receipt.value || existing.value || stale.value) return
  const resubmitting = !!uncertain.value
  busy.value = 'send'
  warning.value = ''
  retry.value = false
  try {
    const result = await requestLevelReview(props.file, input, signal())
    if (!lifetime.signal.aborted) accept(result)
  } catch (error) {
    if (lifetime.signal.aborted) return
    if (error instanceof ApiError && error.status === 401) return emit('expired')
    // 第二次请求被拒绝不等于第一次没有写入。保留核对入口，避免生成另一个申请号。
    if (resubmitting || !(error instanceof ApiError) || error.status >= 500 || error.status === 408) {
      uncertain.value = input
      warning.value = '尚未确认申请是否提交，请先核对这次申请。'
    } else if (error.code === 'FILE_REVIEW_EXISTS') {
      existing.value = true
      warning.value = '已有降低密级的申请，请查看审批进度。'
    } else if (error.status === 409 || error.status === 404 || error.status === 403) {
      stale.value = true
      warning.value = error.status === 409 ? '文件版本或密级已变化，请刷新后重新核对。' : '目前无法提交申请，请刷新文件。'
    } else {
      warning.value = '未能提交，请核对密级和申请理由后重试。'
    }
  } finally {
    busy.value = undefined
  }
}

/** 仅查询本人本次操作。未查到时允许原样重试，由后端对同一操作号去重，禁止自动重提。 */
async function check() {
  const input = uncertain.value
  if (busy.value || !input) return
  busy.value = 'check'
  warning.value = ''
  retry.value = false
  try {
    const found = await findLevelReview(props.file, input, signal())
    if (lifetime.signal.aborted) return
    if (found) accept(found)
    else {
      retry.value = true
      warning.value = '暂未查到这次申请，可稍后核对或重试原申请。'
    }
  } catch (error) {
    if (lifetime.signal.aborted) return
    if (error instanceof ApiError && error.status === 401) return emit('expired')
    warning.value = '暂时无法核对，请稍后重试或查看申请记录。'
  } finally {
    busy.value = undefined
  }
}
</script>

<template>
  <details v-if="choices.length" class="panel level-review">
    <summary>申请降低密级<span v-if="receipt">{{ requestStateText(receipt.status) }}</span><span v-else-if="uncertain">待核对</span></summary>
    <div class="workflow-panel">
      <p v-if="busy" role="status">{{ busy === 'send' ? '正在提交申请…' : '正在核对申请…' }}</p>
      <p v-if="warning" role="alert" class="notice">{{ warning }}</p>
      <template v-if="receipt">
        <p role="status" class="success-notice">版本 {{ receipt.versionNumber }} 的降低密级申请{{ requestStateText(receipt.status) }}。</p>
        <p v-if="receipt.status === 'PENDING'">批准前仍按“{{ original }}”管理。</p>
      </template>
      <div v-if="uncertain && !busy" class="workflow-actions">
        <button type="button" class="primary-button" @click="check">核对申请</button>
        <button v-if="retry" type="button" class="secondary-button" @click="submit(uncertain)">重试原申请</button>
      </div>
      <form v-if="!receipt && !existing && !uncertain && !stale" @submit.prevent="prepare">
        <p>版本 {{ file.versionNumber }} 当前为“{{ original }}”。负责人批准后才会降低密级。</p>
        <label>申请密级
          <select v-model="target" required :disabled="!!busy">
            <option :value="undefined" disabled>选择密级</option>
            <option v-for="level in choices" :key="level" :value="level">{{ securityLevelNames[level] }}</option>
          </select>
        </label>
        <label>申请理由
          <textarea v-model="reason" required maxlength="500" rows="3" :disabled="!!busy"
            placeholder="说明为什么可以降低密级，请勿粘贴文件原文"></textarea>
        </label>
        <button class="primary-button" :disabled="!!busy || !target || !reason.trim()">核对降级申请</button>
      </form>
      <div class="workflow-actions">
        <button v-if="stale || (receipt && receipt.status !== 'PENDING')" type="button" class="secondary-button"
          @click="emit('stale')">刷新文件</button>
        <RouterLink :to="progress">查看申请记录</RouterLink>
      </div>
    </div>
    <dialog ref="dialog" class="item-dialog" aria-labelledby="lower-question">
      <div class="workflow-panel">
        <h2 id="lower-question">提交降低密级申请？</h2>
        <strong>{{ file.name }} · 版本 {{ file.versionNumber }}</strong>
        <p v-if="target">申请从“{{ original }}”降为“{{ securityLevelNames[target] }}”。</p>
        <p class="reason">{{ reason.trim() }}</p>
        <p>降低密级不会自动授权，也不会恢复旧邀请。</p>
        <div class="workflow-actions">
          <button type="button" autofocus class="secondary-button" @click="dialog?.close()">返回修改</button>
          <button type="button" class="primary-button" @click="confirm">提交降级申请</button>
        </div>
      </div>
    </dialog>
  </details>
</template>

<style scoped>
.level-review { min-width: 0; padding: 0; overflow-wrap: anywhere; }
summary { color: var(--text); font-weight: 600; cursor: pointer; padding: 16px 20px; line-height: 1.6; }
summary span { color: var(--muted); font-size: .86rem; font-weight: 400; margin-inline-start: 10px; }
.level-review > .workflow-panel { padding-top: 0; }
form { max-width: 40rem; }
form select { max-width: 16rem; min-height: 44px; }
.reason { white-space: pre-wrap; }
.level-review a { display: inline-flex; align-items: center; min-height: 44px; }
@media (max-width: 560px) {
  .level-review button { min-height: 44px; }
}
</style>
