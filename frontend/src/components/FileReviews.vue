<script setup lang="ts">
/**
 * 企业文件审批。此队列只包含机密分享、降密申请，不与访问授权混用。
 * 列表按负责人实时资格筛选。每次只能展开一笔决定，切换账号或路由即取消加载并丢弃草稿。
 */
import { nextTick, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { ApiError, isBusinessId, securityLevelNames, type Page } from '../api/workflow'
import { listFileReviews, type FileReview } from '../api/shareReviews'
import { decideReview, readDecision, sameReview, type Decision, type ReviewReference } from '../api/reviewDecision'
import { displayTime, memberLabel } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import PaginationControls from './PaginationControls.vue'

const props = defineProps<{ accountId: string }>()
const emit = defineEmits<{ sessionExpired: []; decided: [] }>()
const { data, busy, error, read } = useWorkspaceRead<Page<FileReview>>(() => emit('sessionExpired'))
const page = ref(1)
const size = 5
const active = ref<{ item: FileReview; decision: Decision }>()
const comment = ref('')
const saving = ref(false)
const receipt = ref('')
const warning = ref('')
const focusTarget = ref<HTMLElement>()
const lifetime = new AbortController()
const checking = ref('')
const timed = (signal = lifetime.signal) => AbortSignal.any([signal, AbortSignal.timeout(15_000)])

// 待审队列会换页，也可能在本人完成审批后变空。核对入口必须独立于队列，每笔分别保留。
type Outstanding = { item: FileReview | ReviewReference; message: string; noRecord: boolean }
const outstanding = reactive(new Map<string, Outstanding>())
const storageKey = 'miyu.pendingFileDecisions.' + props.accountId
const unknown = '暂时无法确认审批结果。请先核对，避免重复提交。'
try {
  const saved = JSON.parse(sessionStorage.getItem(storageKey) ?? '[]')
  if (Array.isArray(saved)) for (const row of saved) {
    if (isBusinessId(row?.id) && isBusinessId(row.fileId) && isBusinessId(row.versionId)) {
      const item = { id: row.id, fileId: row.fileId, versionId: row.versionId }
      outstanding.set(item.id, { item, message: unknown, noRecord: false })
    }
  }
} catch { /* 浏览器禁用存储时，仍可在本页逐笔核对。 */ }

/** 先标记再提交，避免请求尚在途时离开页面就丢失入口。只记当前账号的编号，不保存审批内容。 */
function remember(inFlight?: FileReview) {
  const items: ReviewReference[] = Array.from(outstanding.values(), entry => entry.item)
  if (inFlight) items.push(inFlight)
  try {
    if (items.length) sessionStorage.setItem(storageKey, JSON.stringify(
      items.map(({ id, fileId, versionId }) => ({ id, fileId, versionId })),
    ))
    else sessionStorage.removeItem(storageKey)
  } catch { /* 继续使用内存状态。 */ }
}

/** 收件人和申请人不得决定本单。服务端重复核对该范围和收件人实际可用的入口。 */
async function reload(next = page.value) {
  if (saving.value || checking.value) return
  active.value = undefined
  comment.value = ''
  const result = await read(async signal => {
    const result = await listFileReviews('PENDING', next, size, timed(signal)).catch(failure => {
      // 读取失败不能用旧行继续审批，也不把浏览器的英文网络异常或网关 HTML 展示给负责人。
      if (failure instanceof ApiError && failure.status === 401) throw failure
      throw new Error('暂时无法读取待审申请，请稍后重试。')
    })
    if (result.items.some(r => r.applicant.id === props.accountId || r.invitees.some(person => person.id === props.accountId))) {
      throw new Error('审批范围已变化，请刷新工作台。')
    }
    return result
  })
  if (!result) return
  page.value = next
  // 末页批完最后一条后，回退到仍然存在的最后一页，避免误报整个队列清空。
  if (next > 1 && !result.items.length) await reload(Math.max(1, Math.ceil(result.total / size)))
}

function refreshReminder() {
  if (saving.value || checking.value || active.value) return
  void reload(1)
}

const scope = (item: FileReview) => item.permission === 'DOWNLOAD' ? '允许下载' : '仅限预览'
const purpose = (item: FileReview) => item.kind === 'SHARE' ? '机密分享' : '降低密级'
function begin(item: FileReview, decision: Decision) {
  if (saving.value || busy.value || checking.value || active.value || outstanding.has(item.id)) return
  receipt.value = warning.value = comment.value = ''
  active.value = { item, decision }
  void nextTick(() => document.getElementById('decision-' + item.id)?.focus())
}

async function submit() {
  const selected = active.value
  if (!selected || saving.value || busy.value || (selected.decision === 'REJECT' && !comment.value.trim())) return
  const { item, decision } = selected
  const signal = timed()
  saving.value = true
  remember(item)
  warning.value = receipt.value = ''
  try {
    const result = await decideReview(item, decision, comment.value, signal)
    if (lifetime.signal.aborted) return
    signal.throwIfAborted()
    if (result.status === 'REJECTED') receipt.value = '已驳回，申请人可在申请记录里查看原因。'
    else if (result.kind === 'SHARE') receipt.value = '已批准分享，' + result.invitees.length + ' 位收件人可在站内领取。' + scope(result) + '。'
    else receipt.value = '密级已调整为“' + securityLevelNames[result.targetLevel!] + '”。原先终止的邀请不会恢复。'
  } catch (failure) {
    // 离开工作台后不得覆写旧账号的状态。单次超时则仍停留在当前页，必须给出核对入口。
    if (lifetime.signal.aborted) return
    if (failure instanceof ApiError && failure.status === 401) { emit('sessionExpired'); return }
    if (failure instanceof ApiError && [403, 404, 409].includes(failure.status)) {
      warning.value = '无法按上次看到的内容处理，申请状态或审批权限已变化。请核对最新队列。'
    } else if (failure instanceof ApiError && [400, 422].includes(failure.status)) {
      warning.value = '审批没有提交，请核对申请和填写的意见。'
    } else {
      // 断线、超时、服务器异常和回执不符均不重发。只读刷新不能单独解除本行的审批限制。
      outstanding.set(item.id, { item, message: unknown, noRecord: false })
    }
  } finally {
    saving.value = false
    if (!lifetime.signal.aborted) remember()
  }
  if (lifetime.signal.aborted) return
  if (!outstanding.has(item.id)) emit('decided')
  await reload()
  if (!lifetime.signal.aborted) focusTarget.value?.focus()
}

/** 独立核对本人历史。只显示已记录的决定，不推断本次网络请求成功或邀请现在仍可领取。 */
async function checkResult(entry: Outstanding) {
  const { item } = entry
  if (checking.value || saving.value || active.value || busy.value || !outstanding.has(item.id)) return
  checking.value = item.id
  entry.noRecord = false
  receipt.value = warning.value = ''
  const signal = timed()
  try {
    const result = await readDecision(item, signal)
    if (lifetime.signal.aborted) return
    signal.throwIfAborted()
    if (result) {
      const decision = result.status === 'APPROVED' ? '已批准' : '已驳回'
      receipt.value = '你的审批记录显示，' + purpose(result) + '申请' + decision + '。' +
        displayTime(result.decidedAt!) + '（上海时间）'
      outstanding.delete(item.id)
      remember()
      emit('decided')
    } else {
      // 空页也可能是原请求尚在处理，不能透露或猜测其他负责人的操作。
      entry.message = '暂未查到你的审批记录。请稍后再核对。'
      entry.noRecord = true
    }
  } catch (failure) {
    if (lifetime.signal.aborted) return
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    else entry.message = '暂时无法核对这份申请。请稍后再试。'
    return
  } finally {
    checking.value = ''
  }
  // 无论查到决定还是空页都要重新取待审列表。读取失败时列表清空，核对入口仍在。
  await reload()
  if (!lifetime.signal.aborted) focusTarget.value?.focus()
}

/** 只有本人查无决定且新队列中仍有完全相同的申请时，才允许主管重新打开一份空白确认。 */
function canReconsider(item: FileReview) {
  const entry = outstanding.get(item.id)
  return entry?.noRecord && sameReview(entry.item, item) && data.value?.items.includes(item)
}

async function reconsider(item: FileReview) {
  if (busy.value || checking.value || saving.value || active.value || !canReconsider(item)) return
  outstanding.delete(item.id)
  remember()
  await nextTick()
  if (!lifetime.signal.aborted) document.getElementById('file-review-' + item.id)?.focus()
}
onMounted(refreshReminder)
onBeforeUnmount(() => lifetime.abort())
defineExpose({ refreshReminder })
</script>

<template>
  <header class="page-intro file-approval-head">
    <h1>分享与密级审批</h1>
    <button type="button" class="secondary-button" :disabled="busy || saving || !!checking || !!active" @click="reload()">
      <WorkspaceGlyph name="refresh" />刷新队列
    </button>
    <p>核对用途和操作范围。<RouterLink to="/admin">处理文件访问申请</RouterLink></p>
  </header>
  <section ref="focusTarget" tabindex="-1" class="panel workflow-panel file-reviews" aria-label="待我处理的文件审批">
    <p v-if="receipt" class="success-notice" role="status">{{ receipt }}</p>
    <p v-if="warning" class="notice" role="alert">{{ warning }}</p>
    <div v-for="[id, entry] in outstanding" :key="id" class="decision result-check">
      <p v-if="checking === id" role="status">正在核对你的审批记录…</p>
      <p v-else role="alert">{{ entry.message }}</p>
      <details><summary>申请编号 …{{ id.slice(-6) }}</summary><code>{{ id }}</code></details>
      <div class="choice">
        <button type="button" class="secondary-button" :disabled="busy || saving || !!checking || !!active"
          @click="checkResult(entry)">核对本次结果</button>
      </div>
    </div>
    <p v-if="busy" role="status">正在核对待审申请…</p>
    <p v-else-if="error" role="alert" class="notice">{{ error }} <button class="secondary-button" @click="reload()">重试</button></p>
    <template v-else-if="data">
      <p v-if="!data.items.length">目前没有待你处理的机密分享或降密申请。</p>
      <article v-for="item in data.items" :key="item.id" :aria-labelledby="'file-review-' + item.id">
        <div class="review-meta"><span>{{ purpose(item) }}</span><time :datetime="item.createdAt">{{ displayTime(item.createdAt) }}</time></div>
        <h2 :id="'file-review-' + item.id" tabindex="-1">{{ item.fileName }} <small>第 {{ item.versionNumber }} 版</small></h2>
        <dl>
          <dt>申请人</dt><dd>{{ memberLabel(item.applicant) }}</dd>
          <dt>{{ item.kind === 'SHARE' ? '用途' : '降密原因' }}</dt><dd class="reason">{{ item.reason }}</dd>
          <template v-if="item.kind === 'SHARE'">
            <dt>收件人</dt><dd>{{ item.invitees.map(memberLabel).join('、') }}</dd>
            <dt>可用操作</dt><dd><strong>{{ scope(item) }}</strong> · {{ item.passwordRequired ? '需口令' : '无需口令' }}
              <template v-if="item.permission === 'PREVIEW'"> · {{ item.watermark ? '加水印' : '无水印' }}</template></dd>
            <dt>领取次数</dt><dd>{{ item.maxAccessCount ? '所有收件人合计 ' + item.maxAccessCount + ' 次' : '有效期内不限次数' }}</dd>
            <dt>截止时间</dt><dd>{{ displayTime(item.expiresAt!) }}（上海时间）</dd>
          </template>
          <template v-else-if="item.targetLevel">
            <dt>密级变化</dt><dd><strong>{{ securityLevelNames[item.securityLevel] }} → {{ securityLevelNames[item.targetLevel] }}</strong></dd>
          </template>
        </dl>
        <details><summary>申请编号</summary><code>{{ item.id }}</code></details>
        <form v-if="active?.item.id === item.id" class="decision" @submit.prevent="submit">
          <p v-if="active.decision === 'REJECT'">申请人将收到驳回原因。此次申请不会生效。</p>
          <p v-else-if="item.kind === 'SHARE'">批准后仅向上列收件人发出邀请，原截止时间不顺延。</p>
          <p v-else>批准后立即降低此文件的密级。已终止的邀请不会恢复。</p>
          <label>{{ active.decision === 'REJECT' ? '驳回原因（必填）' : '审批意见（选填）' }}
            <textarea :id="'decision-' + item.id" v-model="comment" rows="2" maxlength="500" :disabled="saving"
              :required="active.decision === 'REJECT'" placeholder="请勿填写口令或文件中的敏感信息"></textarea>
          </label>
          <div class="choice">
            <button class="primary-button" :disabled="saving || (active.decision === 'REJECT' && !comment.trim())">
              {{ active.decision === 'APPROVE' ? '确认批准' : '确认驳回' }}
            </button>
            <button type="button" class="secondary-button" :disabled="saving" @click="active = undefined; comment = ''">取消</button>
            <span v-if="saving" role="status">正在提交…</span>
          </div>
        </form>
        <div v-else-if="outstanding.has(item.id)" class="choice">
          <template v-if="canReconsider(item)">
            <span>这份申请仍在待审队列。</span>
            <button type="button" class="secondary-button" :disabled="!!checking || !!active" @click="reconsider(item)">重新确认</button>
          </template>
          <span v-else>审批结果待核对。</span>
        </div>
        <div v-else class="choice">
          <button type="button" class="primary-button" :disabled="!!active || !!checking" @click="begin(item, 'APPROVE')">批准{{ item.kind === 'SHARE' ? '分享' : '降密' }}</button>
          <button type="button" class="secondary-button" :disabled="!!active || !!checking" @click="begin(item, 'REJECT')">驳回</button>
        </div>
      </article>
      <PaginationControls v-if="data.total" :page="page" :size="size" :total="data.total" :busy="busy || saving || !!checking || !!active" @change="reload" />
    </template>
  </section>
</template>

<style scoped>
.file-approval-head, .choice, .review-meta { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.file-approval-head h1 { margin-right: auto; }
.file-approval-head p { width: 100%; }
.file-reviews { overflow-wrap: anywhere; }
article { padding-block: 20px; border-bottom: 1px solid var(--line); }
article:first-child { padding-top: 0; }
.review-meta { color: var(--muted); font-size: .85rem; }
.review-meta span { color: var(--accent); }
h2 { margin: 8px 0 14px; font-size: 1.12rem; }
small { color: var(--muted); font-weight: 400; white-space: nowrap; }
.result-check summary { font-size: .9rem; }
dl { display: grid; grid-template-columns: 5em minmax(0, 1fr); gap: 8px 12px; margin: 12px 0; }
dt, summary { color: var(--muted); }
dd { margin: 0; }
.reason { white-space: pre-wrap; }
summary { width: fit-content; cursor: pointer; padding: 8px 0; }
.choice { margin-top: 12px; }
.choice button { min-height: 44px; }
.decision { margin-top: 12px; background: var(--raised); padding: 16px; border-radius: 12px; }
.decision p { margin-top: 0; }
.decision label { display: grid; gap: 8px; }
.decision textarea { width: 100%; min-width: 0; resize: vertical; }
@media (max-width: 420px) {
  dl { grid-template-columns: 4em minmax(0,1fr); gap: 8px; }
  .decision { padding: 12px; }
}
</style>
