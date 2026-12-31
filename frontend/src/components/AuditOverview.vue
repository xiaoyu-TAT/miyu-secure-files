<script setup lang="ts">
import { computed, ref, onMounted } from 'vue'
import { api } from '../api/workflow'
import { useWorkspaceRead } from './workspaceRead'
import { displayRatio } from './workflowLabels'
import WorkspaceGlyph from './WorkspaceGlyph.vue'

/**
 * 七个上海自然日来自同一次服务端聚合。切换趋势图只改变展示口径，
 * 右侧分布始终以七日全部事件为分母，不能用分页日志或浏览器本地日期推算。
 */
const props = defineProps<{
  canOpenEvents: boolean;  // 能否进入事件检索页面
  canOpenDenied: boolean   // 能否进入拒绝事件专页
}>()
const emit = defineEmits<{ sessionExpired: [] }>()
type OutcomeKey = 'success' | 'denied' | 'failure'

/** 趋势图的一天，服务端会为没有事件的日期补零。 */
interface AuditDay {
  date: string;     // 上海自然日，作为图表横轴标签和明细查询条件
  success: number;  // 当天处理成功的事件数
  denied: number;   // 当天被拒绝的事件数
  failure: number   // 当天处理失败的事件数
}

/** 审计概览与当天指标共用同一次聚合响应，避免页面跨午夜时两处口径错位。 */
interface AuditSummary {
  timeZone: string;          // 服务端汇总所用的时区
  from: string;              // 统计首日，包含当天
  through: string;           // 统计末日，作为下方“今日”指标的日期
  days: AuditDay[]           // 按日期升序排列的七日数据
  todayOperations: number;   // 今日所有审计事件的数量
  activeActors: number;      // 今日去重后的操作账号数
  blockedOperations: number  // 今日被拒绝的事件数
}
// 同一组定义驱动趋势筛选、结果分布与明细跳转，按名称翻译后仍保留接口原码。
const outcomes: {
  key: OutcomeKey;  // 每日汇总记录中的字段名
  name: string;     // 图例上展示的中文结果
  code: string      // 进入明细时使用的结果代码
}[] = [
  { key: 'success', name: '成功', code: 'SUCCESS' },
  { key: 'denied', name: '已拒绝', code: 'DENIED' },
  { key: 'failure', name: '失败', code: 'FAILURE' },
]
const { data: summary, busy: loading, error: message, read } = useWorkspaceRead<AuditSummary>(() => emit('sessionExpired'))
const selected = ref<OutcomeKey | 'total'>('total')
const series = computed(() => outcomes.find(type => type.key === selected.value))
const count = new Intl.NumberFormat('zh-CN')
const days = computed(() => (summary.value?.days ?? []).map(day => {
  const total = day.success + day.denied + day.failure
  const value = selected.value === 'total' ? total : day[selected.value]
  return { ...day, total, value, link: eventLink(series.value?.code, day.date, day.date) }
}))
const total = computed(() => days.value.reduce((sum, day) => sum + day.total, 0))
const seriesTotal = computed(() => days.value.reduce((sum, day) => sum + day.value, 0))
// 任一天的计数过长时改用横条，给精确数字留出独立列。切换系列不改变方向。
const longLabels = computed(() => days.value.some(day => day.total >= 10_000))
// 单独查看拒绝或失败时重新计算刻度，即使成功事件比失败多几个数量级也能比较各日。
const peak = computed(() => Math.max(1, ...days.value.map(day => day.value)))
const results = computed(() => outcomes.map(type => ({
  ...type, value: days.value.reduce((sum, day) => sum + day[type.key], 0), link: eventLink(type.code),
})))
const today = computed(() => {
  const data = summary.value
  if (!data) return []
  const date = data.through
  return [
    { name: '今日事件', unit: '起', value: data.todayOperations, link: eventLink(undefined, date), label: '事件' },
    { name: '今日活跃账号', unit: '个', value: data.activeActors, title: '按今日审计事件中有记录的账号去重' },
    { name: '今日拒绝', unit: '起', value: data.blockedOperations, link: eventLink('DENIED', date), label: '拒绝事件', tone: 'denied' },
    { name: '今日失败', unit: '起', value: days.value.find(day => day.date === date)?.failure, link: eventLink('FAILURE', date), label: '失败事件', tone: 'failure' },
  ]
})

