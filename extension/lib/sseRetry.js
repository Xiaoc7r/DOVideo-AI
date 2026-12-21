/**
 * 4xx 中除请求超时与限流外都不会自行恢复；网络错误和服务端错误继续退避重连。
 */
export function isTerminalStatus(status) {
  return status >= 400 && status < 500 && status !== 408 && status !== 429
}

// Bounded jitter keeps simultaneous tabs/extension panels from reconnecting in lockstep.
// Retry-After can contain delta seconds or an HTTP date. Only a stream GET is retried.
export function reconnectDelay(attempt, retryAfter, now = Date.now(), random = Math.random) {
  const hint = retryAfter?.trim() || ''
  let minimum = 0
  if (/^[0-9]+$/.test(hint)) minimum = Number(hint) * 1000
  else if (hint.endsWith('GMT')) minimum = Date.parse(hint) - now
  if (!Number.isFinite(minimum)) minimum = 0
  const backoff = Math.min(15_000, 1000 * 2 ** Math.min(attempt, 4))
  const spread = Math.floor(backoff * 0.25 * random())
  return Math.min(120000, Math.max(backoff, minimum) + spread)
}

export function waitForRetry(delay, signal) {
  if (signal.aborted) return Promise.resolve()
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      if (globalThis.navigator?.onLine === false && globalThis.addEventListener)
        globalThis.addEventListener('online', finish, { once: true })
      else finish()
    }, delay)
    signal.addEventListener('abort', finish, { once: true })
    function finish() {
      clearTimeout(timer)
      globalThis.removeEventListener?.('online', finish)
      signal.removeEventListener('abort', finish)
      resolve()
    }
  })
}
