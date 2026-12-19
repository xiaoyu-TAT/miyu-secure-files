<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import WorkspaceGlyph from './WorkspaceGlyph.vue'

/**
 * 普通文件与受邀分享共用的阅读区域。只接受本次授权请求返回的临时图片地址或纯文本，
 * 不持有文件编号、邀请凭证或下载接口。是否可以读取下一页仍由父组件和服务端决定。
 */
const props = defineProps<{
  image: string
  text?: string
  alt: string
  page: number
  total: number
  busy: boolean
}>()
const emit = defineEmits<{ turn: [page: number], close: [] }>()
const box = ref<HTMLDivElement>()
const frame = ref<HTMLElement>()
const zoom = ref('width')
const decodeFailed = ref(false)
const imageSize = computed(() => zoom.value === 'page' ? undefined :
  { width: zoom.value === 'width' ? '100%' : zoom.value + '%' })

// 父页面翻页会立即释放旧地址。只在新页到达时移动阅读焦点，不把两页拼接到同一滚动区域。
watch([() => props.image, () => props.text], ([image, text]) => {
  decodeFailed.value = false
  if (!image && text === undefined) return
  const area = box.value
  if (!area) return
  area.scrollTop = area.scrollLeft = 0
  area.focus({ preventScroll: true })
  frame.value?.scrollIntoView({ block: 'nearest' })
}, { flush: 'post' })

/** 放大后保留视口中心对应的内容，页面顶部阅读时从顶部开始。只更改当前图片的布局。 */
async function resize(event: Event) {
  const area = box.value
  if (!area) return
  const center = (area.scrollLeft + area.clientWidth / 2) / Math.max(1, area.scrollWidth)
  const top = area.scrollTop / Math.max(1, area.scrollHeight)
  zoom.value = (event.target as HTMLSelectElement).value
  await nextTick()
  if (box.value !== area) return
  area.scrollLeft = center * area.scrollWidth - area.clientWidth / 2
  area.scrollTop = top * area.scrollHeight
}

/** 关闭只释放当前页。再次打开从适宽开始，每次仍由父组件向原接口请求。 */
function close() {
  if (props.busy) return
  zoom.value = 'width'
  emit('close')
}
</script>

<template>
  <section v-if="image || text !== undefined" ref="frame" class="reader" aria-label="预览阅读区" @keydown.esc.prevent.stop="close">
    <div class="reader-tools">
      <div v-if="image && total > 1" class="reader-pages" role="group" aria-label="预览分页">
        <button type="button" aria-label="上一页" title="上一页" :disabled="busy || page <= 1" @click="emit('turn', page - 1)">
          <WorkspaceGlyph name="chevron-right" class="back" />
        </button>
        <span aria-live="polite">第 {{ page }} / {{ total }} 页</span>
        <button type="button" aria-label="下一页" title="下一页" :disabled="busy || page >= total" @click="emit('turn', page + 1)">
          <WorkspaceGlyph name="chevron-right" />
        </button>
      </div>
      <span v-else class="format">{{ image ? '图片预览' : '文本预览' }}</span>
      <select v-if="image" :value="zoom" aria-label="预览缩放" @change="resize">
        <option value="width">适应宽度</option>
        <option value="page">完整页面</option>
        <option v-for="ratio in [125, 150, 200, 250, 300]" :key="ratio" :value="String(ratio)">{{ ratio }}%</option>
      </select>
      <button type="button" aria-label="关闭预览" title="关闭预览（Esc）" :disabled="busy" @click="close">
        <WorkspaceGlyph name="close" />
      </button>
    </div>
    <div ref="box" class="reader-page" tabindex="0" role="region" :aria-label="alt + '内容'">
      <pre v-if="text !== undefined" class="preview-text">{{ text }}</pre>
      <p v-else-if="decodeFailed" role="alert" class="notice">这页图片未能显示。请关闭预览后重试。</p>
      <img v-else :key="image" :src="image" :alt="alt" class="preview-image" :class="{ whole: zoom === 'page' }"
        :style="imageSize" @error="decodeFailed = true" />
    </div>
  </section>
</template>

<style scoped>
.reader { min-width: 0; overflow: hidden; border: 1px solid var(--border); border-radius: 9px; background: var(--field); scroll-margin: 14px; }
.reader-tools, .reader-pages { display: flex; align-items: center; gap: 6px; }
.reader-tools { flex-wrap: wrap; padding: 6px 8px; border-bottom: 1px solid var(--border); background: var(--sidebar); }
.reader-tools > :first-child { margin-right: auto; }
.reader-tools .format { padding-left: 8px; color: var(--muted); font-size: .86rem; }
.reader-tools button { display: inline-grid; place-items: center; border: 0; background: transparent; color: var(--text); border-radius: 6px; width: 36px; height: 36px; cursor: pointer; }
.reader-tools button:hover:not(:disabled) { background: var(--raised); }
.reader-tools button:disabled { color: var(--quiet); opacity: .55; cursor: default; }
.reader-tools .back { transform: rotate(180deg); }
.reader-pages { font-size: .86rem; font-variant-numeric: tabular-nums; }
.reader .reader-tools select { width: auto; min-height: 36px; font-size: .86rem; padding-block: 4px; }
.reader-page { overflow: auto; max-height: 68vh; max-height: min(68dvh, 1100px); }
.reader-page:focus-visible { outline: 2px solid var(--focus); outline-offset: -2px; }
.preview-text { margin: 0; padding: 16px; white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.7; }
.preview-image { display: block; margin: 0 auto; max-width: none; height: auto; }
.preview-image.whole { width: auto; max-width: 100%; max-height: 68vh; max-height: min(68dvh, 1100px); object-fit: contain; }
@media (max-width: 720px) {
  .reader-tools { gap: 4px; padding: 4px; }
  .reader-tools button { min-width: 44px; min-height: 44px; }
  .reader .reader-tools select { min-height: 44px; }
}
@media (max-width: 460px) {
  .reader-pages { width: 100%; justify-content: space-between; }
  .reader .reader-tools select { margin-left: auto; }
  .reader-tools .format:has(+ select) { display: none; }
}
</style>
