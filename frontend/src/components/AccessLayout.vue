<script setup lang="ts">
import { ref } from 'vue'
import brandIcon from '../assets/brand.svg'
import HarbourScene from './HarbourScene.vue'

/**
 * 首页、登录和改密的公共外壳。优先渲染右侧操作区，使 Tab 先进入表单。
 * 左侧说明完全由本地文案驱动，用户主动换页时才更新，避免输入中途切换内容。
 */
const secure = window.location.protocol === 'https:'
// 说明与登录表单分开。原生对话框负责约束焦点与 Esc 关闭，不读取任何表单值或调用业务接口。
const privacy = ref<HTMLDialogElement>()
// name 是章节入口，title 和 detail 是当前说明。下标同时控制插画方向。
const chapters = [
  { name: '指定分享', title: '让文件抵达对的人', detail: '指定收件人，设置预览或下载权限，分享随时可撤销。' },
  { name: '访问审批', title: '按需申请，按时收回', detail: '员工申请查看或下载。审批人核对新增权限，决定是否批准和授权期限。' },
  { name: '审计追溯', title: '每次访问，有迹可循', detail: '审计员可从一次下载或拒绝记录，追溯到相关文件和授权。' },
]
const current = ref(0)
// 暂停时记住此刻的灯束方向，翻阅其他介绍也保持画面静止。恢复后再转向新章节。
const pausedAt = ref<number | null>(null)

/** 在暂停和跟随当前章节之间切换，章节索引 0 也表示有效的暂停位置。 */
function toggleMotion() {
  pausedAt.value = pausedAt.value === null ? current.value : null
}

/** 接收向前或向后的步长，通过取余让首尾章节相接。 */
function step(direction: number) {
  current.value = (current.value + direction + chapters.length) % chapters.length
}
</script>

<template>
  <main class="access-page" aria-labelledby="login-title">
    <section class="entry">
      <div class="access-form">
        <slot />
        <p v-if="secure" class="connection">
          <svg aria-hidden="true" width="16" height="16" viewBox="0 0 20 20" fill="none">
            <path d="M5.5 8V6a4.5 4.5 0 1 1 9 0v2M5 8h10a1.5 1.5 0 0 1 1.5 1.5v7A1.5 1.5 0 0 1 15 18H5a1.5 1.5 0 0 1-1.5-1.5v-7A1.5 1.5 0 0 1 5 8ZM10 12v2" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"/>
          </svg>
          HTTPS 加密连接
          <span aria-hidden="true">·</span>
          <button class="privacy-link" type="button" aria-haspopup="dialog" @click="privacy?.showModal()">隐私说明</button>
        </p>
        <dialog v-if="secure" ref="privacy" aria-labelledby="privacy-title" class="privacy">
          <header>
            <h2 id="privacy-title">隐私说明</h2>
            <button type="button" autofocus aria-label="关闭隐私说明" @click="privacy?.close()">
              <svg width="18" height="18" viewBox="0 0 20 20" fill="none" aria-hidden="true">
                <path d="m5 5 10 10M5 15 15 5" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/>
              </svg>
            </button>
          </header>
          <p>本机工作台用于演示。请使用演示账号和合成文件，避免填写真实个人信息。</p>
          <h3>身份与访问记录</h3>
          <p>账号或邮箱用于登录。选择申请人或收件人时显示姓名和成员号，系统通过内部编号区分账号。审批人可查看申请理由。系统记录操作、结果、时间和来源 IP，便于追溯访问。</p>
          <h3>保存与清理</h3>
          <p>上传或将历史版本恢复为新版时，系统会在本机检测文件内容。检测不通过或服务不可用时不会保存新版本。</p>
          <p>在此页面登录的会话最长 8 小时。仅在通过接口明确启用持续登录时，会话才可延长至 7 天。退出后会话失效。文件和审计记录仍保留，按各自的留存要求处理。</p>
          <h3>校园问答的联网选项</h3>
          <p>如果组织启用了校园问答的联网功能，提交问题时可能会把清洗后的搜索词发给 DeepSeek，生成摘要时还可能发送公开网页片段。清洗可能遗漏个人信息，请只询问公开事项。</p>
          <h3>查阅、更正或删除</h3>
          <p>请通过组织内部渠道联系管理员，说明涉及的记录和处理诉求。管理员核验身份后按留存要求处理。请勿提供密码、验证码或分享链接。</p>
        </dialog>
      </div>
    </section>
    <section class="island" aria-label="密屿企业安全文件管理">
      <HarbourScene :paused="pausedAt !== null" :chapter="pausedAt ?? current" />
      <header class="masthead">
        <div class="wordmark">
          <img :src="brandIcon" alt="" width="38" height="38" />
          <span>密屿</span><span lang="en">Miyu</span>
        </div>
        <button class="motion" type="button" :aria-label="pausedAt !== null ? '播放灯塔动画' : '暂停灯塔动画'"
          :title="pausedAt !== null ? '播放灯塔动画' : '暂停灯塔动画'" @click="toggleMotion">
          <svg viewBox="0 0 20 20" width="18" height="18" aria-hidden="true" fill="currentColor">
            <path v-if="pausedAt !== null" d="M5.7 3.3q0-1 1-.44L17 9.36q1 .64 0 1.28L6.7 17.14q-1 .56-1-.44Z" />
            <path v-else d="M6.7 4.6v10.8m6.6-10.8v10.8" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" />
          </svg>
        </button>
      </header>
      <div class="stories">
        <div class="caption" aria-live="polite" aria-atomic="true">
          <Transition name="chapter">
            <div :key="current">
              <h2>{{ chapters[current].title }}</h2>
              <p>{{ chapters[current].detail }}</p>
            </div>
          </Transition>
        </div>
        <div class="story-controls">
          <div class="positions">
            <button v-for="(chapter, index) in chapters" :key="chapter.name" type="button"
              :aria-label="chapter.name" :aria-current="index === current ? 'true' : undefined"
              @click="current = index"></button>
          </div>
          <button class="previous" type="button" aria-label="上一条介绍" @click="step(-1)">
            <svg width="20" height="20" viewBox="0 0 20 20" aria-hidden="true">
              <path d="M16.5 10h-13m5.5-5.5L3.5 10 9 15.5" />
            </svg>
          </button>
          <button class="next" type="button" aria-label="下一条介绍" @click="step(1)">
            <svg width="20" height="20" viewBox="0 0 20 20" aria-hidden="true">
              <path d="M3.5 10h13M11 4.5l5.5 5.5-5.5 5.5" />
            </svg>
          </button>
        </div>
      </div>
    </section>
  </main>
