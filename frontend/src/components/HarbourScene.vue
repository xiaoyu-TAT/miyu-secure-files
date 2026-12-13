<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import harbour from '../assets/harbour.webp'
import smallHarbour from '../assets/harbour-small.webp'

/**
 * 首屏的灯塔场景。插画与光影共用正方形坐标系，改变视窗时一起裁切，灯室始终对齐。
 * 父层只传入暂停意愿和介绍序号，动画不读取表单，也不参与会话或权限判断。
 */
defineProps<{
  paused: boolean;  // 用户手动暂停的意愿，另会叠加页面和视口的可见状态
  chapter: number   // 介绍页序号，决定灯束方向
}>()
const stage = ref<HTMLElement>()
const visible = ref(true)
const hidden = ref(document.hidden)
let observer: IntersectionObserver | undefined

// 切到后台或把手机上的画面滚出视口时冻结时间，回来后从原位置继续。
function syncVisibility() { hidden.value = document.hidden }
onMounted(() => {
  document.addEventListener('visibilitychange', syncVisibility)
  if (!stage.value || !('IntersectionObserver' in window)) return
  observer = new IntersectionObserver(([entry]) => { visible.value = entry.isIntersecting })
  observer.observe(stage.value)
})
// 离开登录界面后解除观察和监听，避免后台回调继续持有已销毁的插画节点。
onBeforeUnmount(() => {
  observer?.disconnect()
  document.removeEventListener('visibilitychange', syncVisibility)
})
</script>

<template>
  <div ref="stage" class="scenery" :class="{ still: paused || hidden || !visible }" aria-hidden="true">
    <div class="plate">
      <picture>
        <source media="(max-width: 900px)" :srcset="smallHarbour" />
        <img :src="harbour" alt="" width="1254" height="1254" fetchpriority="high" />
      </picture>
      <svg viewBox="0 0 1254 1254" fill="none" focusable="false">
        <defs>
          <linearGradient id="beam" x1="0" x2="1" y1="0" y2="0">
            <stop stop-color="#fff3ce" stop-opacity=".75" />
            <stop offset=".24" stop-color="#ffd693" stop-opacity=".3" />
            <stop offset="1" stop-color="#ffd997" stop-opacity="0" />
          </linearGradient>
          <radialGradient id="lantern">
            <stop stop-color="#fff7c9" />
            <stop offset=".14" stop-color="#ffd788" stop-opacity=".82" />
            <stop offset=".5" stop-color="#ffb859" stop-opacity=".19" />
            <stop offset="1" stop-color="#ffad49" stop-opacity="0" />
          </radialGradient>
        </defs>
        <!-- 从灯室向海面投射。外层改变投影角度，内层模拟光锥转向观察者时的缩短和增亮。 -->
        <g transform="translate(790 408)">
          <g class="bearing" :data-chapter="chapter">
            <g class="beam" fill="url(#beam)">
              <path d="M0 -11 710 -122V122L0 11Z" opacity=".45" />
              <path d="M0 -8 680 -95V95L0 8Z" opacity=".48" />
              <path d="M0 -4 600 -49V49L0 4Z" opacity=".28" />
            </g>
          </g>
          <circle class="flare" r="100" fill="url(#lantern)" />
        </g>
        <!-- 只点亮月光和灯光下的短波峰，保留木刻的岸线和原有纹理。 -->
        <g stroke-linecap="round" stroke="#ffebc2" stroke-width="2">
          <path class="glint" d="M268 821h58m24 0h7m36 8h55m-156 30h31m21 9h71m-163 15h62m49 9h20m-56 31h51m20 0h11m-129 32h30m16 7h55" />
          <path class="glint reverse" d="M380 818h42m-103 21h63m-140 10h18m79 31h27m44 1h42m-155 21h51m60 9h16m-25 30h51m-100 42h40m-93 17h26" />
          <path class="glint far" d="M760 819h28m-7 24h47m-85 10h13m8 17h58m-35 13h12m-60 13h26m-15 23h44m14 20h30" />
        </g>
        <g fill="#fff5df">
          <path class="star" d="M870 162l1.6 7.5 6.4 1.5-6.4 1.5-1.6 7.5-1.6-7.5-6.4-1.5 6.4-1.5Z" />
          <path class="star second" d="M195 298l1 5 5 1-5 1-1 5-1-5-5-1 5-1Z" />
          <path class="star third" d="M1043 329l1 6 6 1-6 1-1 6-1-6-6-1 6-1Z" />
        </g>
      </svg>
    </div>
  </div>
