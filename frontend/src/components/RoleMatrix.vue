<script setup lang="ts">
import { computed, ref } from 'vue'
import { RouterLink } from 'vue-router'

/**
 * 只对比 /role-policies 中已保存的配置，不读取草稿、成员数量或具体文件。
 * 每列是一个角色，列头按当前选项总数绘制占比。菜单中的快捷入口不另计数。
 * 从角色名跳到原配置页后仍须按角色版本提交，矩阵内没有写操作。
 */
interface Option {
  code: string;       // 权限或菜单代码，决定与哪一行匹配
  name: string;       // 这一行显示的功能或菜单名称
  shortcuts?: string  // 菜单附带的快捷入口说明，不参与统计
}

/** 每列对应一个已保存角色，继承的 code 和 name 分别为角色代码与岗位名称。 */
interface SavedRole extends Option {
  permissions: string[];  // 已授予的功能权限代码
  menus: string[];        // 已启用的主菜单代码
  editable: boolean       // 当前角色是否允许进入编辑流程
}

const props = defineProps<{
  roles: SavedRole[];     // 表格的角色列，始终来自已保存的配置
  permissions: Option[];  // 业务权限维度的候选行
  menus: Option[]         // 可见菜单维度的候选行
}>()
const dimension = ref<'permissions' | 'menus'>('permissions')
const options = computed(() => props[dimension.value])
// 切换维度后按角色重建代码集合。单元格据此判断选项是否启用，列头据此统计数量。
const columns = computed(() => props.roles.map(role => ({
  role, values: new Set(role[dimension.value]),
})))
const activeLabel = computed(() => dimension.value === 'permissions' ? '已授予' : '可见')
const inactiveLabel = computed(() => dimension.value === 'permissions' ? '未授予' : '隐藏')

/** 窄屏上浏览器可能只滚动到链接露出几像素。键盘切换时避开左侧固定列，点击时保持指针下的位置。 */
function revealRole(event: FocusEvent) {
  const link = event.currentTarget as HTMLElement
  if (!link.matches(':focus-visible')) return
  const panel = link.closest('.matrix-scroll')
  const pinned = panel?.querySelector('thead th:first-child')
  if (!panel || !pinned) return
  const bounds = link.getBoundingClientRect()
  if (bounds.left < pinned.getBoundingClientRect().right || bounds.right > panel.getBoundingClientRect().right) {
    link.scrollIntoView({ block: 'nearest', inline: 'center' })
  }
}
</script>

<template>
  <section class="panel policy-matrix" aria-label="已保存的角色配置对比">
    <div class="matrix-toolbar">
      <div class="matrix-switch" role="group" aria-label="对比内容">
        <button type="button" :aria-pressed="dimension === 'permissions'" @click="dimension = 'permissions'">业务权限</button>
        <button type="button" :aria-pressed="dimension === 'menus'" @click="dimension = 'menus'">可见菜单</button>
      </div>
      <span>{{ roles.length }} 个角色 · {{ options.length }} {{ dimension === 'permissions' ? '项权限' : '个菜单' }}</span>
    </div>
    <p v-if="!options.length" class="matrix-note" role="status">暂无可对比的选项。</p>
    <template v-else>
      <p v-if="roles.length > 2" class="matrix-scroll-hint">横向滚动可查看其余角色。</p>
      <div class="matrix-scroll" tabindex="0" role="region" aria-label="角色对比表格">
        <table :aria-label="dimension === 'permissions' ? '各角色业务权限' : '各角色可见菜单'">
          <thead>
            <tr>
              <th scope="col">{{ dimension === 'permissions' ? '业务权限' : '可见菜单' }}</th>
              <th v-for="{ role, values } in columns" :key="role.code" scope="col">
                <RouterLink aria-current="false" :to="{ name: 'role-settings', query: { role: role.code } }"
                  :aria-label="(role.editable ? '编辑' : '查看固定角色') + role.name" @focus="revealRole">{{ role.name }}</RouterLink>
                <span class="matrix-count">{{ values.size }} / {{ options.length }}</span>
                <span class="matrix-track" aria-hidden="true"><i :style="{ width: values.size / options.length * 100 + '%' }"></i></span>
              </th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="option in options" :key="option.code">
              <th scope="row">{{ option.name }}<small v-if="option.shortcuts">{{ option.shortcuts }}</small></th>
              <td v-for="{ role, values } in columns" :key="role.code">
                <svg v-if="values.has(option.code)" class="granted" viewBox="0 0 20 20" role="img" :aria-label="activeLabel">
                  <path d="M4 10.5l4 4L16 6" />
                </svg>
                <svg v-else viewBox="0 0 20 20" role="img" :aria-label="inactiveLabel"><path d="M6 10h8" /></svg>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="matrix-note">
        <span><svg class="granted" viewBox="0 0 20 20" aria-hidden="true"><path d="M4 10.5l4 4L16 6" /></svg>{{ activeLabel }}</span>
        <span><svg viewBox="0 0 20 20" aria-hidden="true"><path d="M6 10h8" /></svg>{{ inactiveLabel }}</span>
        <p>{{ dimension === 'permissions' ? '访问文件还需获得对应文件的授权。' : '隐藏菜单不会撤销业务权限。快捷入口随所属菜单显示，不重复计数。' }}</p>
      </div>
    </template>
  </section>
