<script setup lang="ts">
import { nextTick, onMounted, onBeforeUnmount, reactive, ref } from 'vue'
import { ApiError, isBusinessId, securityLevelNames } from '../api/workflow'
import type { Page } from '../api/workflow'
import { decideProcessing, listProcessing, processingError, readProcessingDecision, sameProcessing, stopProcessing } from '../api/aiReviews'
import type { AiReference, AiReview } from '../api/aiReviews'
import { displayTime } from './workflowLabels'
import PaginationControls from './PaginationControls.vue'
import AiDisclosure from './AiDisclosure.vue'
import AiOwnerReceipts from './AiOwnerReceipts.vue'

/**
 * 同一事项的两个视图。本人跟踪用途、截止和处理结果，负责人只能办理其他员工的有效申请。
 * 不把审批页做成阅读入口，防止经办人据此误以为也获得了查看原件的资格。
 */
const props = defineProps<{ accountId: string; mine: boolean }>()
const emit = defineEmits<{ sessionExpired: []; changed: [] }>()
const rows = ref<Page<AiReview>>()
const selected = ref<AiReview>()
const modal = ref<HTMLDialogElement>()
const decision = ref<'approve' | 'reject' | 'stop'>('approve')
const note = ref('')
const message = ref('')
const warning = ref('')
const pending = ref(false)
const saving = ref(false)
const checking = ref('')
const panel = ref<HTMLElement>()
const owner = ref<InstanceType<typeof AiOwnerReceipts>>()
let current = 1
let read: AbortController | undefined
const lifetime = new AbortController()
const timed = (signal = lifetime.signal) => AbortSignal.any([signal, AbortSignal.timeout(15_000)])
const labels = { PENDING: '待审批', APPROVED: '已批准', REJECTED: '已驳回', EXPIRED: '已到期',
  CLOSED: '文件或处理条件已变化，申请已结束', WITHDRAWN: '已停止' }
const stopText = (item: AiReview) => item.status === 'PENDING' ? '撤回申请' : '停止云端处理'
const time = (value: string) => displayTime(value) + '（上海时间）'

// 待审队列翻页、清空或临时不可读，均不能让负责人丢失核对入口。刷新后先锁住原行，
// 必须重新读取本人决定和当前待办，不持久化“已查无记录”等会过时的状态。
type Outstanding = { item: AiReview | AiReference; feedback: string; noRecord: boolean }
const outstanding = reactive(new Map<string, Outstanding>())
const storageKey = 'miyu.pendingAiDecisions.' + props.accountId
const unknown = '暂时无法确认审批结果。请先核对，避免重复提交。'
const memoryOnly = ref(false)
if (!props.mine) {
  try {
    const saved = JSON.parse(sessionStorage.getItem(storageKey) ?? '[]')
    if (Array.isArray(saved)) for (const record of saved) {
      if (isBusinessId(record?.id) && isBusinessId(record.fileId) && isBusinessId(record.versionId)
        && isBusinessId(record.generation)) {
        const { id, fileId, versionId, generation } = record
        outstanding.set(id, { item: { id, fileId, versionId, generation }, feedback: unknown, noRecord: false })
      }
    }
  } catch { memoryOnly.value = true }
}

/** 提交前即保存原单定位信息。切换工作台会终止本页等待，但服务端可能已经完成审批。 */
function remember(inFlight?: AiReview) {
  if (props.mine) return
  const items: AiReference[] = Array.from(outstanding.values(), entry => entry.item)
  if (inFlight) items.push(inFlight)
  try {
    if (items.length) sessionStorage.setItem(storageKey, JSON.stringify(items.map(({ id, fileId, versionId, generation }) =>
      ({ id, fileId, versionId, generation }))))
    else sessionStorage.removeItem(storageKey)
    memoryOnly.value = false
  } catch { memoryOnly.value = true }
}

function failure(error: unknown, writing = false) {
  if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
  else warning.value = processingError(error, writing)
}

