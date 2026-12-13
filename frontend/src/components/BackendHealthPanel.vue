<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { checkBackendHealth, healthEndpoint } from '../api/health'

/** HTTP 岗位预览的连通性面板。检查中、服务正常或检查失败三种状态同时控制说明文字和状态点。 */
type Status = 'checking' | 'available' | 'failed'

const status = ref<Status>('checking')
let pending: AbortController | undefined

// 同一时刻只保留一次检查。每次重试先进入加载态，再根据当前请求结果更新页面；
// 组件卸载时取消请求，迟到的结果不会再写入状态。健康状态不用于授予业务权限。
async function refreshHealth() {
  if (pending) return

  const controller = new AbortController()
  pending = controller
  status.value = 'checking'

  try {
    await checkBackendHealth(controller.signal)
    if (!controller.signal.aborted) status.value = 'available'
  } catch {
    if (!controller.signal.aborted) status.value = 'failed'
  } finally {
    pending = undefined
  }
}

onMounted(refreshHealth)
onUnmounted(() => pending?.abort())
</script>

<template>
  <section class="health-panel panel" aria-labelledby="health-title">
    <div class="health-head">
      <div>
        <h2 id="health-title">后端连通检查</h2>
        <code>GET {{ healthEndpoint }}</code>
      </div>
      <button type="button" class="secondary-button" :disabled="status === 'checking'" @click="refreshHealth">
        重新检查
      </button>
    </div>

    <div class="health-result" :data-status="status" role="status" aria-atomic="true">
      <span class="status-indicator" aria-hidden="true"></span>
      <div v-if="status === 'checking'">
        <strong>正在检查</strong>
        <p>正在等待本机 Spring Boot 响应。</p>
      </div>
      <div v-else-if="status === 'available'">
        <strong>服务可用</strong>
        <p>Spring Boot 已返回健康状态 UP。</p>
      </div>
      <div v-else>
        <strong>连接失败</strong>
        <p>确认后端已在 127.0.0.1:8080 启动，然后重新检查。</p>
      </div>
    </div>
  </section>
</template>