</template>

<style scoped>
.policy-matrix { font-size: .875rem; font-variant-numeric: tabular-nums; }
.matrix-toolbar, .matrix-note {
  display: flex; align-items: center; flex-wrap: wrap; gap: 12px 20px;
  padding: 16px 20px; color: var(--muted); font-size: .825rem;
}
.matrix-toolbar { justify-content: space-between; }
.matrix-switch { display: flex; padding: 3px; background: var(--field); border-radius: 10px; border: 1px solid var(--border); }
.matrix-switch button {
  padding: 6px 14px; border: 1px solid transparent; border-radius: 7px; min-height: 34px;
  background: transparent; cursor: pointer; color: inherit; font-size: .875rem;
}
.matrix-switch button:hover { color: var(--text); }
.matrix-switch button[aria-pressed=true] { color: var(--text); background: var(--raised); border-color: var(--control-border); }
.matrix-scroll-hint { display: none; }
.matrix-scroll { overflow-x: auto; scroll-padding-inline-start: 10rem; }
.matrix-scroll:focus-visible { outline-offset: -3px; }
table { width: 100%; border-collapse: separate; border-spacing: 0; color: var(--text); }
th, td { text-align: center; padding: 12px 8px; border-bottom: 1px solid var(--border); }
th { font-weight: 500; }
thead th { background: var(--field); border-top: 1px solid var(--border); vertical-align: bottom; min-width: 8rem; }
th:first-child {
  position: sticky; inset-inline-start: 0; min-width: 9.5rem; text-align: start;
  padding-inline: 20px 12px; border-inline-end: 1px solid var(--border);
}
thead th:first-child { vertical-align: middle; color: var(--muted); }
tbody th { background: var(--surface); text-wrap: balance; }
tbody th small { display: block; margin-top: 4px; color: var(--muted); font-size: .76rem; font-weight: 400; }
tbody tr:hover :is(th, td) { background: var(--raised); }
thead a { display: inline-block; color: var(--text); text-decoration: underline; text-underline-offset: 4px; text-decoration-color: var(--quiet); }
thead a:hover, thead a:focus-visible { color: var(--accent); text-decoration-color: currentColor; }
.matrix-count { display: block; margin-block: 8px 6px; color: var(--muted); font-size: .8rem; }
.matrix-track, .matrix-track i { display: block; height: 4px; border-radius: 2px; }
.matrix-track { max-width: 6rem; margin-inline: auto; background: var(--border); }
.matrix-track i { background: var(--accent); }
svg { display: block; margin-inline: auto; width: 19px; height: 19px; color: var(--quiet); stroke: currentColor; stroke-width: 1.8; fill: none; stroke-linecap: round; stroke-linejoin: round; }
.granted { color: var(--accent); stroke-width: 2.2; }
.matrix-note span { display: flex; align-items: center; gap: 6px; }
.matrix-note p { margin-left: auto; }
@media(max-width: 1100px) {
  .matrix-scroll { scroll-padding-inline-start: 7.5rem; }
  th:first-child { min-width: 7rem; padding-inline: 12px; }
  thead th { min-width: 7.3rem; }
}
@media(max-width: 998px) {
  .matrix-scroll-hint { display: block; color: var(--muted); font-size: .8rem; padding: 0 16px 12px; }
}
@media(max-width: 730px) {
  .matrix-toolbar, .matrix-note { padding: 12px; }
  .matrix-switch button { min-height: 44px; }
  .matrix-note p { margin-left: 0; }
  thead a { min-height: 44px; padding-block: 10px; }
  .matrix-count { margin-block-start: 0; }
  th:first-child { min-width: 7rem; max-width: 7rem; }
  thead th { min-width: 6.5rem; }
}
</style>
