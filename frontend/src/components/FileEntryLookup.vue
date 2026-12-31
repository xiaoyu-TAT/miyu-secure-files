<script setup lang="ts">
import { nextTick, ref } from 'vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'

/**
 * 文件检索旁唯一的手动入口。只把校验后的编号和操作者选择的用途交给工作台。
 * 粘贴的原文只保留在当前表单里，不写入路由、导航缓存或错误提示。
 */
const props = defineProps<{ restore: boolean; canRequestAccess: boolean }>()
const emit = defineEmits<{ open: [id: string, manage: boolean]; toggle: [open: boolean] }>()
// 只在创建时读导航快照。列表完成焦点恢复会清空原定位，不能让下一次渲染随之收起输入框。
const initiallyOpen = props.restore
const entry = ref<HTMLDetailsElement>()
const toggle = ref<HTMLElement>()
const field = ref<HTMLInputElement>()
const lookup = ref('')
const lookupError = ref('')

/** 只识别当前实例的文件入口或纯编号，绝不探测用户粘贴的远程网址。
 * 只允许当前文件入口的管理参数。旧版引用带有版本限制，不可降级为当前版本。
 */
function openFile(manage = false) {
  const raw = lookup.value.trim()
  const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i
  lookupError.value = ''
  let id = raw
  if (!uuid.test(raw)) {
    try {
      const url = new URL(raw, window.location.origin)
      id = url.pathname.match(/^\/files\/([^/]+)\/?$/)?.[1] ?? ''
      if (url.origin !== location.origin || url.username || url.password || !uuid.test(id) ||
          [...url.searchParams.keys()].some(key => key !== 'manage')) throw new Error()
    } catch {
      lookupError.value = '请填写文件编号或当前工作台的文件入口。限时邀请请在浏览器中打开。'
      field.value?.focus()
      return
    }
  }
  emit('open', id, manage)
}

/** 原生展开控件保留 Enter 和空格操作。收起后把键盘焦点留在同一入口。 */
function collapse() {
  if (!entry.value?.open) return
  entry.value.open = false
  lookupError.value = ''
  toggle.value?.focus()
}

/** 从空申请记录进入时复用这里的输入框，避免在两页分别保存链接或执行不同的校验。 */
async function focusEntry() {
  if (!entry.value) return
  entry.value.open = true
  await nextTick()
  field.value?.focus()
}
defineExpose({ focusEntry })
</script>

<template>
  <details ref="entry" class="manual-entry" :open="initiallyOpen || undefined"
    @toggle="emit('toggle', entry?.open === true)" @keydown.esc.stop="collapse">
    <summary ref="toggle"><WorkspaceGlyph name="chevron-right" />通过编号或链接打开文件</summary>
    <form class="inline-form lookup-form" @submit.prevent="openFile()">
      <label>文件入口
        <input ref="field" id="file-lookup" v-model="lookup" placeholder="文件编号或链接" required autocomplete="off"
          :aria-invalid="!!lookupError" :aria-describedby="lookupError ? 'lookup-problem' : 'lookup-tip'" @input="lookupError = ''" />
      </label>
      <button class="secondary-button">打开文件</button>
      <button type="button" class="secondary-button" @click="openFile(true)">管理授权</button>
    </form>
    <p v-if="lookupError" id="lookup-problem" class="notice" role="alert">{{ lookupError }}</p>
    <p v-else id="lookup-tip">{{ canRequestAccess ? '收到文件入口后，可以核对权限或申请访问。' : '当前账号可以打开已获授权的文件，不能提交新申请。' }}</p>
  </details>
</template>

<style scoped>
.manual-entry { min-width: 0; font-size: .86rem; }
.manual-entry summary {
  display: flex; align-items: center; gap: 4px; width: fit-content; max-width: 100%;
  min-height: 36px; color: var(--link); cursor: pointer; list-style: none; border-radius: 6px;
}
.manual-entry summary::-webkit-details-marker { display: none; }
.manual-entry[open] summary svg { transform: rotate(90deg); }
.lookup-form { margin-top: 6px; }
.manual-entry p { margin-top: 8px; font-size: .83rem; }
.manual-entry p.notice { color: var(--danger); }
@media (max-width: 730px) {
  .manual-entry summary { min-height: 44px; }
  .lookup-form label { flex-basis: 100%; }
}
</style>
