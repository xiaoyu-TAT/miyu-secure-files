<script setup lang="ts">
import { ref, watch } from 'vue'

/**
 * 登录和强制改密共用密码框。模型由 LoginPanel 持有，只在本组件记录可见性与键盘状态。
 * 每个框独立控制显隐，提交及切换步骤时恢复遮挡，防止下一位使用者看到刚才的输入。
 */
const props = defineProps<{
  label: string;                     // 显示在输入框上方的字段名
  name: 'password' | 'newPassword';  // 区分当前密码和新密码，也决定浏览器自动填充的用途
  busy: boolean;                     // 提交中锁定输入和显隐按钮
  error?: string                     // 父表单传入的此字段错误，与输入框的无障碍说明关联
}>()
const password = defineModel<string>({ required: true })
const revealed = ref(false)
const capsLock = ref(false)
const id = props.name === 'password' ? 'password' : 'new-password'
watch(() => props.busy, busy => { if (busy) revealed.value = false })

/** 从按键事件读取大写锁定状态，离开输入框时撤下提示。 */
function checkCapsLock(event: KeyboardEvent) {
  capsLock.value = event.getModifierState('CapsLock')
}
</script>

<template>
  <div>
    <div class="password-label">
      <label :for="id">{{ label }}</label>
      <span v-if="capsLock" role="status">已开启大写锁定</span>
    </div>
    <div class="password-row">
      <svg class="field-icon" width="19" height="19" viewBox="0 0 20 20" aria-hidden="true">
        <rect x="3.5" y="8.25" width="13" height="9" rx="2" />
        <path d="M6 8V6.2a4 4 0 0 1 8 0V8m-4 4v1.5" />
      </svg>
      <input :id="id" v-model="password" :name="name" :type="revealed ? 'text' : 'password'"
        :autocomplete="name === 'password' ? 'current-password' : 'new-password'" autocapitalize="none" spellcheck="false"
        :placeholder="name === 'newPassword' ? undefined : '请输入' + label" required
        :readonly="busy" :aria-invalid="!!error" :aria-describedby="error ? id + '-error' : name === 'newPassword' ? id + '-hint' : undefined"
        @keydown="checkCapsLock" @keyup="checkCapsLock" @blur="capsLock = false" />
      <button type="button" :aria-label="(revealed ? '隐藏' : '显示') + label"
        :aria-controls="id" :disabled="busy" @mousedown.prevent @click="revealed = !revealed">
        <svg width="20" height="20" viewBox="0 0 20 20" aria-hidden="true">
          <g v-if="!revealed">
            <path d="M1.4 10S4.6 4.5 10 4.5s8.6 5.5 8.6 5.5-3.2 5.5-8.6 5.5S1.4 10 1.4 10Z" />
            <circle cx="10" cy="10" r="2.45" />
          </g>
          <path v-else d="M3 3l14 14M7.9 4.8c.7-.2 1.4-.3 2.1-.3 5.4 0 8.6 5.5 8.6 5.5a16 16 0 0 1-2.9 3.3m-2.6 1.6a9 9 0 0 1-3.1.6c-5.4 0-8.6-5.5-8.6-5.5a16 16 0 0 1 3.1-3.5m3.9 1.9a2.3 2.3 0 0 0 3.2 3.2" />
        </svg>
      </button>
    </div>
    <span v-if="error" :id="id + '-error'" class="field-error">{{ error }}</span>
    <span v-else-if="name === 'newPassword'" :id="id + '-hint'" class="length-hint">至少 8 个字符，最多 72 字节。</span>
  </div>
</template>

<style scoped>
.password-row { position: relative; }
.length-hint { display: block; margin-top: 6px; color: var(--muted); font-size: .83rem; }
.password-label { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
.password-label span { color: var(--amber); font-size: .78rem; }
.password-row input { padding-right: 48px; }
button {
  position: absolute; inset: 2px 2px 2px auto; width: 44px; padding: 0; cursor: pointer;
  display: grid; place-items: center; border: 0; background: none; border-radius: 8px; color: var(--quiet);
}
button:hover, button:focus-visible { color: var(--text); background: #ffffff0c; }
button:focus-visible { outline-offset: -2px; }
button:disabled { cursor: wait; }
</style>