/** 每次切换范围或刷新均清空旧列表。末页最后一笔办结时回到实际存在的页。 */
async function load(page = current) {
  if (saving.value || checking.value || owner.value?.checking || modal.value?.open || lifetime.signal.aborted) return
  read?.abort()
  modal.value?.close()
  selected.value = undefined
  const controller = new AbortController()
  read = controller
  rows.value = undefined
  pending.value = true
  warning.value = ''
  current = page
  try {
    const list = await listProcessing(props.mine, props.accountId, page, timed(controller.signal))
    if (controller.signal.aborted) return
    const last = Math.max(1, Math.ceil(list.total / list.size))
    if (page > last) { await load(last); return }
    rows.value = list
  } catch (error) {
    if (!controller.signal.aborted) failure(error)
  } finally { if (read === controller) pending.value = false }
}
onMounted(() => load())
onBeforeUnmount(() => { lifetime.abort(); read?.abort(); modal.value?.close() })
defineExpose({ refreshReminder: () => load(1) })

function checked(receipt: string) {
  message.value = receipt
  emit('changed')
  void load()
}

async function open(item: AiReview, action: typeof decision.value) {
  if (saving.value || pending.value || checking.value || modal.value?.open || outstanding.has(item.id)
    || owner.value?.checking || owner.value?.stopping(item.id) || props.mine !== (action === 'stop')) return
  note.value = ''
  message.value = ''
  warning.value = ''
  selected.value = item
  decision.value = action
  // 等表单渲染后再显示对话框。初始焦点在标题，避免手机为了显示底部按钮而滚过文件名和版本。
  await nextTick()
  if (lifetime.signal.aborted || selected.value?.id !== item.id || !modal.value) return
  modal.value.showModal()
  modal.value.scrollTop = 0
}

/** 取消或按 Escape 关闭后一并移除隐藏的文件信息和驳回理由。迟到的 close 不能清空新弹窗。 */
function closed() {
  if (modal.value?.open || saving.value) return
  selected.value = undefined
  note.value = ''
}

async function save() {
  const item = selected.value
  if (!item || saving.value || checking.value || outstanding.has(item.id) || !modal.value?.open
    || (decision.value === 'reject' && !note.value.trim())) return
  saving.value = true
  const signal = timed()
  remember(item)
  try {
    if (decision.value === 'stop') {
      // 停止命令的 204 没有业务正文。未收到时用当前账号的单号回读，不能仅凭待审列表消失判断。
      const { id, fileId, versionId, generation } = item
      const receipt = await owner.value?.submit({ scope: 'MINE', id, fileId, versionId, generation }, async () => {
        await stopProcessing(item.id, signal)
        signal.throwIfAborted()
        return item.status === 'PENDING' ? '已撤回这次申请。' : '已停止今后的云端处理。'
      })
      if (!receipt || lifetime.signal.aborted) { rows.value = undefined; return }
      message.value = receipt
    } else {
      await decideProcessing(item, decision.value === 'approve', note.value.trim(), signal)
      if (lifetime.signal.aborted) return
      signal.throwIfAborted()
      message.value = decision.value === 'approve' ? '已批准这个版本的云端处理。未新增文件阅读权限。'
        : '已驳回。申请人可以查看你的说明。'
    }
    if (lifetime.signal.aborted) return
    emit('changed')
  } catch (error) {
    if (lifetime.signal.aborted) return
    if (error instanceof ApiError && error.status === 401) { emit('sessionExpired'); return }
    // 已明确拒绝的请求只需核对新队列。超时、错误回执和断线不能当成明确失败或成功。
    // 申请人停止处理时能从本人的记录恢复，审批人必须另查自己的决定。
    if (props.mine || (error instanceof ApiError && [400, 403, 404, 409, 422].includes(error.status))) {
      failure(error, true)
    } else {
      outstanding.set(item.id, { item, feedback: unknown, noRecord: false })
    }
  } finally {
    saving.value = false
    selected.value = undefined
    note.value = ''
    modal.value?.close()
    if (!lifetime.signal.aborted) remember()
  }
  if (warning.value) rows.value = undefined
  else await load()
  if (!lifetime.signal.aborted) panel.value?.focus()
}