/** 拒绝专页和通用检索各自服从菜单设置。仅获概览时仍能切换系列，但没有任何明细链接。 */
function eventLink(outcome?: string, from = summary.value?.from, to = summary.value?.through) {
  const query = { from, to, outcome }
  if (outcome === 'DENIED' && props.canOpenDenied) return { path: '/audit/denied', query }
  if (props.canOpenEvents) return { path: '/auditor', query }
}

/** 零事件时占比没有定义。 */
function ratio(value: number) {
  return total.value ? displayRatio(value / total.value) : '—'
}

/** 挂载与手动刷新共用读取器。统计失败时显示错误，保留手动重试入口。 */
function load() {
  return read(signal => api<AuditSummary>('/audit-summary', { signal }))
}
onMounted(load)
</script>

<template>
  <header class="page-intro overview-heading">
    <h1>审计概览</h1>
    <button class="secondary-button" :disabled="loading" @click="load"><WorkspaceGlyph name="refresh" />刷新统计</button>
    <p v-if="summary">最近 7 天 · {{ summary.from }} 至 {{ summary.through }}<span>（上海时间）</span></p>
  </header>

  <p v-if="loading" class="panel overview-state" role="status">正在汇总审计事件…</p>
  <p v-else-if="message" class="notice" role="alert">无法读取审计概览。{{ message }}</p>
  <template v-else-if="summary">
    <section class="panel today-panel" aria-label="今日动态">
      <dl class="today-metrics" :class="{ 'wide-metrics': today.some(item => (item.value ?? 0) >= 10_000) }">
        <div v-for="item in today" :key="item.name">
          <dt :title="item.title">{{ item.name }}</dt>
          <dd :data-tone="item.value ? item.tone : undefined">
            <component :is="item.link && item.value != null ? 'RouterLink' : 'span'"
              v-bind="item.link && item.value != null ? { to: item.link, 'aria-label': '查看今日 ' + item.value + ' 起' + item.label } : {}">
              {{ item.value == null ? '—' : count.format(item.value) }} <small>{{ item.unit }}</small>
              <WorkspaceGlyph v-if="item.link && item.value != null" name="chevron-right" />
            </component>
          </dd>
        </div>
      </dl>
    </section>
    <div class="analytics-grid">
      <section class="panel activity-card" aria-labelledby="activity-title">
        <div class="chart-heading">
          <h2 id="activity-title">每日事件量</h2>
          <div class="series-switch" role="group" aria-label="按处理结果查看趋势">
            <button type="button" :aria-pressed="selected === 'total'" @click="selected = 'total'">全部</button>
            <button v-for="type in outcomes" :key="type.key" type="button" :aria-pressed="selected === type.key" @click="selected = type.key">
              <i :class="type.key" aria-hidden="true"></i>{{ type.name }}
            </button>
          </div>
        </div>
        <p class="total-count" role="status">近 7 天{{ series?.name ?? '共' }} <strong>{{ count.format(seriesTotal) }}</strong> 起</p>

        <p v-if="!total" class="chart-empty">这七天内没有审计事件。</p>
        <p v-else-if="!seriesTotal" class="chart-empty">这七天内没有「{{ series?.name }}」事件。</p>
        <div class="activity-plot" :class="{ 'empty-plot': !seriesTotal, 'wide-labels': longLabels }">
          <component
            :is="day.link ? 'RouterLink' : 'div'" v-for="day in days" :key="day.date"
            v-bind="day.link ? { to: day.link } : { role: 'img' }" class="day-column"
            :aria-label="day.date + '，' + (series ? series.name + ' ' + day.value + ' 起' : '共 ' + day.total + ' 起，成功 ' + day.success + ' 起，已拒绝 ' + day.denied + ' 起，失败 ' + day.failure + ' 起')"
            :title="day.date + ' · 成功 ' + day.success + ' / 已拒绝 ' + day.denied + ' / 失败 ' + day.failure"
          >
            <div class="bar-track" aria-hidden="true">
              <span class="bar-value">{{ count.format(day.value) }}</span>
              <div class="bar" :style="{ '--amount': (day.value / peak * 100) + '%' }">
                <i v-for="type in outcomes" :key="type.key" :class="type.key" :style="{ flexGrow: !series || type.key === selected ? day[type.key] : 0 }"></i>
              </div>
            </div>
            <time :datetime="day.date">{{ day.date.slice(5).replace('-', '/') }}</time>
          </component>
        </div>
        <p class="chart-hint" v-if="days[0]?.link">选择日期，查看当天{{ series?.name ?? '全部' }}事件。</p>
      </section>

      <section class="panel result-card" aria-labelledby="result-title">
        <div class="chart-heading"><h2 id="result-title">处理结果分布</h2><span>最近 7 天</span></div>
        <ul class="result-list">
          <li v-for="row in results" :key="row.key">
            <component :is="row.link ? 'RouterLink' : 'div'" class="result-row" v-bind="row.link ? { to: row.link } : {}">
              <span class="result-name">{{ row.name }} <small>{{ ratio(row.value) }}</small></span>
              <strong>{{ count.format(row.value) }} <small>起</small><WorkspaceGlyph v-if="row.link" name="chevron-right" /></strong>
              <span class="result-track" aria-hidden="true"><i :class="row.key" :style="{ width: (total ? row.value / total * 100 : 0) + '%' }"></i></span>
            </component>
          </li>
        </ul>
      </section>
    </div>
  </template>
