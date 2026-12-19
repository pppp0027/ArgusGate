import { computed, ref } from 'vue'
import { defineStore } from 'pinia'

import { center, centerError, onExpired, type Publication, type Session } from '@/api/center'

export const useCenterStore = defineStore('center', () => {
  const session = ref<Session | null>(null)
  const checking = ref(true)
  const authError = ref('')
  const expiredMessage = ref('')
  const publication = ref<Publication | null>(null)
  const publicationError = ref('')
  const publicationLoading = ref(false)
  const mutationVersion = ref(0)
  const remaining = ref(0)

  let deadline = 0
  let expiryTimer: number | undefined
  let countdownTimer: number | undefined
  let removeInterceptor: (() => void) | undefined
  let publicationRequest = 0

  const authenticated = computed(() => session.value !== null)

  function clearTimers() {
    if (expiryTimer !== undefined) window.clearTimeout(expiryTimer)
    if (countdownTimer !== undefined) window.clearInterval(countdownTimer)
    expiryTimer = undefined
    countdownTimer = undefined
  }

  function syncCountdown() {
    if (!session.value) return
    remaining.value = Math.max(0, Math.ceil((deadline - Date.now()) / 1000))
    if (remaining.value <= 0) expire()
  }

  function scheduleExpiry() {
    clearTimers()
    deadline = Date.now() + remaining.value * 1000
    expiryTimer = window.setTimeout(syncCountdown, remaining.value * 1000 + 50)
    countdownTimer = window.setInterval(syncCountdown, 1000)
  }

  function resetData() {
    publication.value = null
    publicationError.value = ''
    publicationRequest++
  }

  function applySession(next: Session) {
    session.value = next
    remaining.value = next.remainingSeconds
    expiredMessage.value = ''
    authError.value = ''
    scheduleExpiry()
  }

  function installExpiryHandler() {
    removeInterceptor?.()
    removeInterceptor = onExpired(() => expire())
  }

  function teardown() {
    clearTimers()
    removeInterceptor?.()
    removeInterceptor = undefined
  }

  function expire(message = '会话已过期，请重新登录') {
    clearTimers()
    session.value = null
    remaining.value = 0
    authError.value = ''
    expiredMessage.value = message
    resetData()
  }

  async function restore() {
    checking.value = true
    installExpiryHandler()
    try {
      applySession(await center.session())
    } catch {
      session.value = null
      clearTimers()
    } finally {
      checking.value = false
    }
  }

  async function login(token: string) {
    authError.value = ''
    expiredMessage.value = ''
    try {
      applySession(await center.login(token))
      installExpiryHandler()
      return true
    } catch (failure) {
      authError.value = centerError(failure)
      return false
    }
  }

  async function logout() {
    try {
      await center.logout()
    } catch {
      // The local session is still cleared if the server session already expired.
    }
    clearTimers()
    session.value = null
    remaining.value = 0
    expiredMessage.value = ''
    authError.value = ''
    resetData()
  }

  async function loadPublication() {
    const request = ++publicationRequest
    publicationLoading.value = true
    try {
      const next = await center.publication()
      if (request !== publicationRequest || !session.value) return
      publication.value = next
      publicationError.value = ''
    } catch (failure) {
      if (request !== publicationRequest || !session.value) return
      publicationError.value = centerError(failure)
    } finally {
      if (request === publicationRequest) publicationLoading.value = false
    }
  }

  function invalidate() {
    mutationVersion.value++
    void loadPublication()
  }

  return {
    session,
    checking,
    authenticated,
    authError,
    expiredMessage,
    publication,
    publicationError,
    publicationLoading,
    mutationVersion,
    remaining,
    restore,
    login,
    logout,
    expire,
    installExpiryHandler,
    teardown,
    loadPublication,
    invalidate,
  }
})