</template>

<style scoped>
.scenery { position: absolute; inset: 0; container-type: size; overflow: hidden; pointer-events: none; }
.plate {
  position: absolute; width: clamp(100%, 94cqh, 146%); aspect-ratio: 1;
  left: 50%; top: 55%; transform: translate(-50%, -61%);
}
.plate picture, .plate img, .plate svg { position: absolute; inset: 0; width: 100%; height: 100%; display: block; }
.scenery::after {
  content: ""; position: absolute; inset: 0;
  background: linear-gradient(to bottom, #10101266, transparent 18%, transparent 55%, #0c0d10db 81%, #0c0d10f2);
}
.bearing { transform: rotate(-8deg); }
.glint, .star { opacity: .45; }
.flare { opacity: .8; }
@container (aspect-ratio > 1.1) {
  .plate { top: 60%; }
}
/* 竖屏平板的窄画幅保留月亮和灯室，上下延续暗部，避免正方形原图露出接缝。 */
@container (aspect-ratio < 0.64) {
  .plate { mask-image: linear-gradient(transparent, black 19%, black 72%, transparent); }
}
@media (prefers-reduced-motion: no-preference) {
  .bearing { transition: transform 700ms cubic-bezier(.22,.8,.25,1); }
  .bearing[data-chapter="1"] { transform: rotate(9deg); }
  .bearing[data-chapter="2"] { transform: rotate(-18deg); }
  .beam { animation: sweep 15s ease-in-out infinite; }
  .flare { animation: lamp 15s ease-in-out infinite; }
  .glint { animation: shimmer 3.8s ease-in-out infinite alternate; }
  .reverse { animation-delay: -3s; animation-duration: 4.4s; }
  .far { animation-delay: -1.8s; animation-duration: 3.3s; }
  .star { animation: glimmer 5s ease-in-out infinite; }
  .second { animation-delay: -1.7s; }
  .third { animation-delay: -3.4s; }
  .still svg * { animation-play-state: paused; }
}
@keyframes sweep {
  0%, 100% { transform: rotate(-3deg) scaleX(1); opacity: .8; }
  24% { transform: rotate(1deg) scaleX(.08); opacity: .12; }
  50% { transform: rotate(7deg) scaleX(-1); opacity: .68; }
  76% { transform: rotate(1deg) scaleX(.08); opacity: .08; }
}
@keyframes lamp {
  0%, 50%, 100% { opacity: .66; transform: scale(.87); }
  24% { opacity: 1; transform: scale(1.42); }
  76% { opacity: .42; transform: scale(.7); }
}
@keyframes glimmer { 0%, 100% { opacity: .12; } 36% { opacity: .95; } 65% { opacity: .28; } }
@keyframes shimmer {
  0% { opacity: .04; transform: translate(-15px, -2px); }
  46% { opacity: .8; }
  100% { opacity: .05; transform: translate(17px, 2px); }
}
@media (max-width: 820px) {
  /* 在短屏上给品牌留出固定的夜空，避免浅色月面与白色字标重叠。 */
  .plate { width: 100%; top: max(52%, calc(55px + 12.6cqw)); transform: translate(-50%, -38%); }
  .scenery::after { background: linear-gradient(0deg, var(--canvas), transparent 31%, transparent 65%, #1010129c); }
}
@media (min-width: 680px) and (max-width: 820px) and (max-height: 520px) {
  .plate { width: 139%; top: 47%; transform: translate(-50%, -56%); }
  .scenery::after { background: linear-gradient(0deg, #0c0d10, transparent 35%, transparent 65%, #10101299); }
}
</style>
