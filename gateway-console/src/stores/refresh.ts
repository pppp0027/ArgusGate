import { defineStore } from 'pinia'
import { onScopeDispose, ref, shallowRef, watch } from 'vue'
import { errorMessage } from '@/api/client'

export const useRefreshStore = defineStore('refresh', () => {
  const seconds = ref(5)
  const tick = ref(0)
  const refresh = () => tick.value++
  return { seconds, tick, refresh }
})

export function useAutoRefresh() {
  const refresh = useRefreshStore()
  watch(
    () => refresh.seconds,
    (delay, _, onCleanup) => {
      if (!delay) return
      const timer = window.setInterval(refresh.refresh, delay * 1000)
      onCleanup(() => window.clearInterval(timer))
    },
    { immediate: true },
  )
  return refresh
}

// Keep the last render during a refresh. A changed query must never show the old result.
export function resource<T>(request: (signal: AbortSignal) => Promise<T>) {
  const data = shallowRef<T>()
  const error = ref('')
  const pending = ref(false)
  let active: AbortController | undefined
  function cancel() {
    active?.abort()
    pending.value = false
  }
  async function load(reset = false) {
    cancel()
    if (reset) data.value = undefined
    const controller = new AbortController()
    active = controller
    pending.value = true
    try {
      const result = await request(controller.signal)
      if (controller.signal.aborted) return
      data.value = result
      error.value = ''
    } catch (failure) {
      if (controller.signal.aborted) return
      data.value = undefined
      error.value = errorMessage(failure)
    } finally {
      if (!controller.signal.aborted) pending.value = false
    }
  }
  return { data, error, pending, load, cancel }
}

export function usePolling(store: { load: () => Promise<void>; cancel: () => void }) {
  const refresh = useRefreshStore()
  watch(
    () => refresh.tick,
    () => store.load(),
    { immediate: true },
  )
  onScopeDispose(store.cancel)
}
