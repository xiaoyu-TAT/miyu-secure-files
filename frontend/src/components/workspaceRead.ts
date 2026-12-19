import { onBeforeUnmount, ref, shallowRef } from 'vue'
import { ApiError, errorMessage } from '../api/workflow'

/**
 * 一块工作区只保留最新读取。新查询、换页或卸载都会中止旧请求；
 * 即使浏览器已收到响应，也须核对请求对象才可改写当前账号的视图。
 * 写操作不通过此函数执行，防止将读取重试误用于业务提交。
 */
export function useWorkspaceRead<T>(sessionExpired: () => void) {
  const data = shallowRef<T>()
  const busy = ref(false)
  const error = ref('')
  let current: AbortController | undefined

  /** 终止在途读取并立即清空上一批数据，包括加载标记和错误，供视图切换或卸载调用。 */
  function clear() {
    current?.abort()
    current = undefined
    data.value = undefined
    error.value = ''
    busy.value = false
  }

  /** 把取消信号交给查询函数。只返回最新的成功结果，过时或失败时不返回数据。401 通知上层退出，其他错误留给当前区域显示。 */
  async function read(fetchData: (signal: AbortSignal) => Promise<T>, retainDuringRefresh = false) {
    // 仅同一账号、同一范围的后台刷新可保留节点，防止正在使用的键盘焦点消失。
    // 切换范围时仍立即清空。刷新失败也清除上次内容，以免把失效数据当作当前结果。
    if (retainDuringRefresh) { current?.abort(); error.value = '' }
    else clear()
    const controller = new AbortController()
    current = controller
    busy.value = true
    try {
      const result = await fetchData(controller.signal)
      if (current === controller) {
        data.value = result
        return result
      }
    } catch (failure) {
      if (current === controller) {
        data.value = undefined
        if (failure instanceof ApiError && failure.status === 401) sessionExpired()
        else error.value = errorMessage(failure)
      }
    } finally {
      // 旧请求结束时，新查询可能仍在进行。只有当前查询能关闭加载提示。
      if (current === controller) busy.value = false
    }
  }

  onBeforeUnmount(clear)
  return { data, busy, error, clear, read }
}
