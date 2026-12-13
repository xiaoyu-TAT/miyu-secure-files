<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import WorkspaceGlyph from './WorkspaceGlyph.vue'
import type { Workspace } from '../workspaces'

/**
 * 本机 HTTP 的角色预览，横条本身就是切换明细的按钮。范围由当前岗位的合成记录决定，
 * 切换岗位时重置选择；没有对应岗位的地址只提供返回入口，不显示业务数据。
 */
const props = defineProps<{
  workspace?: Workspace  // 路由匹配的岗位样例。无对应配置时显示返回入口
}>()
const index = ref(0)
watch(() => props.workspace, () => { index.value = 0 })
const selected = computed(() => props.workspace?.groups[index.value])
// 以记录最多的一组作为满宽基准。没有记录时仍以 1 为最小分母，防止计算出无效宽度。
const peak = computed(() => Math.max(1, ...(props.workspace?.groups.map(group => group.records.length) ?? [])))

/** 窄屏中明细位于横条下方。点击后露出第一条记录，不移动键盘焦点。 */
async function selectGroup(next: number) {
  index.value = next
  await nextTick()
  document.querySelector('#sample-list li')?.scrollIntoView({ block: 'nearest' })
}
</script>

<template>
  <section v-if="workspace && selected" class="workspace-page" aria-labelledby="workspace-title">
    <header class="page-intro">
      <div>
        <h1 id="workspace-title">{{ workspace.title }}</h1>
        <p>{{ workspace.role }} · {{ workspace.summary }}</p>
      </div>
      <a class="secondary-button" href="https://localhost:8443/">前往安全登录<WorkspaceGlyph name="SHARES" /></a>
    </header>

    <div class="panel preview-data">
      <section class="preview-chart" aria-labelledby="chart-title">
        <h2 id="chart-title">{{ workspace.chart }}</h2>
        <p>合成示例 · 选择条目查看明细</p>
        <button v-for="(group, i) in workspace.groups" :key="group.name"
          type="button" :aria-pressed="index === i" aria-controls="sample-list" @click="selectGroup(i)">
          <span class="bar-label">{{ group.name }}</span>
          <span class="bar-count">{{ group.records.length }} {{ workspace.unit }}</span>
          <span class="bar-track" aria-hidden="true">
            <i :class="group.tone" :style="{ width: group.records.length / peak * 100 + '%' }"></i>
          </span>
        </button>
      </section>
      <section id="sample-list" aria-live="polite" aria-labelledby="sample-title">
        <h2 id="sample-title">{{ selected.name }}</h2>
        <ul>
          <li v-for="item in selected.records" :key="item.title">
            <WorkspaceGlyph :name="workspace.icon" />
            <div><strong>{{ item.title }}</strong><p>{{ item.detail }}</p></div>
          </li>
        </ul>
      </section>
    </div>
  </section>

  <section v-else class="workspace-page" aria-labelledby="missing-title">
    <header class="page-intro">
      <h1 id="missing-title">页面不存在</h1>
      <RouterLink class="return-link" :to="{ name: 'employee' }">返回文件工作台</RouterLink>
    </header>
  </section>
</template>

<style scoped>
.page-intro { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 16px; margin: 0 0 20px; }
.preview-data { display: grid; grid-template-columns: minmax(230px, 2fr) minmax(0, 3fr); }
.preview-data section { min-width: 0; padding: clamp(16px, 2vw, 24px); }
.preview-data h2 { font-size: 1.02rem; font-weight: 600; }
.preview-data p { font-size: .84rem; color: var(--muted); margin-top: 4px; line-height: 1.6; }
.preview-chart { border-inline-end: 1px solid var(--border); }
.preview-chart p { margin-bottom: 16px; }
.preview-chart button {
  display: grid; grid-template-columns: 1fr auto; align-items: baseline; gap: 8px; width: 100%;
  color: var(--muted); border: 1px solid transparent; padding: 12px; background: transparent;
  border-radius: 8px; cursor: pointer; text-align: left; font-size: .9rem;
}
.preview-chart button + button { margin-top: 4px; }
.preview-chart button:hover { background: var(--raised); }
.preview-chart button[aria-pressed=true] { color: var(--text); background: var(--raised); border-color: var(--control-border); font-weight: 600; }
.bar-count { font-variant-numeric: tabular-nums; }
.bar-track, .bar-track i { display: block; height: 6px; border-radius: 3px; }
.bar-track { grid-column: 1/-1; background: var(--control-border); }
.bar-track i { background: var(--accent, var(--success)); }
.bar-track i.pending { background: var(--amber); }
.bar-track i.negative { background: var(--danger); }
ul { list-style: none; margin: 8px 0 0; padding: 0; }
li { display: flex; align-items: start; gap: 10px; padding-block: 14px; font-size: .9rem; overflow-wrap: anywhere; }
li + li { border-top: 1px solid var(--border); }
li strong { font-weight: 550; }
li .workspace-glyph { color: var(--quiet); margin-top: 2px; }
li:last-child { padding-bottom: 0; }
@media(max-width: 860px) {
  .preview-data { grid-template-columns: minmax(0, 1fr); }
  .preview-chart { border-inline-end: 0; border-bottom: 1px solid var(--border); }
  .preview-chart button { padding-block: 9px; }
}
</style>
