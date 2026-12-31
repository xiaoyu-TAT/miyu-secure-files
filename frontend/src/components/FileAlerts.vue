<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, ApiError, errorMessage, patchJson } from '../api/workflow'
import type { AlertState, Page, Profile, SecurityAlert } from '../api/workflow'
import { useWorkspaceRead } from './workspaceRead'
import { displayTime } from './workflowLabels'
import PaginationControls from './PaginationControls.vue'

/**
 * 告警队列只读业务编号、检测原因和处置记录。只有同时有两项权限时才能在详情内按版本提交处置。
 * 禁止根据能否查看告警推断文件下载权限，也不在此提供原件入口。
 */
const props = defineProps<{ profile: Profile }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const expired = () => emit('sessionExpired')
// 服务端已拒绝处置时，刷新列表不代表取回了权限。重新载入页面取得新身份前保持只读。
const denied = ref(false)
const canHandle = computed(() => !denied.value && props.profile.permissions.includes('MANAGE_ROLES') && props.profile.permissions.includes('VIEW_AUDIT'))
const canTrace = computed(() => props.profile.menus.includes('AUDIT_EVENTS') && props.profile.permissions.includes('VIEW_AUDIT'))
const { data, busy, error, read } = useWorkspaceRead<Page<SecurityAlert>>(expired)
const { data: detail, error: detailError, busy: opening, read: readDetail, clear } = useWorkspaceRead<SecurityAlert>(expired)
const states = { OPEN: '待处理', IN_PROGRESS: '处理中', RESOLVED: '已解决', IGNORED: '已忽略' }
const risks: Record<string, string> = { MEDIUM: '中风险', HIGH: '高风险', LOW: '低风险', CRITICAL: '严重' }
const selected = ref('')
const state = ref<AlertState | ''>('')
const risk = ref('')
const outcome = ref<Exclude<AlertState, 'OPEN'>>('IN_PROGRESS')
const explanation = ref('')
const problem = ref('')
const receipt = ref('')
const saving = ref(false)

function close() {
  clear()
  selected.value = explanation.value = problem.value = ''
}
async function load(page = 1) {
  close()
  return read(async signal => {
    const params = new URLSearchParams({ size: '20', page: String(page) })
    if (state.value) params.set('status', state.value)
    if (risk.value) params.set('risk', risk.value)
    const current = await api<Page<SecurityAlert>>('/security-alerts?' + params, { signal })
    if (page > 1 && !current.items.length) {
      params.set('page', String(Math.max(1, Math.ceil(current.total / current.size))))
      return api<Page<SecurityAlert>>('/security-alerts?' + params, { signal })
    }
    return current
  })
}
onMounted(() => load())
async function open(id: string) {
  close()
  receipt.value = ''
  selected.value = id
  const latest = await readDetail(signal => api<SecurityAlert>('/security-alerts/' + id, { signal }))
  if (latest) {
    // 详情比列表新，尤其是版本冲突后。用同一条记录更新标题和计数，防止同时出现“待处理”和“已解决”。
    // 保留当前页和原位置，筛选范围及总数仍在下次查询时由服务端重算。
    if (data.value) data.value = { ...data.value, items: data.value.items.map(item => item.id === latest.id ? latest : item) }
    outcome.value = latest.status === 'IN_PROGRESS' ? 'RESOLVED' : 'IN_PROGRESS'
  }
}
async function save() {
  const item = detail.value
  if (!canHandle.value || !item || saving.value || !explanation.value.trim()) return
  saving.value = true
  receipt.value = problem.value = ''
  try {
    const result = await patchJson<SecurityAlert>('/security-alerts/' + item.id, {
      status: outcome.value, resolution: explanation.value.trim(), revision: item.revision,
    })
    receipt.value = '告警已更新为“' + states[result.status] + '”。本次操作没有改变文件状态。'
    await load(data.value?.page)
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 401) return expired()
    if (cause instanceof ApiError && cause.status === 403) {
      denied.value = true
      await load()
      return
    }
    if (cause instanceof ApiError && cause.status === 409) {
      // 陈旧的处置草稿不能自动覆盖新的检测或处理结果。
      await open(item.id)
      problem.value = '记录已更新。请核对最新发生次数和处理结果后再操作。'
    } else {
      clear()
      problem.value = errorMessage(cause) + ' 请重新读取记录再核对。'
    }
  } finally { saving.value = false }
}
</script>

