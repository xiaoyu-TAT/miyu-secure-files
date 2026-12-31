<script setup lang="ts">
import { nextTick, ref, watch } from 'vue'
import AccessLayout from './AccessLayout.vue'
import AccessPassword from './AccessPassword.vue'
import CaptchaField from './CaptchaField.vue'

/** 登录与强制改密共用表单。凭据仅停留在当前组件，登录需另外取得一次性图片挑战。 */
const props = defineProps<{
  waiting: boolean;   // 正在尝试恢复会话，完成前不接受提交
  changing: boolean;  // 是否转入强制改密步骤
  busy: boolean;      // 登录或改密操作正在进行
  message: string;    // 上层返回的提交结果
  updated: boolean;   // 改密成功标记，用于区分成功通知与失败警告
  attempt: number     // 登录失败后改变，通知验证码组件刷新图片
}>()
const emit = defineEmits<{
  login: [loginName: string, password: string, captchaId: string, captchaAnswer: string]  // 带上当前挑战及答案，请求父组件登录
  change: [password: string, next: string]  // 原密码和新密码交给父组件提交
  logout: []                            // 放弃当前会话，返回登录页
}>()
const loginName = ref('')
const password = ref('')
const newPassword = ref('')
const errors = ref<Record<string, string>>({})
const form = ref<HTMLFormElement>()
const captcha = ref<InstanceType<typeof CaptchaField>>()
// 先给出可以采取的动作，再解释为什么字符数没到 72 也可能超长。原密码只提示核对，不能自动截断后提交。
const passwordLimit = '上限为 72 字节（UTF-8），常用汉字通常占 3 字节，半角英文字母和数字各占 1 字节。'
// 进入改密或改密后返回登录时，清理旧口令并将键盘交给当前步骤的第一个必填项。
watch(() => props.changing, async changing => {
  errors.value = {}
  password.value = ''
  newPassword.value = ''
  await nextTick()
  if (!props.waiting) focusField(changing || loginName.value ? 'password' : 'loginName')
})

/** 按表单控件名定位输入框，让键盘用户直接修正首个错误。 */
function focusField(name: string) {
  const input = form.value?.elements.namedItem(name)
  if (input instanceof HTMLInputElement) input.focus()
}

/** 先按流程检查账号和密码，再决定发送登录或改密事件。登录额外检查验证码，任何一项有误都保留在当前步骤。 */
function validate() {
  if (props.busy || props.waiting) return
  const messages: Record<string, string> = {}
  loginName.value = loginName.value.trim()
  if (!props.changing) {
    const value = loginName.value
    if (!value) messages.loginName = '请输入账号或邮箱。'
    else if (value.includes('@')) {
      // 使用浏览器的邮箱语法校验，文本输入框本身也能接受两字母账号。
      const emailCheck = document.createElement('input')
      emailCheck.type = 'email'
      emailCheck.value = value
      if (value.length > 254 || emailCheck.validity.typeMismatch) messages.loginName = '请检查邮箱地址。'
    } else if (value.length > 100) {
      messages.loginName = '账号最多 100 个字符。'
    } else if (!/^[a-zA-Z0-9][a-zA-Z0-9._-]*$/.test(value)) {
      messages.loginName = '账号须以字母或数字开头，可包含点、短横线和下划线。'
    }
  }
  // 密码上限按 UTF-8 编码后的字节数计算，中文等多字节字符不能仅靠字符串长度判断。
  if (!password.value) messages.password = props.changing ? '请输入当前密码。' : '请输入密码。'
  else if (new TextEncoder().encode(password.value).length > 72) messages.password = '密码过长，请核对输入。' + passwordLimit
  if (props.changing) {
    if (newPassword.value.length < 8) messages.newPassword = '新密码至少需要 8 个字符。'
    else if (new TextEncoder().encode(newPassword.value).length > 72) messages.newPassword = '请缩短新密码。' + passwordLimit
  }
  errors.value = messages
  const first = Object.keys(messages)[0]
  if (first) {
    void nextTick(() => focusField(first))
    return
  }
  if (props.changing) {
    emit('change', password.value, newPassword.value)
    return
  }
  const proof = captcha.value?.validate()
  if (proof) emit('login', loginName.value, password.value, proof.captchaId, proof.captchaAnswer)
}
</script>

