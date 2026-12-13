<script setup lang="ts">
import { computed, watch } from 'vue'
import { api, securityLevelNames, type Page, type SecurityLevel } from '../api/workflow'
import { useWorkspaceRead } from './workspaceRead'
import { displayRatio, requestStateText } from './workflowLabels'
import WorkspaceGlyph from './WorkspaceGlyph.vue'

/**
 * 仅在打开相应视图时读取统计。文件按当前账号的可见范围，申请一律按本人查询。
 * 服务端先鉴权再分页。每类只请求最小页，取 total 后不保留行内容。
 * 统计独立于下方搜索和页码，任意一项失败都不能用缺失分母计算占比。
 */
const props = defineProps<{
  mode: 'files' | 'requests';  // 文件按密级分组，本人申请按审批进度分组
  selected: string             // 当前列表正在使用的分类代码
}>()
const emit = defineEmits<{
  select: [key: string];  // 点击某一类别后将筛选代码交给列表页
  sessionExpired: []      // 登录失效时请上层退出当前工作台
}>()
const { data, busy, error, read } = useWorkspaceRead<number[]>(() => emit('sessionExpired'))
const levels = Object.keys(securityLevelNames) as SecurityLevel[]
const colors = ['blue', 'accent', 'amber', 'danger']
const options = computed(() => props.mode === 'files'
  ? levels.map((key, index) => ({ key, label: securityLevelNames[key], color: colors[index] }))
  : ['PENDING', 'APPROVED', 'REJECTED'].map((key, index) => ({ key, label: requestStateText(key), color: ['amber', 'accent', 'danger'][index] })))
const heading = computed(() => props.mode === 'files' ? '可访问文件的密级分布' : '申请状态分布')
const number = new Intl.NumberFormat('zh-CN')
const compact = new Intl.NumberFormat('zh-CN', { notation: 'compact', maximumSignificantDigits: 3 })
const total = computed(() => data.value?.reduce((sum, value) => sum + value, 0) ?? 0)
// 依次累加前面分组的占比，得到各段起点。总数为零时所有扇段都保持零宽。
const groups = computed(() => {
  let offset = 0
  return options.value.map((group, index) => {
    const count = data.value?.[index] ?? 0
    const portion = total.value ? count / total.value : 0
    const start = offset
    offset += portion * 100
    return { ...group, count, portion, start }
  })
})

/** 按选项顺序并行取各组总数。校验非负整数后统一交给图表，避免部分失败时偏大显示其他分类。 */
function load() {
  const base = props.mode === 'files' ? '/files?scope=ALL&securityLevel=' : '/access-requests?scope=MINE&status='
  return read(signal => Promise.all(options.value.map(async option => {
    const result = await api<Page<unknown>>(base + option.key + '&page=1&size=1', { signal })
    if (!Number.isSafeInteger(result.total) || result.total < 0) throw new Error('统计数据暂不可用。')
    return result.total
  })))
}
watch(() => props.mode, load, { immediate: true })
</script>

