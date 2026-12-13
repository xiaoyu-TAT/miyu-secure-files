<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { fetchCaptcha, type CaptchaChallenge } from '../api/workflow'

/**
 * 图片与输入属于同一份一次性挑战。请求编号、到期时间与输入只保存在本组件内；
 * 父表单在邮箱和密码通过校验后调用 validate，再把编号及用户填写的答案交给登录接口。
 */
const props = defineProps<{
  attempt: number;  // 父表单尝试登录失败后递增，触发换图
  busy: boolean     // 提交期间禁止重复验证和换图
}>()
const challenge = ref<CaptchaChallenge>()
const answer = ref('')
const error = ref('')
const state = ref<'loading' | 'ready' | 'expired' | 'unavailable'>('loading')
const input = ref<HTMLInputElement>()
const refreshButton = ref<HTMLButtonElement>()
let current: AbortController | undefined
let deadline = 0
let timer: number | undefined

/** 到期时连同输入一起作废，避免把上一张图的答案交给下一次挑战。 */
function expire() {
  challenge.value = undefined
  answer.value = ''
  state.value = 'expired'
  error.value = '验证码已过期，请换一张。'
}

/** 新图到达前停用上一张；请求慢于换图或退出时丢弃迟到响应。 */
async function refresh(focusInput = false) {
  current?.abort()
  window.clearTimeout(timer)
  const controller = new AbortController()
  current = controller
  challenge.value = undefined
  answer.value = ''
  error.value = ''
  state.value = 'loading'
  try {
    const next = await fetchCaptcha(controller.signal)
    if (controller.signal.aborted) return
    if (!next?.challengeId || !next.image?.startsWith('data:image/png;base64,') || !Number.isFinite(next.expiresIn) || next.expiresIn <= 0) {
      throw new Error('验证码图片暂不可用')
    }
    challenge.value = next
    deadline = Date.now() + next.expiresIn * 1000
    error.value = ''
    state.value = 'ready'
    timer = window.setTimeout(expire, next.expiresIn * 1000)
    if (focusInput) { await nextTick(); input.value?.focus() }
  } catch {
    if (controller.signal.aborted) return
    state.value = 'unavailable'
    error.value = '图片未能加载，请换一张重试。'
  }
}

/** 当前图片解码失败时禁止提交。旧图片可能仍有未触发的错误事件，先按图片地址识别所属挑战。 */
function brokenImage(event: Event) {
  if ((event.target as HTMLImageElement).getAttribute('src') !== challenge.value?.image) return
  window.clearTimeout(timer)
  challenge.value = undefined
  answer.value = ''
  state.value = 'unavailable'
  error.value = '图片未能显示，请换一张重试。'
}

/** 供父表单在提交前调用。再核对实际截止时间，防止后台标签页的计时器延迟。仅返回格式合格的编号和答案，正确性由服务端判定。 */
function validate() {
  if (props.busy) return
  if (state.value === 'ready' && Date.now() >= deadline) expire()
  if (!challenge.value || state.value !== 'ready') {
    error.value ||= state.value === 'loading' ? '正在加载验证码，请稍候。' : '请先换一张验证码。'
    refreshButton.value?.focus()
    return
  }
  const typed = answer.value.trim()
  if (!/^[a-zA-Z0-9]{4}$/.test(typed)) {
    error.value = '请输入图中的 4 位字母和数字。'
    input.value?.focus()
    return
  }
  return { captchaId: challenge.value.challengeId, captchaAnswer: typed }
}
defineExpose({ validate })
onMounted(() => { void refresh() })
watch(() => props.attempt, () => { void refresh(true) })
onBeforeUnmount(() => { current?.abort(); window.clearTimeout(timer) })
</script>