</template>

<style scoped>
.overview-heading, .today-panel, .analytics-grid { font-variant-numeric: tabular-nums; }
.overview-heading { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; }
.overview-heading p { grid-column: 1 / -1; }
.overview-heading span { white-space: nowrap; }
.overview-state, .activity-card, .result-card { padding: 24px; }
.today-panel { container-type: inline-size; }
.today-metrics { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); margin: 20px 0; }
.today-metrics > div { padding-inline: 24px; }
.today-metrics > div + div { border-left: 1px solid var(--border); }
.today-metrics dt, .today-metrics small, .chart-heading span, .chart-hint, .result-row small { color: var(--muted); font-size: .8125rem; font-weight: 400; }
.today-metrics dd { margin: 4px 0 0; font-size: 1.875rem; line-height: 1.35; font-weight: 600; }
.today-metrics dd[data-tone="denied"] { color: var(--amber); }
.today-metrics dd[data-tone="failure"] { color: var(--danger); }
.today-metrics dd > *, .result-row strong { display: inline-flex; align-items: baseline; gap: 6px; flex-wrap: wrap; overflow-wrap: anywhere; }
.today-metrics a { display: flex; }
.today-metrics .workspace-glyph, .result-row .workspace-glyph { margin-left: auto; color: var(--quiet); }
.today-metrics a:hover .workspace-glyph, .result-row:hover .workspace-glyph { color: var(--accent); }
.analytics-grid { display: grid; grid-template-columns: minmax(0, 1.8fr) minmax(288px, 1fr); gap: 16px; }
.chart-heading { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; min-height: 38px; }
.chart-heading h2 { font-size: 1.0625rem; font-weight: 600; }
.series-switch { display: flex; align-items: center; gap: 2px; padding: 3px; background: var(--field); border: 1px solid var(--border); border-radius: 10px; }
.series-switch button { display: inline-flex; align-items: center; justify-content: center; gap: 6px; flex: 1 0 auto; min-height: 32px; padding: 0 12px; background: transparent; border-radius: 6px; color: var(--muted); font-size: .8125rem; border: none; cursor: pointer; }
.series-switch button[aria-pressed="true"], .series-switch button:hover { background: var(--raised); color: var(--text); }
.series-switch i { width: 8px; height: 8px; border-radius: 2px; }
.total-count, .chart-empty { margin-top: 12px; color: var(--muted); font-size: .875rem; }
.total-count strong { color: var(--text); font-weight: 600; }
.activity-plot { display: grid; grid-template-columns: repeat(7, minmax(0, 1fr)); margin-top: 36px; }
.day-column { min-width: 0; text-align: center; }
.bar-track {
  height: 184px; display: flex; flex-direction: column; justify-content: end; align-items: center;
  background: repeating-linear-gradient(to top, var(--border) 0 1px, transparent 1px 25%);
}
.bar { display: flex; flex-direction: column-reverse; width: min(49%, 42px); height: var(--amount); border-radius: 4px 4px 0 0; overflow: hidden; flex-shrink: 0; }
.bar i { flex-basis: 0; }
.bar-value { color: var(--text); font-size: .8125rem; line-height: 24px; white-space: nowrap; }
.day-column time { display: block; padding: 10px 0 6px; font-size: .75rem; color: var(--muted); }
a.day-column:hover, a.day-column:focus-visible, a.result-row:hover, a.result-row:focus-visible { background: var(--raised); border-radius: 6px; }
.empty-plot .bar-track { height: 60px; }
.wide-labels { grid-template-columns: minmax(0, 1fr); margin-top: 12px; }
.wide-labels .day-column { display: grid; grid-template-columns: auto 1fr 6.5rem; gap: 10px; align-items: center; }
.wide-labels time { grid-area: 1 / 1; padding-block: 9px; }
.wide-labels .bar-track { display: contents; }
.wide-labels .bar { grid-area: 1 / 2; height: 14px; width: var(--amount); flex-direction: row; border-radius: 0 3px 3px 0; }
.wide-labels .bar-value { grid-area: 1 / 3; text-align: right; }
.chart-hint { margin-top: 12px; }
.success { background: var(--accent, var(--success)); }
.denied { background: var(--amber); }
.failure { background: var(--danger); }
.result-card { display: grid; grid-template-rows: auto 1fr; }
.result-list { display: grid; grid-template-rows: repeat(3, 1fr); list-style: none; margin: 8px 0 0; padding: 0; }
.result-list li { display: grid; }
.result-list li + li { border-top: 1px solid var(--border); }
.result-row { display: grid; grid-template-columns: 1fr auto; gap: 12px; padding: 16px 4px; align-items: baseline; align-content: center; }
.result-row strong { font-size: 1.25rem; font-weight: 600; }
.result-name { font-size: .9375rem; }
.result-name small { display: inline-block; margin-left: 4px; }
.result-track { grid-column: 1 / -1; height: 6px; background: var(--control-border); border-radius: 2px; overflow: hidden; }
.result-track i { display: block; height: 100%; }
@container (max-width: 900px) {
  .wide-metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); row-gap: 16px; }
  .wide-metrics > div:nth-child(odd) { border-left: none; }
}
@container (max-width: 420px) {
  .today-panel .wide-metrics { grid-template-columns: minmax(0, 1fr); gap: 8px; }
  .wide-metrics > div { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
  .wide-metrics > div + div { border-left: none; }
  .today-panel .wide-metrics dd { font-size: 1.125rem; margin: 0; }
}
@media (max-width: 1020px) {
  .analytics-grid { grid-template-columns: minmax(0, 1fr); }
  .today-metrics > div { padding-inline: 14px; }
  .today-metrics dd { font-size: 1.5rem; }
}
@media (max-width: 560px) {
  .overview-heading p { font-size: .8rem; }
  .today-metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); row-gap: 16px; margin: 16px 0; }
  .today-metrics > div:nth-child(odd) { border-left: none; }
  .activity-card, .result-card { padding: 16px; }
  .series-switch { width: 100%; }
  .series-switch button { min-height: 44px; padding-inline: 4px; }
  .today-metrics dd > * { min-height: 44px; align-items: center; }
  .wide-labels .day-column { min-height: 44px; }
  .day-column time, .bar-value { font-size: .6875rem; }
  .bar-track { height: 144px; }
}
</style>
