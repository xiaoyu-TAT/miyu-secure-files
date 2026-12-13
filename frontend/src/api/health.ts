/** 健康探测独立于业务契约的 /api/v1 路径，不携带登录 Cookie 或访问令牌。 */
export const healthEndpoint = '/actuator/health'

/**
 * 请求 Spring Boot Actuator。仅当 HTTP 成功且响应明确为 UP 时表明服务可用，
 * 因此 Vite 的错误页、无效 JSON 和其他健康状态都会作为失败返回给组件。
 *
 * @param signal 由组件在销毁时取消，另设 5 秒超时，避免界面一直停留在加载状态。
 * @returns 服务报告可用时完成，否则拒绝 Promise。
 */
export async function checkBackendHealth(signal: AbortSignal): Promise<void> {
  const response = await fetch(healthEndpoint, {
    headers: { Accept: 'application/json' },
    cache: 'no-store',
    credentials: 'omit',
    signal: AbortSignal.any([signal, AbortSignal.timeout(5_000)]),
  })

  if (!response.ok) {
    throw new Error(`健康检查返回 HTTP ${response.status}`)
  }

  // 先按未知数据解析再逐层检查，避免把代理返回的其他 JSON 对象误判为正常。
  const result: unknown = await response.json()
  if (typeof result !== 'object' || result === null || !('status' in result) || result.status !== 'UP') {
    throw new Error('健康检查未返回 UP 状态')
  }
}