<template>
  <div class="captcha-field">
    <div class="captcha-label">
      <label for="captcha-answer">图片验证码</label>
      <span id="captcha-hint">不区分大小写</span>
    </div>
    <div class="captcha-row">
      <div class="answer">
        <svg class="field-icon" width="19" height="19" viewBox="0 0 20 20" aria-hidden="true">
          <path d="M10 1.8c2 1.5 4.3 2.2 7 2.6v5.1c0 4.3-3.2 7-7 8.8-3.8-1.8-7-4.5-7-8.8V4.4c2.7-.4 5-1.1 7-2.6Z" />
          <path d="m7 9.7 2.1 2.1 4-4.2" />
        </svg>
        <input id="captcha-answer" ref="input" v-model="answer" name="captchaAnswer" type="text" inputmode="text" autocomplete="off"
          autocapitalize="characters" spellcheck="false" maxlength="4" required placeholder="4 位验证码"
          :disabled="busy || state !== 'ready'" :aria-invalid="!!error" :aria-describedby="error ? 'captcha-error' : 'captcha-hint'"
          @input="error = ''" />
      </div>
      <button ref="refreshButton" class="captcha-refresh" type="button" aria-label="换一张验证码" title="换一张验证码"
        :disabled="busy || state === 'loading'" :aria-busy="state === 'loading'" @click="refresh(true)">
        <img v-if="challenge" :key="challenge.challengeId" :src="challenge.image" alt="四位字母数字验证码" @error="brokenImage" />
        <span v-else class="captcha-placeholder">{{ state === 'loading' ? '加载中…' : '换一张' }}</span>
        <svg class="captcha-refresh-icon" width="18" height="18" viewBox="0 0 20 20" aria-hidden="true">
          <path d="M16.6 7.6a7 7 0 1 0-.1 5.1M17 3.2v4.6h-4.6" />
        </svg>
      </button>
    </div>
    <span v-if="error" id="captcha-error" class="captcha-error" role="status">{{ error }}</span>
  </div>
</template>

<style scoped>
.captcha-field { min-width: 0; }
.captcha-label { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
.captcha-label span { color: var(--quiet); font-size: .78rem; }
.captcha-row { display: grid; grid-template-columns: minmax(0, 1fr) 150px; gap: 12px; }
.answer { position: relative; }
.answer input:disabled { opacity: .68; }
.captcha-refresh {
  justify-self: stretch; align-self: stretch; display: flex; gap: 0; align-items: center;
  justify-content: space-between; padding: 0 10px 0 4px; width: 100%; min-width: 0; height: var(--entry-height);
  color: #ceced3; border-radius: var(--entry-radius); border: 1px solid var(--entry-edge); background: #202124;
  cursor: pointer;
  transition: background-color 140ms ease, border-color 140ms ease, transform 180ms cubic-bezier(.2,.75,.25,1);
}
.captcha-refresh:hover:not(:disabled) { background: #313235; border-color: #626369; }
.captcha-refresh:active:not(:disabled) { transform: scale(.985); }
.captcha-refresh:focus-visible { outline: 2px solid #d4d4da; outline-offset: 3px; }
.captcha-refresh:disabled { cursor: default; }
.captcha-refresh img { display: block; width: calc(100% - 19px); height: 36px; object-fit: contain; }
.captcha-placeholder { flex: 1; font-size: .8rem; }
.captcha-refresh-icon { flex-shrink: 0; }
.captcha-error { display: block; margin-top: 6px; color: var(--danger, #edaca7); line-height: 1.45; font-size: .8rem; }
@media (max-width: 440px) { .captcha-row { grid-template-columns: minmax(0, 1fr) 126px; gap: 9px; } }
@media (max-width: 359px) {
  .answer .field-icon { display: none; }
  .answer input#captcha-answer { padding-inline: 10px; }
}
@media (prefers-reduced-motion: no-preference) {
  .captcha-refresh[aria-busy=true] svg { animation: refresh 850ms linear infinite; }
  .captcha-refresh img { animation: reveal 190ms var(--ease-out); }
  @keyframes refresh { to { transform: rotate(1turn); } }
  @keyframes reveal { from { opacity: .4; } }
}
@media (prefers-reduced-motion: reduce) { .captcha-refresh { transition: none; } .captcha-refresh:active:not(:disabled) { transform: none; } }
</style>