</template>

<style scoped>
.access-page {
  --entry-height: 48px;
  --entry-radius: 10px;
  --entry-text: #f5f5f6;
  --entry-edge: #505055;
  min-height: 100vh; min-height: 100svh;
  display: grid; grid-template-columns: minmax(0, 1.14fr) minmax(420px, 1fr);
  grid-template-areas: "island entry";
  padding: 18px; max-width: 1920px; margin-inline: auto;
  background: var(--canvas); color: var(--entry-text); -webkit-font-smoothing: antialiased;
}
.access-page ::selection { background: #efeae0; color: var(--canvas); }
.entry { grid-area: entry; display: grid; align-items: center; justify-items: center; padding: 50px 40px; }
.access-form { width: min(100%, 394px); min-width: 0; }
.connection {
  display: flex; align-items: center; justify-content: center; gap: 7px;
  margin-top: 26px; color: var(--quiet); font-size: .8rem; line-height: 20px;
}
.privacy-link {
  min-height: 44px; padding: 4px 2px; background: none; border: 0; color: var(--entry-text); font: inherit;
  cursor: pointer; text-underline-offset: 4px;
}
.privacy-link:hover, .privacy-link:focus-visible { text-decoration: underline; }
.privacy {
  width: min(480px, calc(100vw - 32px)); max-height: calc(100dvh - 48px); overflow: auto;
  margin: auto; border-radius: 18px; border: 1px solid #464648; padding: clamp(18px, 4vw, 28px);
  color: var(--entry-text); background: #242426; overscroll-behavior: contain;
}
.privacy::backdrop { background: #000a; }
.privacy header { display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px; }
.privacy header button {
  display: grid; place-items: center; border: 0; border-radius: 50%; background: #ffffff10; color: inherit;
  cursor: pointer; width: 44px; height: 44px;
}
.privacy h2 { font-size: 1.2rem; }
.privacy h3 { margin: 18px 0 4px; font-size: .95rem; }
.privacy p { font-size: .9rem; line-height: 1.75; color: #d3d3d6; }
.island {
  grid-area: island; position: relative; isolation: isolate; display: flex; flex-direction: column;
  justify-content: space-between; gap: 48px; min-width: 0; min-height: clamp(580px, 38vw, 730px);
  overflow: hidden; border-radius: 20px; background: #0c0d10;
  padding: clamp(28px, 3vw, 54px) clamp(28px, 3.6vw, 64px);
}
.masthead, .stories { position: relative; }
.masthead, .wordmark, .story-controls, .positions { display: flex; align-items: center; }
.masthead { justify-content: space-between; }
.wordmark { gap: 10px; font-size: 1.54rem; font-weight: 650; line-height: 1.2; }
.wordmark img { margin-left: -4px; }
.wordmark [lang] { font-size: 1.25rem; color: #dedcda; font-weight: 490; letter-spacing: -.028em; }
.island button {
  color: inherit; border: 1px solid #ffffff54; background: #1010124d; cursor: pointer;
  border-radius: 50%; padding: 0; width: 44px; height: 44px; display: grid; place-items: center;
  transition: background-color 150ms, border-color 150ms;
}
.island .motion { border-color: #ffffff38; color: #e7e5e3; }
.caption { display: grid; }
.caption > div { grid-area: 1/1; }
.caption h2 { font-size: clamp(1.8rem, 2.78vw, 3rem); font-weight: 590; letter-spacing: -.02em; line-height: 1.35; }
.caption p { margin-top: 12px; color: #d4d3d3; font-size: 1rem; line-height: 1.7; text-wrap: pretty; }
.story-controls { margin-top: clamp(20px, 4svh, 46px); gap: 12px; }
.story-controls svg { fill: none; stroke: currentColor; stroke-width: 1.5; stroke-linecap: round; stroke-linejoin: round; }
.positions { margin-right: auto; margin-left: -4px; }
.positions button { width: 46px; background: transparent; border: 0; border-radius: 8px; }
.positions button::before {
  content: ""; display: block; width: 38px; height: 3px; border-radius: 2px;
  background: #ffffff50; transition: background-color 280ms;
}
.positions button[aria-current]::before { background: #fffbf5; }
@media (hover: hover) {
  .island :is(.motion, .previous, .next):hover { background: #ffffff26; border-color: #ffffffb0; }
  .positions button:hover::before { background: #fffbf5; }
}
.island button:active { background: #ffffff40; }
@media (prefers-reduced-motion: no-preference) {
  .chapter-enter-active { transition: transform 380ms var(--ease-out) 50ms, opacity 230ms ease 90ms; }
  .chapter-leave-active { transition: transform 180ms var(--ease-out), opacity 140ms ease; }
  .chapter-enter-from { transform: translateY(14px); opacity: 0; }
  .chapter-leave-to { transform: translateY(-12px); opacity: 0; }
  .story-controls svg { transition: transform 180ms var(--ease-out); }
  .previous:active svg { transform: translateX(-3px); }
  .next:active svg { transform: translateX(3px); }
}
@media (prefers-reduced-motion: reduce) {
  .island .motion { display: none; }
  .island button, .positions button::before { transition: none; }
}
@media (max-width: 1100px) {
  .access-page { grid-template-columns: minmax(0,1fr) minmax(388px, 1fr); }
  .entry { padding-inline: 36px 22px; }
  .caption p { font-size: .9rem; min-height: 3.4em; }
}
@media (max-width: 820px) {
  .access-page {
    grid-template-areas: "island" "entry"; grid-template-columns: minmax(0, 1fr);
    grid-template-rows: clamp(150px, 31svh, 316px) 1fr; padding: 0; max-width: 520px;
  }
  .entry { padding: 20px 26px max(28px, env(safe-area-inset-bottom)); align-items: start; }
  .island { padding: max(14px, env(safe-area-inset-top)) 22px 0; border-radius: 0; min-height: 0; }
  .wordmark { font-size: 1.25rem; gap: 7px; }
  .wordmark [lang] { font-size: 1rem; }
  .wordmark img { width: 30px; height: 30px; }
  .stories { display: none; }
}
@media (max-width: 820px) and (max-height: 720px) {
  .access-page { grid-template-rows: clamp(110px, 24svh, 168px) 1fr; }
  .entry { padding: 12px 22px 18px; }
  .connection { margin-top: 16px; }
}
/* 手机横屏和原生放大后的窄桌面，让两栏并排，登录动作尽量留在首屏。 */
@media (min-width: 680px) and (max-height: 520px) {
  .access-page {
    grid-template-areas: "island entry"; grid-template-rows: auto;
    grid-template-columns: minmax(0, 1fr) minmax(362px, 51%); padding: 10px; max-width: 1320px;
    --entry-height: 44px;
  }
  .island { min-height: 0; padding: 14px 18px; border-radius: 14px; }
  .stories { display: none; }
  .entry { align-items: center; padding: 6px 12px 6px 22px; }
  .connection { margin-top: 14px; }
}
</style>