<template>
  <header class="page-intro">
    <h1>文件告警</h1>
    <p>批量下载需要核对用途。关闭告警不会解除隔离。修复原件后，请文件管理者复查对应版本。</p>
  </header>
  <section class="panel workflow-panel alert-panel" aria-labelledby="alerts-heading">
    <div class="panel-heading">
      <h2 id="alerts-heading">校验与存储故障</h2>
      <span v-if="data">{{ data.total }} 条 · {{ canHandle ? '可记录处置' : '仅可查看' }}</span>
    </div>
    <div class="workflow-actions alert-filters">
      <label>处理状态<select v-model="state" :disabled="saving" @change="load()">
        <option value="">全部状态</option>
        <option v-for="(label, code) in states" :key="code" :value="code">{{ label }}</option>
      </select></label>
      <label>风险等级<select v-model="risk" :disabled="saving" @change="load()">
        <option value="">全部风险</option><option value="HIGH">高风险</option><option value="MEDIUM">中风险</option>
      </select></label>
      <button class="secondary-button" :disabled="saving || busy" @click="load(data?.page)">刷新告警</button>
    </div>
    <p v-if="busy" role="status">正在读取告警…</p>
    <p v-if="error" role="alert" class="notice">{{ error }}</p>
    <p v-if="denied" role="alert" class="notice">当前账号无权保存处置。请刷新页面核对权限。</p>
    <p v-if="receipt" role="status" class="success-notice">{{ receipt }}</p>
    <template v-if="data">
      <ul class="workflow-list alerts" v-if="data.items.length">
        <li v-for="item in data.items" :key="item.id">
          <div class="headline">
            <div :id="'alert-summary-' + item.id">
              <strong>{{ item.title }}</strong>
              <p class="alert-state"><span :class="item.status">{{ states[item.status] }}</span>
                <span>{{ risks[item.risk] }}</span>发生 {{ item.occurrences }} 次</p>
              <time :datetime="item.latestAt">最近发生 {{ displayTime(item.latestAt) }}</time>
            </div>
            <button class="secondary-button" :disabled="saving" :aria-expanded="selected === item.id"
              :aria-describedby="'alert-summary-' + item.id"
              @click="selected === item.id ? close() : open(item.id)">{{ selected === item.id ? '收起' : '查看记录' }}</button>
          </div>
          <p class="notice" v-if="state && state !== item.status">状态已变化。刷新告警后，列表将按当前条件重新筛选。</p>
          <div v-if="selected === item.id" class="alert-detail">
            <p v-if="opening" role="status">正在核对状态…</p>
            <p v-if="detailError || problem" class="notice" role="alert">{{ detailError || problem }}
              <button v-if="!detail" class="secondary-button" @click="open(item.id)">重新读取记录</button>
            </p>
            <template v-if="detail">
              <!-- 描述是告警发生时的检测提示。此接口不读取当前原件，不能从“已解决”推断该版本已能下载。 -->
              <template v-if="detail.type === 'DOWNLOAD_VOLUME'">
                <p><strong>同一账号在 {{ (detail.windowSeconds ?? 0) / 60 }} 分钟内触发了 {{ detail.downloadCount }} 次下载</strong></p>
                <p>请核对该时段的下载记录和工作用途。系统已准备好返回文件，无法确认对方是否保存。账号权限没有自动改变。</p>
              </template>
              <p v-else>当时的提示 · {{ detail.description }}</p>
              <dl>
                <dt>首次发生</dt><dd>{{ displayTime(detail.occurredAt) }}</dd>
                <template v-if="detail.handledAt">
                  <dt>处理时间</dt><dd>{{ displayTime(detail.handledAt) }}</dd>
                  <dt>处理说明</dt><dd>{{ detail.resolution }}</dd>
                </template>
              </dl>
              <div class="trace">
                <details>
                  <summary>技术详情</summary>
                  <dl>
                    <template v-if="detail.downloadActorId"><dt>下载账号</dt><dd><code>{{ detail.downloadActorId }}</code></dd></template>
                    <dt>告警编号</dt><dd><code>{{ detail.id }}</code></dd>
                    <dt>文件编号</dt><dd><code>{{ detail.fileId }}</code></dd>
                    <dt>版本编号</dt><dd><code>{{ detail.versionId }}</code></dd>
                    <template v-if="detail.checkId"><dt>校验任务</dt><dd><code>{{ detail.checkId }}</code></dd></template>
                    <template v-if="detail.handledBy"><dt>经办账号</dt><dd><code>{{ detail.handledBy }}</code></dd></template>
                  </dl>
                </details>
                <RouterLink v-if="canTrace" :to="{ path: '/auditor', hash: '#alert=' + detail.id }">查看关联审计事件</RouterLink>
              </div>
              <form v-if="canHandle && ['OPEN', 'IN_PROGRESS'].includes(detail.status)" @submit.prevent="save">
                <label>处理结果<select v-model="outcome" :disabled="saving">
                  <option value="IN_PROGRESS">受理并跟进</option><option value="RESOLVED">标为已解决</option><option value="IGNORED">标为已忽略</option>
                </select></label>
                <label>处理说明<textarea v-model="explanation" :disabled="saving" required maxlength="500" rows="2"
                  aria-describedby="resolution-hint" /></label>
                <small id="resolution-hint">最多 500 个字符。请勿填写文件内容、密码或分享链接。</small>
                <p class="notice" v-if="outcome !== 'IN_PROGRESS' && detail.type === 'DOWNLOAD_VOLUME'">保存后这条告警将关闭，处理记录不可更改。请先核对下载用途。</p>
                <p class="notice" v-else-if="outcome !== 'IN_PROGRESS'">保存后这条告警将关闭，处理记录不可更改。关闭告警不会解除文件隔离。已隔离的版本须复查通过后才能使用。</p>
                <button class="primary-button" :disabled="saving || !explanation.trim()">保存处置</button>
              </form>
            </template>
          </div>
        </li>
      </ul>
      <p v-else>当前条件下没有文件告警。</p>
      <PaginationControls :page="data.page" :size="data.size" :busy="busy || saving" :total="data.total" @change="load" />
    </template>
  </section>