/** 查询只读。即使上次点击的是批准，也按实际历史决定展示，不能把审批通过等同于本次外发完成。 */
async function checkResult(entry: Outstanding) {
  const { item } = entry
  if (props.mine || checking.value || pending.value || saving.value || modal.value?.open || !outstanding.has(item.id)) return
  checking.value = item.id
  entry.noRecord = false
  warning.value = message.value = ''
  const signal = timed()
  try {
    const result = await readProcessingDecision(item, props.accountId, signal)
    if (lifetime.signal.aborted) return
    signal.throwIfAborted()
    if (!result) {
      entry.feedback = '暂未查到你的审批记录。请稍后再核对。'
      entry.noRecord = true
    } else {
      const outcome = result.status === 'REJECTED' ? '你已驳回这份申请。'
        : result.status === 'APPROVED' ? '你已批准这个版本的云端处理。'
          : '你曾批准这个版本的云端处理，许可现已结束。'
      message.value = outcome + ' 审批时间为 ' + time(result.decidedAt!) + '。'
      outstanding.delete(item.id)
      remember()
      emit('changed')
    }
  } catch (error) {
    if (lifetime.signal.aborted) return
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else entry.feedback = '暂时无法核对这份申请。请稍后再试。'
    return
  } finally { checking.value = '' }
  // 无本人决定不能推断其他负责人如何处理。原请求也可能仍在途中，必须重新读取待审队列。
  await load()
  if (!lifetime.signal.aborted) panel.value?.focus()
}

function canReconsider(item: AiReview) {
  const entry = outstanding.get(item.id)
  return entry?.noRecord && rows.value?.items.includes(item) && sameProcessing(entry.item, item)
}

/** 必须主动解锁，随后再次核对版本和用途。旧草稿和上一次的决定不会带入新表单。 */
async function reconsider(item: AiReview) {
  if (pending.value || checking.value || saving.value || !canReconsider(item)) return
  outstanding.delete(item.id)
  remember()
  await nextTick()
  if (!lifetime.signal.aborted) document.getElementById('ai-review-' + item.id)?.focus()
}
</script>

