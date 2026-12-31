<script setup lang="ts">
/**
 * 侧栏提醒只在当前会话内存在。摘要只轮询数量，面板打开才读取文件名。
 * 点击后交给工作台切换到真实的文件、申请或审批页，最终访问权限由业务接口判断。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api, type Profile } from '../api/workflow'
import { displayTime } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'
import WorkspaceGlyph from './WorkspaceGlyph.vue'

const props = defineProps<{ profile: Profile }>()
const emit = defineEmits<{ sessionExpired: [], follow: [target: string], notices: [count: number] }>()
const kinds = {
  VIEW_ENDING: '查看权限到期', DOWNLOAD_ENDING: '下载权限到期', BOTH_ENDING: '查看和下载权限到期',
  APPROVED: '申请已批准', REJECTED: '申请已驳回', GRANTED: '已获限时授权',
}
type Notice = { kind: keyof typeof kinds, fileId: string, name: string, requestId: string | null, at: string }
/** 未提交交接只在提醒中计数，由申请页按需读取，不能混入授权或审批历史。 */
interface Dashboard {
  asOf: string
  pendingReviews: number
  pendingAiReviews: number
  pendingDestructions: number
  pendingFileReviews: number   // 待我审批的机密分享、降密申请
  receivedShares: number       // 本人当前仍可领取，不包含已过期或他人邀请
  reviewUpdates: number        // 近七天本人的分享及降密申请结果
  availableRequests: number
  expiringFiles: number
  recentUpdates: number
  expiring: Notice[]
  updates: Notice[]
}
// 到期范围只有三天，结果最多七天。省略年份以免窄屏单独折出分钟，年份保留在完整可读时间里。
const shortTime = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai',
  month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const compact = (value: string) => shortTime.format(new Date(value))
const dialog = ref<HTMLDialogElement>()
const expanded = ref(false)
const personal = computed(() => props.profile.menus.includes('FILES') && props.profile.permissions.includes('MANAGE_FILES'))
const shareMenu = computed(() => props.profile.menus.includes('SHARES'))
const canReceive = computed(() => props.profile.permissions.includes('MANAGE_FILES') && (shareMenu.value || personal.value))
// 隐藏分享菜单的岗位仍可从文件协作区办理。收到的邀请本身不能替代一次领取动作。
const received = computed(() => canReceive.value ? data.value?.receivedShares ?? 0 : 0)
const results = computed(() => canReceive.value ? data.value?.reviewUpdates ?? 0 : 0)
const sharePage = (tab: 'reviews' | 'received') => (shareMenu.value ? '/shares' : '/employee') + '?tab=' + tab
const reviewer = computed(() => props.profile.menus.includes('APPROVALS') && props.profile.permissions.includes('APPROVE_ACCESS'))
const { data, busy, error, read, clear } = useWorkspaceRead<Dashboard>(() => emit('sessionExpired'))
// 徽标只计仍需办理的事项和即将到期的文件。旧版响应没有新计数时不推断有任何可申请文件。
const available = computed(() => personal.value && props.profile.permissions.includes('REQUEST_ACCESS')
  ? data.value?.availableRequests ?? 0 : 0)
watch(data, snapshot => {
  if (snapshot) emit('notices', available.value)
})
const pendingAi = computed(() => reviewer.value ? data.value?.pendingAiReviews ?? 0 : 0)
const pendingDestruction = computed(() => reviewer.value ? data.value?.pendingDestructions ?? 0 : 0)
const pendingFiles = computed(() => reviewer.value ? data.value?.pendingFileReviews ?? 0 : 0)
const badge = computed(() => data.value ? (reviewer.value ? data.value.pendingReviews : 0)
  + (personal.value ? data.value.expiringFiles : 0) + available.value + pendingFiles.value + pendingAi.value + pendingDestruction.value + received.value : 0)
const label = computed(() => data.value
  ? [received.value > 0 && '收到的邀请 ' + received.value + ' 份', pendingFiles.value > 0 && '分享与密级待审 ' + pendingFiles.value + ' 份',
    pendingAi.value > 0 && '云端处理待审 ' + pendingAi.value + ' 份', pendingDestruction.value > 0 && '销毁待审 ' + pendingDestruction.value + ' 份',
    results.value > 0 && '分享与密级结果 ' + results.value + ' 份', available.value > 0 && '可申请的文件 ' + available.value + ' 份', reviewer.value && '待我审批 ' + data.value.pendingReviews + ' 份', personal.value && '即将到期 ' + data.value.expiringFiles + ' 份',
    personal.value && '近期更新 ' + data.value.recentUpdates + ' 份'].filter(Boolean).join('，') : '协作提醒')