<template>
  <AccessLayout>
    <h1 id="login-title">{{ changing ? '修改初始密码' : '登录工作台' }}</h1>
    <div v-if="waiting" class="session-check" role="status">
      <p class="access-intro">正在检查登录状态…</p>
    </div>
    <template v-else>
      <p v-if="changing" class="access-intro">设置新密码后，请重新登录。</p>
      <form ref="form" class="sign-in" novalidate @submit.prevent="validate">
        <div v-if="!changing">
          <label for="login-name">账号或邮箱</label>
          <div class="account-row">
            <svg class="field-icon" width="19" height="19" viewBox="0 0 20 20" aria-hidden="true">
              <circle cx="10" cy="6.2" r="3.3" />
              <path d="M3.4 17v-1c0-2.4 2.7-4.1 6.6-4.1s6.6 1.7 6.6 4.1v1" />
            </svg>
            <input id="login-name" v-model="loginName" name="loginName" type="text" maxlength="254" autocomplete="username"
              :readonly="busy" autocapitalize="none" spellcheck="false" placeholder="请输入账号或邮箱" required
              :aria-invalid="!!errors.loginName" :aria-describedby="errors.loginName ? 'login-name-error' : undefined"
              @input="delete errors.loginName" />
          </div>
          <span v-if="errors.loginName" id="login-name-error" class="field-error">{{ errors.loginName }}</span>
        </div>
        <AccessPassword :key="changing ? 'current' : 'login'" v-model="password" name="password"
          :label="changing ? '当前密码' : '密码'" :busy="busy" :error="errors.password" @update:model-value="delete errors.password" />
        <AccessPassword v-if="changing" v-model="newPassword" name="newPassword" label="新密码" :busy="busy"
          :error="errors.newPassword" @update:model-value="delete errors.newPassword" />
        <CaptchaField v-else ref="captcha" :attempt="attempt" :busy="busy" />
        <p v-if="message" class="sign-in-message" :role="updated ? 'status' : 'alert'">{{ message }}</p>
        <button type="submit" class="primary-button sign-in-action" :disabled="busy" :aria-busy="busy">
          <span v-if="busy" class="loader" aria-hidden="true"></span>
          <span>{{ busy ? (changing ? '正在保存' : '正在登录') : (changing ? '保存密码' : '登录') }}</span>
          <svg v-if="!busy" class="action-arrow" width="19" height="19" viewBox="0 0 20 20" aria-hidden="true">
            <path d="M3.5 10h12.8m-5-5 5 5-5 5" />
          </svg>
        </button>
        <button v-if="changing" type="button" class="secondary-button" :disabled="busy" @click="emit('logout')">退出登录</button>
      </form>
    </template>
  </AccessLayout>
</template>

<style scoped>
h1 { font-size: 2.125rem; line-height: 1.3; letter-spacing: -.025em; font-weight: 610; }
.access-intro { margin-top: 10px; color: var(--muted); font-size: .93rem; line-height: 1.65; }
.session-check { min-height: 390px; }
.sign-in { display: grid; grid-template-columns: minmax(0, 1fr); gap: 22px; margin-top: 34px; }
.sign-in :deep(label) { display: block; margin-bottom: 9px; font-size: .9rem; line-height: 20px; color: var(--text); font-weight: 530; }
.account-row { position: relative; }
.sign-in :deep(svg) { fill: none; stroke: currentColor; stroke-width: 1.5; stroke-linecap: round; stroke-linejoin: round; }
.sign-in :deep(.field-icon) {
  position: absolute; top: 50%; left: 15px; transform: translateY(-50%); color: var(--quiet); pointer-events: none;
}
.sign-in :deep(:focus-within > .field-icon) { color: var(--entry-text); }
.sign-in :deep(input) {
  display: block; width: 100%; min-width: 0; height: var(--entry-height);
  padding: 0 14px 0 44px; color: var(--entry-text); caret-color: var(--entry-text);
  font-size: .9375rem; background: var(--surface); border: 1px solid var(--entry-edge);
  border-radius: var(--entry-radius); box-shadow: inset 0 1px 2px #0002;
}
.sign-in :deep(input::placeholder) { color: var(--quiet); opacity: 1; }
.sign-in :deep(input:hover:not(:disabled)) { border-color: #75757c; }
.sign-in :deep(input:focus) {
  outline: 2px solid transparent; border-color: #c5c5cc; background: #1e1e22;
  box-shadow: 0 0 0 3px #c1c2e624;
}
.sign-in :deep(input[aria-invalid=true]) { border-color: var(--danger); }
.sign-in :deep(input[aria-invalid=true]:focus) { box-shadow: 0 0 0 3px #e8a4a522; }
.sign-in :deep(.field-error), .sign-in-message {
  display: block; color: var(--danger); font-size: .83rem; line-height: 1.5; overflow-wrap: anywhere;
}
.sign-in :deep(.field-error) { margin-top: 6px; }
.sign-in-message[role="status"] { color: var(--success); }
.sign-in-action {
  min-height: var(--entry-height); margin-top: 6px; gap: 9px; padding: 10px 17px; color: #19191b;
  font-size: 1rem; font-weight: 610; border-radius: var(--entry-radius); background-color: #f3f2f4;
}
.sign-in-action:disabled { cursor: wait; opacity: .75; }
.sign-in-action .action-arrow { stroke-width: 1.65; }
@media (hover: hover) {
  .sign-in-action:hover:enabled { background-color: #fff; }
}
@media (prefers-reduced-motion: no-preference) {
  .sign-in :deep(input) { transition: border-color 140ms, background-color 140ms, box-shadow 150ms; }
  .action-arrow { transition: transform 180ms var(--ease-out); }
  .sign-in-action:hover:enabled .action-arrow { transform: translateX(4px); }
  .loader { width: 16px; height: 16px; border: 2px solid #19191b45; border-top-color: currentColor; border-radius: 50%; animation: spin .8s linear infinite; }
  @keyframes spin { to { transform: rotate(1turn); } }
}
@media (max-width: 820px) {
  h1 { font-size: 1.8rem; }
  .sign-in { gap: 18px; margin-top: 26px; }
  .sign-in :deep(input) { font-size: 1rem; }
  .access-intro { font-size: .875rem; margin-top: 6px; }
}
@media (max-height: 720px) {
  .sign-in { gap: 14px; margin-top: 20px; }
  .sign-in :deep(label) { margin-bottom: 6px; }
}
@media (min-width: 680px) and (max-height: 520px) {
  h1 { font-size: 1.55rem; }
  .access-intro { font-size: .875rem; margin-top: 4px; }
  .sign-in { gap: 10px; margin-top: 12px; }
  .sign-in :deep(label) { margin-bottom: 4px; }
  .sign-in-action { margin-top: 2px; }
}
</style>
