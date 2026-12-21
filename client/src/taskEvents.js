import { apiRequest, captureAuthSession } from './api.js'
import { consumeTaskStream } from '../../extension/lib/sseParser.js'
import { isTerminalStatus } from './taskEventsPolicy.js'

/**
 * 后台任务的 SSE 连接池。
 * onActiveChange 让界面（例如资料库卡片）能感知“哪些视频正在跑任务”，
 * 用户关掉侧边栏之后仍然看得到任务在进行。
 */
export function createTaskStreams({
  onActiveChange = () => {},
  onTerminal,
  onPark,
  isFocused,
} = {}) {
  const streams = new Map()
  const keyOf = (id, type, scope = '') => `${type}:${id}:${scope}`
  const publish = () => onActiveChange([...streams.values()].map(({ task }) => ({ ...task })))

  const stop = (id, type, scope = '') => {
    const key = keyOf(id, type, scope)
    const entry = streams.get(key)
    if (!entry) return
    entry.controller.abort()
    streams.delete(key)
    publish()
  }

  const stopAll = () => {
    if (!streams.size) return
    for (const { controller } of streams.values()) controller.abort()
    streams.clear()
    publish()
  }

  const stopMedia = (id) => {
    let changed = false
    for (const [key, entry] of streams.entries()) {
      if (String(entry.id) !== String(id)) continue
      entry.controller.abort()
      streams.delete(key)
      changed = true
    }
    if (changed) publish()
  }

  const start = (id, type, scope, path, onEvent, onError, filename) => {
    const key = keyOf(id, type, scope)
    streams.get(key)?.controller.abort()
    // Keep HTTP/1 connections available for browsing, uploads and status snapshots.
    // A parked task remains in MySQL. Opening it promotes it back to a live stream.
    if (onPark && !streams.has(key) && streams.size >= 3) {
      const victim = [...streams.values()].find(({ task }) => !isFocused?.(task))
      if (victim) {
        const { task } = victim
        stop(task.id, task.type, task.scope)
        onPark(task)
      }
    }
    const controller = new AbortController()
    const isCurrentSession = captureAuthSession()
    const params = new URLSearchParams(path.split('?')[1])
    let runId = params.get('runId')
    const task = {
      id,
      type,
      scope,
      filename,
      runId,
      goal: params.get('goal'),
      mode: params.get('mode'),
      state: 'ACTIVE',
    }
    streams.set(key, { controller, id, task })
    publish()
    let reconnectAttempt = 0
    let previousStage
    const isActive = () =>
      !controller.signal.aborted &&
      streams.get(key)?.controller === controller &&
      isCurrentSession()

    const release = () => {
      if (streams.get(key)?.controller !== controller) return
      streams.delete(key)
      publish()
    }

    const run = async () => {
      while (isActive()) {
        try {
          const response = await apiRequest(path, {
            headers: { Accept: 'text/event-stream' },
            signal: controller.signal,
            timeoutMs: 30 * 60 * 1000,
          })
          if (!isActive()) {
            await response.body?.cancel().catch(() => {})
            release()
            return
          }
          if (!response.ok) {
            const error = new Error(
              (await response.text()) || `事件流连接失败（HTTP ${response.status}）`,
            )
            error.status = response.status
            if (!isActive()) break
            // 目标不存在、无权访问、参数非法这类错误不会自愈，继续重连只是空转，
            // 还会让界面永远停在“重连中”。直接释放连接并告知调用方这是终态。
            if (isTerminalStatus(response.status)) {
              release()
              onError?.(error, reconnectAttempt + 1, true)
              return
            }
            throw error
          }
          if (!response.headers.get('content-type')?.match(/^text\/event-stream(?:\s*;|$)/i)) {
            await response.body?.cancel().catch(() => {})
            throw new Error('服务端未返回事件流，请检查后端地址')
          }
          if (!response.body) throw new Error('服务端未返回事件流')
          const terminal = await consumeTaskStream(
            response.body,
            async (event) => {
              if (!isActive()) return
              if (!runId && event.runId) {
                runId = event.runId
                path += (path.includes('?') ? '&' : '?') + 'runId=' + encodeURIComponent(runId)
              }
              if (event.state === 'COMPLETED' || event.state === 'FAILED') {
                onTerminal?.({ ...task, runId, state: event.state })
              } else if (task.state !== event.state || task.runId !== runId) {
                task.state = event.state
                task.runId = runId
                publish()
              }
              if (event.stage && previousStage && event.stage !== previousStage)
                reconnectAttempt = 0
              if (event.stage) previousStage = event.stage
              await onEvent(event, controller.signal)
            },
            controller.signal,
            45000,
            runId,
          )
          if (terminal) {
            release()
            return
          }
          if (isActive()) throw new Error('事件流已断开，正在重新连接')
        } catch (error) {
          if (!isActive()) {
            release()
            return
          }
          onError?.(error, reconnectAttempt + 1)
        }
        if (!isActive()) break
        const delay = Math.min(15_000, 1_000 * 2 ** reconnectAttempt++)
        await waitForRetry(delay, controller.signal)
      }
      release()
    }

    run().catch((error) => {
      if (!isActive()) {
        release()
        return
      }
      // 走到这里说明重连循环本身异常退出，连接不会再恢复，同样按终态通知。
      release()
      onError?.(error, reconnectAttempt + 1, true)
    })
  }

  return {
    has: (id, type, scope = '') => streams.has(keyOf(id, type, scope)),
    hasMedia: (id) => [...streams.values()].some((entry) => String(entry.id) === String(id)),
    start,
    stop,
    stopMedia,
    stopAll,
  }
}

function waitForRetry(delay, signal) {
  if (signal.aborted) return Promise.resolve()
  return new Promise((resolve) => {
    const timer = setTimeout(finish, delay)
    signal.addEventListener('abort', finish, { once: true })

    function finish() {
      clearTimeout(timer)
      signal.removeEventListener('abort', finish)
      resolve()
    }
  })
}