const sections = computed(() => data.value ? [
  { title: '72 小时内到期', count: data.value.expiringFiles, items: data.value.expiring, icon: 'clock' },
  { title: '近 7 天的结果', count: data.value.recentUpdates, items: data.value.updates, icon: 'changes' },
] : [])

/** 读取器会中止上一批请求。页面隐藏时也清空数据，避免切换账号后显示历史标题。 */
function refresh() { load(false) }
function load(background: boolean) {
  if (document.hidden) { clear(); return }
  const view = expanded.value ? 'DETAIL' : 'SUMMARY'
  void read(signal => api<Dashboard>('/dashboard?view=' + view, { signal }), background)
}
function open() {
  dialog.value?.showModal()
  expanded.value = true
  refresh()
}
function closed() {
  if (dialog.value?.open) return
  expanded.value = false
  // 原生关闭会归还触发按钮的焦点。立即删除已加载的名称和编号，仅保留计数。
  if (busy.value) { refresh(); return }
  if (data.value) data.value = { ...data.value, expiring: [], updates: [] }
}
function follow(target: string) {
  dialog.value?.close()
  emit('follow', target)
}
function destination(item: Notice) {
  return item.requestId && item.kind === 'REJECTED'
    ? '/employee?tab=requests&request=' + encodeURIComponent(item.requestId)
    : '/files/' + encodeURIComponent(item.fileId)
}

let timer: number | undefined
watch(() => props.profile, refresh)
onMounted(() => {
  refresh()
  document.addEventListener('visibilitychange', refresh)
  window.addEventListener('focus', refresh)
  timer = window.setInterval(() => { if (!document.hidden && !busy.value) load(true) }, 60_000)
})
onBeforeUnmount(() => {
  window.clearInterval(timer)
  document.removeEventListener('visibilitychange', refresh)
  window.removeEventListener('focus', refresh)
})
defineExpose({ refresh })
</script>

<template>
  <button type="button" class="reminder-toggle" aria-label="协作提醒" :title="label" aria-haspopup="dialog"
    aria-controls="workspace-reminders" aria-describedby="reminder-counts" :aria-expanded="expanded" @click="open">
    <WorkspaceGlyph name="bell" :class="{ recent: data?.recentUpdates || results }" />
    <span v-if="badge" class="badge" aria-hidden="true">{{ badge > 99 ? '99+' : badge }}</span>
    <span id="reminder-counts" class="spoken">{{ label }}</span>
  </button>
  <dialog id="workspace-reminders" ref="dialog" aria-labelledby="reminder-title" class="item-dialog reminders"
    @keydown.esc.stop @close="closed">
    <header>
      <h2 id="reminder-title">协作提醒</h2>
      <button type="button" aria-label="刷新提醒" title="刷新提醒" :disabled="busy" @click="refresh"><WorkspaceGlyph name="refresh" /></button>
      <button type="button" aria-label="关闭提醒" title="关闭提醒" autofocus @click="dialog?.close()"><WorkspaceGlyph name="close" /></button>
    </header>
    <p v-if="error" role="alert">提醒加载失败。{{ error }}</p>
    <p v-else-if="busy && !data" role="status">正在核对最新进展…</p>
    <template v-else-if="data && expanded">
      <p class="observed">更新于 <time :datetime="data.asOf" :title="displayTime(data.asOf)">{{ compact(data.asOf) }}</time> · 上海时间</p>
      <button v-if="reviewer" type="button" class="review-row" @click="follow('/admin?status=PENDING')">
        <WorkspaceGlyph name="APPROVALS" />待我审批<strong>{{ data.pendingReviews }} 份</strong><WorkspaceGlyph name="chevron-right" />
      </button>
      <button v-if="pendingFiles" type="button" class="review-row" @click="follow('/admin?tab=file-reviews')">
        <WorkspaceGlyph name="APPROVALS" />分享与密级待审<strong>{{ pendingFiles }} 份</strong><WorkspaceGlyph name="chevron-right" />
      </button>
      <button v-if="pendingAi" type="button" class="review-row" @click="follow('/admin?tab=ai-reviews')">
        <WorkspaceGlyph name="APPROVALS" />云端处理待审<strong>{{ pendingAi }} 份</strong><WorkspaceGlyph name="chevron-right" />
      </button>
      <button v-if="pendingDestruction" type="button" class="review-row" @click="follow('/admin?tab=destruction')">
        <WorkspaceGlyph name="archive" />销毁待审<strong>{{ pendingDestruction }} 份</strong><WorkspaceGlyph name="chevron-right" />
      </button>
      <button v-if="received" type="button" class="review-row" @click="follow(sharePage('received'))">
        <WorkspaceGlyph name="received" />收到的邀请<strong>{{ received }} 份</strong><WorkspaceGlyph name="chevron-right" />
      </button>
      <button v-if="results" type="button" class="review-row" @click="follow(sharePage('reviews') + '&amp;results=recent')">
        <WorkspaceGlyph name="changes" />分享与密级结果<strong>{{ results }} 份</strong><WorkspaceGlyph name="chevron-right" />
      </button>
      <p v-if="canReceive && !personal && !received && !results" class="empty">暂无可领取的邀请或近期审批结果。</p>
      <template v-if="personal">
        <button v-if="available" type="button" class="review-row" @click="follow('/employee?tab=requests')">
          <WorkspaceGlyph name="received" />可申请的文件<strong>{{ available }} 份</strong><WorkspaceGlyph name="chevron-right" />
        </button>
        <p v-if="!available && !received && !results && !data.recentUpdates && !data.expiringFiles" class="empty">暂无即将到期的授权或近期申请结果。</p>
        <template v-for="group in sections" :key="group.icon">
          <section v-if="group.count" :aria-label="group.title">
            <h3><WorkspaceGlyph :name="group.icon" />{{ group.title }}<small>{{ group.count }} 份</small></h3>
            <button v-for="item in group.items" :key="item.fileId" type="button" class="notice-link" @click="follow(destination(item))">
              <span>{{ item.name }}<small>{{ kinds[item.kind] }} · <time :datetime="item.at" :title="displayTime(item.at)">{{ compact(item.at) }}</time></small></span>
              <WorkspaceGlyph name="chevron-right" />
            </button>
            <p v-if="group.count > group.items.length">仅显示{{ group.icon === 'clock' ? '最早到期' : '最近更新' }}的 5 份</p>
          </section>
        </template>
        <footer>
          <button type="button" @click="follow('/employee?scope=SHARED')">授权给我的</button>
          <button type="button" @click="follow('/employee?tab=requests')">我的申请</button>
        </footer>
      </template>
    </template>
  </dialog>