<template>
  <header class="page-intro">
    <h1>{{ mine ? '云端处理申请' : '云端处理审批' }}</h1>
    <p>{{ mine ? '仅限你申请的版本。即使申请获批，每次查找还要核对问题和文件范围。'
      : '这里决定文件内容能否交给外部服务处理。审批不会授予任何人查看或下载权限。' }}</p>
  </header>
  <section ref="panel" tabindex="-1" class="panel workflow-panel ai-queue" aria-labelledby="ai-queue-title">
    <div class="workflow-actions">
      <h2 id="ai-queue-title">{{ mine ? '我的处理记录' : '待我审批' }}</h2>
      <button class="secondary-button" type="button" :disabled="pending || saving || !!checking || !!owner?.checking" @click="load()">刷新记录</button>
    </div>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="warning" role="alert" class="notice">{{ warning }}</p>
    <AiOwnerReceipts v-if="mine" ref="owner" :actor="accountId" :busy="saving || pending"
      @checked="checked" @expired="emit('sessionExpired')" />
    <p v-if="outstanding.size && memoryOnly" class="notice">浏览器无法保留核对入口。请在离开本页前核对结果。</p>
    <div v-for="[id, entry] in outstanding" :key="id" class="result-check">
      <p v-if="checking === id" role="status">正在核对你的审批记录…</p>
      <p v-else role="alert">{{ entry.feedback }}</p>
      <details><summary>申请编号 …{{ id.slice(-6) }}</summary><code>{{ id }}</code></details>
      <div class="workflow-actions">
        <button type="button" class="secondary-button" :disabled="saving || pending || !!checking"
          @click="checkResult(entry)">核对本次结果</button>
      </div>
    </div>
    <p v-if="pending" role="status">正在核对最新记录…</p>
    <template v-if="rows">
      <p v-if="!rows.total" class="muted">{{ mine ? '还没有申请。打开你上传的文件，在“正文查找与云端处理”里申请。'
        : '暂时没有需要你处理的申请。' }}</p>
      <ul v-else>
        <li v-for="item in rows.items" :key="item.id">
          <div class="row-title">
            <strong :id="'ai-review-' + item.id" tabindex="-1">{{ item.name }}</strong>
            <span class="muted">{{ labels[item.status] }}</span>
          </div>
          <p>版本 {{ item.versionNumber }} · {{ securityLevelNames[item.securityLevel] }} · {{ item.applicantName }}</p>
          <p>用途 · {{ item.reason }}</p>
          <p>申请的截止时间为 {{ time(item.expiresAt) }}</p>
          <p v-if="item.rejectionReason">驳回原因 · {{ item.rejectionReason }}</p>
          <p v-if="mine && item.status === 'APPROVED'" class="muted">许可已生效。连接状态与可用进度可在文件详情核对。</p>
          <div class="workflow-actions">
            <template v-if="mine">
              <RouterLink v-if="['PENDING','APPROVED'].includes(item.status)"
                :to="{ name: 'file', params: { fileId: item.fileId }, query: { sourceVersion: item.versionId } }">核对文件</RouterLink>
              <button v-if="['PENDING','APPROVED'].includes(item.status) && !owner?.stopping(item.id)"
                type="button" class="secondary-button" :disabled="!!owner?.checking"
                @click="open(item, 'stop')">{{ stopText(item) }}</button>
            </template>
            <template v-else-if="outstanding.has(item.id)">
              <template v-if="canReconsider(item)">
                <span>这份申请仍在待审队列。</span>
                <button type="button" class="secondary-button" :disabled="!!checking" @click="reconsider(item)">重新确认</button>
              </template>
              <span v-else>审批结果待核对。</span>
            </template>
            <template v-else>
              <button class="primary-button" type="button" :disabled="!!checking" @click="open(item, 'approve')">核对后批准</button>
              <button class="secondary-button" type="button" :disabled="!!checking" @click="open(item, 'reject')">驳回</button>
            </template>
          </div>
        </li>
      </ul>
      <PaginationControls :page="rows.page" :size="rows.size" :total="rows.total"
        :busy="saving || pending || !!checking || !!owner?.checking" @change="load" />
    </template>
  </section>
  <dialog ref="modal" aria-labelledby="ai-question" class="item-dialog processing-decision"
    @cancel="saving && $event.preventDefault()" @close="closed">
    <form v-if="selected" @submit.prevent="save">
      <h2 id="ai-question" tabindex="-1" autofocus>{{ decision === 'approve' ? '批准本次云端处理？' : decision === 'reject' ? '驳回云端处理申请' : stopText(selected) + '？' }}</h2>
      <strong>{{ selected.name }} · 版本 {{ selected.versionNumber }} · {{ securityLevelNames[selected.securityLevel] }}</strong>
      <p>{{ selected.applicantName }} · {{ selected.reason }}</p>
      <p>申请截止时间为 {{ time(selected.expiresAt) }}。</p>
      <AiDisclosure v-if="decision === 'approve'" />
      <label v-else-if="decision === 'reject'">驳回原因<input v-model="note" maxlength="300" required :disabled="saving" placeholder="请说明申请人需要调整什么" /></label>
      <p v-else>停止后，旧的查找出处将失效，已发送的内容无法收回。需要时可以重新申请。</p>
      <div class="workflow-actions">
        <button type="button" class="secondary-button" :disabled="saving" @click="modal?.close()">取消</button>
        <button type="submit" class="primary-button" :disabled="saving || (decision === 'reject' && !note.trim())">
          {{ decision === 'approve' ? '确认批准' : decision === 'reject' ? '确认驳回' : '确认停止' }}
        </button>
        <span v-if="saving" role="status">正在提交…</span>
      </div>
    </form>
  </dialog>
</template>

<style scoped>
.ai-queue, .processing-decision { overflow-wrap: anywhere; }
.result-check { display: grid; min-width: 0; gap: .6rem; padding: 1rem; border-radius: 12px; background: var(--raised); }
.result-check summary { color: var(--muted); cursor: pointer; width: fit-content; padding-block: .3rem; }
.ai-queue button, .processing-decision button { min-height: 44px; }
.ai-queue ul { margin: 0; padding: 0; list-style: none; }
.ai-queue li { padding-block: 1rem; border-block-start: 1px solid var(--border); }
.ai-queue li, .processing-decision form { display: grid; gap: .75rem; min-width: 0; }
.ai-queue p, .processing-decision :is(h2, p) { margin: 0; line-height: 1.6; }
.row-title { display: flex; flex-wrap: wrap; justify-content: space-between; gap: .5rem 1rem; }
.processing-decision { width: min(35rem, 94vw); max-height: 90dvh; overflow: auto; }
.processing-decision :is(label, input) { min-width: 0; width: 100%; }
</style>