<template>
  <section class="distribution" :aria-label="heading">
    <div class="distribution-heading">
      <h2>{{ heading }}</h2>
      <button class="refresh" :disabled="busy" :aria-label="'刷新' + heading" :title="'刷新' + heading" @click="load">
        <WorkspaceGlyph name="refresh" />
      </button>
    </div>
    <p v-if="busy" role="status">正在读取统计…</p>
    <p v-else-if="error" role="alert">暂时无法汇总。<button class="retry" @click="load">重试统计</button></p>
    <div v-else-if="data && total" class="breakdown">
      <div class="ring" role="img" :aria-label="(mode === 'files' ? '可访问文件' : '我的申请') + '共 ' + number.format(total) + ' 份'">
        <svg viewBox="0 0 120 120" aria-hidden="true">
          <circle v-for="part in groups" :key="part.key" cx="60" cy="60" r="52" fill="none" pathLength="100"
            :stroke="'var(--' + part.color + ')'" :stroke-width="selected === part.key ? 14 : 11"
            :stroke-dasharray="(part.portion * 100) + ' 100'" :stroke-dashoffset="-part.start"
            :class="{ faded: selected && selected !== part.key }" />
        </svg>
        <div><strong :class="{ large: total >= 1000 }" :title="number.format(total)">{{ total >= 1_000_000 ? compact.format(total) : number.format(total) }}</strong>{{ mode === 'files' ? '可访问文件' : '我的申请' }}</div>
      </div>
      <div class="legend">
        <button v-for="part in groups" :key="part.key" :aria-pressed="selected === part.key"
          :aria-label="'筛选' + part.label + '，' + part.count + ' 份，占' + displayRatio(part.portion)"
          @click="emit('select', selected === part.key ? '' : part.key)">
          <i :style="{ background: 'var(--' + part.color + ')' }"></i>{{ part.label }}
          <strong>{{ number.format(part.count) }}</strong>
          <span>{{ displayRatio(part.portion) }}</span>
          <WorkspaceGlyph name="chevron-right" />
        </button>
      </div>
    </div>
    <p v-else>{{ mode === 'files' ? '暂无可统计的文件。' : '提交申请后，可在这里按状态查看进度。' }}</p>
  </section>
</template>

<style scoped>
.distribution { display: grid; min-width: 0; align-content: start; gap: 8px; min-height: 184px; font-variant-numeric: tabular-nums; }
.distribution-heading { display: flex; align-items: center; justify-content: space-between; }
.distribution-heading h2 { font-size: .98rem; font-weight: 590; }
.distribution button { border: 0; padding: 0; border-radius: 7px; background: transparent; color: inherit; cursor: pointer; }
.distribution .refresh { width: 32px; height: 32px; display: grid; place-items: center; color: var(--quiet); }
.distribution button:disabled { opacity: .6; cursor: default; }
.distribution button:hover:not(:disabled) { background: var(--raised); color: var(--text); }
.distribution p { color: var(--muted); align-self: center; font-size: .88rem; margin-block: 12px; }
.distribution .retry { color: var(--link); text-decoration: underline; }
.breakdown { display: grid; grid-template-columns: minmax(92px, 32%) minmax(0, 1fr); align-items: center; gap: 6%; min-height: 144px; }
.ring { display: grid; width: 100%; max-width: 144px; justify-self: center; container-type: inline-size; }
.ring svg, .ring div { grid-area: 1/1; align-self: center; }
.ring svg { width: 100%; transform: rotate(-90deg); }
.ring circle { transition: opacity 140ms ease, stroke-width 140ms ease; }
.ring .faded { opacity: .4; }
.ring div { display: grid; gap: 2px; text-align: center; font-size: .75rem; color: var(--muted); }
.ring strong { font-size: 1.75rem; line-height: 1.15; color: var(--text); font-weight: 590; }
.ring strong.large { font-size: clamp(.875rem, 14cqi, 1.2rem); }
.legend { display: grid; }
.legend button { display: grid; grid-template-columns: 9px 1fr auto 3.6rem 16px; gap: 9px; align-items: center; text-align: start; min-height: 36px; padding-inline: 8px; font-size: .86rem; }
.legend button[aria-pressed=true] { background: var(--raised); }
.legend i { width: 9px; height: 9px; border-radius: 3px; }
.legend span { text-align: end; font-size: .8rem; color: var(--muted); }
.legend strong { font-weight: 590; font-size: .94rem; }
.legend .workspace-glyph { color: var(--quiet); width: 15px; }
@media (max-width: 1160px) {
  .legend button { gap: 7px; padding-inline: 6px; grid-template-columns: 9px 1fr auto 3.5rem; }
  .legend .workspace-glyph { display: none; }
  .breakdown { gap: 12px; }
  .ring strong { font-size: 1.36rem; }
}
@media (max-width: 730px) {
  .legend button { min-height: 44px; }
  .ring div { font-size: .69rem; }
}
@media (max-width: 400px) {
  .legend span { display: none; }
  .legend button { grid-template-columns: 9px 1fr auto; }
  .ring strong { font-size: 1.14rem; }
}
</style>
