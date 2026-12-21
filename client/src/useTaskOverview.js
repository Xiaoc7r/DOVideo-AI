import { computed, ref, watch, onScopeDispose } from 'vue'
import { apiRequest, captureAuthSession } from './api.js'

export function taskKey(task) {
  return JSON.stringify(
    task.type === 'text' ? [task.id, 'text'] : [task.id, 'ai', task.mode, task.goal],
  )
}

export function mergeTasks(...sources) {
  const tasks = new Map()
  for (const source of sources) for (const task of source) tasks.set(taskKey(task), task)
  return [...tasks.values()]
}

// Restore a library-wide snapshot without opening one SSE connection per job.
// Snapshots never issue commands and are invalidated when ownership changes.
export function useTaskOverview({ currentUser, demo, streaming, pending }) {
  const remote = ref([])
  const recent = ref([])
  const error = ref(false)
  const active = computed(() => mergeTasks(remote.value, streaming.value, pending.value))
  const ended = computed(() => {
    const keys = new Set(active.value.map(taskKey))
    return recent.value.filter((t) => !keys.has(taskKey(t)))
  })
  let request,
    timer,
    failures = 0
  const canRead = () =>
    !demo && currentUser.value?.id && !document.hidden && navigator.onLine !== false
  function cancel() {
    clearTimeout(timer)
    request?.abort()
    request = null
  }
  function schedule() {
    clearTimeout(timer)
    if (!canRead()) return
    if (failures && failures <= 3) timer = setTimeout(refresh, 3000 * 2 ** (failures - 1))
    else if (!failures && remote.value.length) timer = setTimeout(refresh, 15000)
  }
  function remember(task) {
    recent.value = [task, ...recent.value.filter((t) => taskKey(t) !== taskKey(task))].slice(0, 5)
  }
  function finish(task) {
    cancel()
    remote.value = remote.value.filter((t) => taskKey(t) !== taskKey(task))
    remember(task)
    schedule()
  }
  function park(task) {
    cancel()
    remote.value = mergeTasks(remote.value, [task])
    schedule()
  }
  function forget(id) {
    cancel()
    remote.value = remote.value.filter((t) => t.id !== id)
    recent.value = recent.value.filter((t) => t.id !== id)
    schedule()
  }
  async function refresh() {
    if (request || !canRead()) return
    clearTimeout(timer)
    const attempt = new AbortController()
    request = attempt
    const session = captureAuthSession()
    const current = () => request === attempt && session()
    try {
      const response = await apiRequest('/analysis/active-tasks', {
        signal: attempt.signal,
        cache: 'no-store',
      })
      if (!current()) return
      if (!response.ok) throw new Error('unavailable')
      const items = await response.json()
      if (!current()) return
      if (!Array.isArray(items)) throw new Error('invalid snapshot')
      const live = new Set(streaming.value.map(taskKey))
      const snapshot = items.filter(
        (t) => t?.id && (t.type === 'text' || (t.type === 'ai' && t.goal && t.mode && t.runId)),
      )
      const keys = new Set(snapshot.map(taskKey))
      for (const old of remote.value) {
        if (!keys.has(taskKey(old)) && !live.has(taskKey(old))) remember({ ...old, state: 'ENDED' })
      }
      remote.value = snapshot.filter((t) => !live.has(taskKey(t)))
      recent.value = recent.value.filter((t) => !keys.has(taskKey(t)))
      failures = 0
      error.value = false
    } catch {
      if (!current()) return
      failures++
      error.value = true
    } finally {
      if (request === attempt) {
        request = null
        schedule()
      }
    }
  }
  function reset() {
    cancel()
    failures = 0
    remote.value = []
    recent.value = []
    error.value = false
  }
  watch(
    currentUser,
    () => {
      reset()
      void refresh()
    },
    { flush: 'sync' },
  )
  watch(
    streaming,
    (tasks) => {
      const live = new Set(tasks.map(taskKey))
      remote.value = remote.value.filter((t) => !live.has(taskKey(t)))
    },
    { flush: 'sync' },
  )
  function visibility() {
    if (document.hidden) cancel()
    else void refresh()
  }
  document.addEventListener('visibilitychange', visibility)
  onScopeDispose(() => {
    document.removeEventListener('visibilitychange', visibility)
    cancel()
  })
  return {
    active,
    ended,
    error,
    refresh,
    finish,
    park,
    forget,
    clearRecent: () => {
      recent.value = []
    },
  }
}