</template>

<style scoped>
.alert-panel { container-type: inline-size; grid-template-columns: minmax(0, 1fr); }
.panel-heading { display: flex; flex-wrap: wrap; gap: 12px; align-items: baseline; }
.panel-heading span, .headline time, .alert-state { font-size: .82rem; color: var(--muted); }
.alert-filters label { min-width: 7rem; }
.alerts li, .alert-detail { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; overflow-wrap: anywhere; }
.headline { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8px; align-items: start; }
.alert-state { display: flex; flex-wrap: wrap; gap: 0 12px; margin-top: 5px; }
.alert-state .OPEN { color: var(--amber); }
.alert-state .IN_PROGRESS { color: var(--blue); }
.alert-state .RESOLVED { color: var(--success); }
.alerts dl { display: grid; grid-template-columns: 5em minmax(0, 1fr); gap: 7px; margin: 0; font-size: .87rem; }
.alerts dt { color: var(--muted); }
.alerts dd { margin: 0; }
.trace { display: flex; flex-wrap: wrap; gap: 0 20px; align-items: baseline; font-size: .85rem; }
.trace summary, .trace a { display: inline-block; color: var(--link); cursor: pointer; padding-block: 7px; }
.trace summary { display: list-item; width: fit-content; }
.trace details[open] { width: 100%; }
.trace code { user-select: all; }
.alerts form { min-width: 0; grid-template-columns: minmax(0, 1fr); }
.alerts form small { margin-top: -8px; }
.alerts form button { justify-self: start; }
@container (max-width: 360px) {
  .alert-filters { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .alert-filters label { min-width: 0; }
  .alert-filters button { grid-column: 1 / -1; }
  /* 状态与最近时间横跨整行，超长标题独立折行，避免时间末尾挤进按钮下方。 */
  .headline > div { display: contents; }
  .headline { row-gap: 3px; align-items: center; }
  .headline time { grid-column: 1 / -1; }
  .headline .alert-state { margin: 0; gap: 0 8px; }
  .headline button { grid-column: 2; grid-row: 1 / 3; padding-inline: 9px; }
  .trace summary, .trace a { min-height: 44px; padding-block: 11px; }
  .trace dl { grid-template-columns: minmax(0, 1fr); gap: 2px; }
  .trace dd + dt { margin-top: 6px; }
}
</style>
