<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, ApiError, errorMessage, patchJson } from '../api/workflow'
import type { AlertState, Page, Profile, SecurityAlert } from '../api/workflow'
import { useWorkspaceRead } from './workspaceRead'
import { displayTime } from './workflowLabels'
import PaginationControls from './PaginationControls.vue'

/**
 * 告警队列只读业务编号、检测原因和处置记录。管理员打开单条详情后才能按版本提交处置。
 * 禁止根据能否查看告警推断文件下载权限，也不在此提供原件入口。
 */
const props = defineProps<{ profile: Profile }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const expired = () => emit('sessionExpired')
const canHandle = computed(() => props.profile.permissions.includes('MANAGE_ROLES') && props.profile.permissions.includes('VIEW_AUDIT'))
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
  if (latest) outcome.value = latest.status === 'IN_PROGRESS' ? 'RESOLVED' : 'IN_PROGRESS'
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
    receipt.value = '告警已更新为“' + states[result.status] + '”。原件状态由复检确定。'
    await load(data.value?.page)
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 401) return expired()
    if (cause instanceof ApiError && cause.status === 403) { await load(); return }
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
    <p>{{ canHandle ? '核对故障并记录处置。修复原件后，由文件管理者发起复检。' : '可核对检测记录与处置结果。仅平台管理员可更改状态。' }}</p>
  </header>
  <section class="panel workflow-panel" aria-labelledby="alerts-heading">
    <div class="panel-heading"><h2 id="alerts-heading">校验与存储故障</h2><small v-if="data">{{ data.total }} 条</small></div>
    <div class="workflow-actions">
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
    <p v-if="receipt" role="status" class="success-notice">{{ receipt }}</p>
    <template v-if="data">
      <ul class="workflow-list alerts" v-if="data.items.length">
        <li v-for="item in data.items" :key="item.id">
          <div class="headline">
            <div>
              <strong>{{ item.title }}</strong> · {{ states[item.status] }}
              <small>{{ risks[item.risk] }} · 发生 {{ item.occurrences }} 次 · 最近 {{ displayTime(item.latestAt) }}</small>
            </div>
            <button class="secondary-button" :disabled="saving" :aria-expanded="selected === item.id"
              @click="selected === item.id ? close() : open(item.id)">{{ selected === item.id ? '收起' : '查看记录' }}</button>
          </div>
          <div v-if="selected === item.id" class="workflow-panel">
            <p v-if="opening" role="status">正在核对状态…</p>
            <p v-if="detailError || problem" class="notice" role="alert">{{ detailError || problem }}
              <button v-if="!detail" class="secondary-button" @click="open(item.id)">重新读取记录</button>
            </p>
            <template v-if="detail">
              <p>{{ detail.description }}</p>
              <dl>
                <dt>告警编号</dt><dd>{{ detail.id }}</dd>
                <dt>文件编号</dt><dd>{{ detail.fileId }}</dd>
                <dt>版本编号</dt><dd>{{ detail.versionId }}</dd>
                <template v-if="detail.checkId"><dt>校验任务</dt><dd>{{ detail.checkId }}</dd></template>
                <dt>首次发生</dt><dd>{{ displayTime(detail.occurredAt) }}</dd>
                <dt>最新状态</dt><dd>{{ states[detail.status] }} · 累计 {{ detail.occurrences }} 次</dd>
                <template v-if="detail.handledAt">
                  <dt>经办账号</dt><dd>{{ detail.handledBy }}</dd>
                  <dt>处理说明</dt><dd>{{ detail.resolution }} · {{ displayTime(detail.handledAt) }}</dd>
                </template>
              </dl>
              <RouterLink v-if="canTrace" :to="{ path: '/auditor', hash: '#alert=' + detail.id }">查看关联审计事件</RouterLink>
              <form v-if="canHandle && ['OPEN', 'IN_PROGRESS'].includes(detail.status)" class="workflow-panel" @submit.prevent="save">
                <label>处理结果<select v-model="outcome" :disabled="saving">
                  <option value="IN_PROGRESS">受理并跟进</option><option value="RESOLVED">标为已解决</option><option value="IGNORED">标为已忽略</option>
                </select></label>
                <label>处理说明<textarea v-model="explanation" :disabled="saving" required maxlength="500" rows="2" placeholder="记录核对与处理结果，请勿填写原件内容或凭据" /></label>
                <small v-if="outcome !== 'IN_PROGRESS'">提交后这条记录不可改写，原件仍需通过复检。</small>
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
.alerts li { display: grid; grid-template-columns: minmax(0, 1fr); gap: 14px; overflow-wrap: anywhere; }
.headline { display: flex; flex-wrap: wrap; gap: 10px; justify-content: space-between; align-items: center; }
.headline small { display: block; margin-top: 6px; }
.alerts dl { display: grid; grid-template-columns: 5em 1fr; gap: 7px; font-size: .87rem; }
.alerts dt { color: var(--muted); }
.alerts dd { margin: 0; }
.alerts form button { justify-self: start; }
</style>