</template>

<style scoped>
.reminder-toggle, .reminders button {
  display: flex; align-items: center; justify-content: center; gap: 8px; min-width: 44px; min-height: 44px;
  padding: 0; border: 0; border-radius: 9px; background: transparent; color: var(--muted); font: inherit;
}
.reminder-toggle { position: absolute; right: 0; top: -5px; }
.reminder-toggle:hover, .reminders button:hover:not(:disabled) { background: var(--raised); color: var(--text); }
.reminder-toggle .workspace-glyph, .reminders .workspace-glyph { width: 19px; height: 19px; flex: none; }
.reminder-toggle .recent { color: var(--accent); }
.badge {
  position: absolute; top: 1px; right: 0; border: 2px solid var(--sidebar); border-radius: 12px; padding: 0 4px;
  background: var(--accent); color: var(--canvas); font: 700 .7rem/1.05rem system-ui; min-width: 1.05rem;
}
.spoken { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
.reminders { width: min(33rem, calc(100vw - 24px)); padding-block: 14px; overscroll-behavior: contain; }
.reminders header, .reminders h3, .reminders footer { display: flex; align-items: center; gap: 6px; }
.reminders h2 { margin: 0 auto 0 0; font-size: 1.18rem; }
.reminders h3 { margin: 18px 0 5px; color: var(--muted); font-size: .9rem; }
.reminders h3 small, .review-row strong { margin-left: auto; font-variant-numeric: tabular-nums; }
.reminders p, .reminders small { color: var(--muted); font-size: .82rem; line-height: 1.6; font-weight: 400; }
.reminders p[role=alert] { color: var(--danger); }
.reminders time { white-space: nowrap; }
.reminders .observed { margin: 0 0 14px; }
.reminders .empty { padding: 20px 0; text-align: center; }
.review-row strong { white-space: nowrap; }
.reminders .review-row { margin-bottom: 6px; min-height: 44px; width: 100%; padding: 0 12px; background: var(--accent-bg); color: var(--accent); }
.reminders .notice-link {
  width: 100%; padding: 10px 6px; justify-content: space-between; border-radius: 4px; color: var(--text);
  border-bottom: 1px solid var(--border); text-align: left; font-size: .92rem;
}
.notice-link span { min-width: 0; overflow-wrap: anywhere; }
.notice-link small { display: block; margin-top: 3px; }
.reminders footer { flex-wrap: wrap; justify-content: flex-end; margin-top: 12px; }
.reminders footer button { color: var(--link); font-size: .88rem; padding-inline: 8px; }
@media (max-width: 730px) { .reminder-toggle { position: relative; top: 0; margin-left: auto; flex: none; } }
</style>
