/** Incremental SSE parser shared by the web client and extension. */
export function createSseFrameParser() {
  let line = ''
  let afterCR = false
  const data = []

  function* events(text) {
    if (!text.length) return
    let start = 0
    if (afterCR && text[0] === '\n') start = 1
    afterCR = false

    const lineBreaks = /[\r\n]/g
    lineBreaks.lastIndex = start
    for (let match = lineBreaks.exec(text); match; match = lineBreaks.exec(text)) {
      line += text.slice(start, match.index)
      start = match.index + 1
      if (match[0] === '\r') {
        if (text[start] === '\n') start += 1
        else afterCR = start === text.length
      }
      lineBreaks.lastIndex = start
      const field = line
      line = ''
      if (field.startsWith('data:')) {
        const value = field.slice(5)
        data.push(value.startsWith(' ') ? value.slice(1) : value)
      } else if (!field && data.length) {
        const payload = data.join('\n')
        data.length = 0
        if (payload.trim()) yield JSON.parse(payload)
      }
    }
    line += text.slice(start)
  }

  return {
    events,
    push: (text) => [...events(text)],
  }
}

/**
 * 后端 task-status 事件的终态判定：COMPLETED / FAILED 表示本轮任务结束，
 * 调用方收到后应停止重连循环。
 */
export function isTerminalTaskEvent(event) {
  return event?.state === 'COMPLETED' || event?.state === 'FAILED'
}

/** 消费到终态或取消；释放 reader 前取消流，避免结束后仍占用连接。 */
export async function consumeTaskStream(body, onEvent, signal, idleMs = 45000, expectedRun = null) {
  let lastSequence = 0
  const reader = body.getReader()
  const decoder = new TextDecoder()
  const parser = createSseFrameParser()
  const cancel = () => reader.cancel().catch(() => {})
  signal.addEventListener('abort', cancel, { once: true })
  try {
    while (!signal.aborted) {
      let timer
      const { value, done } = await Promise.race([
        reader.read(),
        new Promise((_, reject) => {
          timer = setTimeout(() => reject(new Error('事件流心跳超时')), idleMs)
        }),
      ]).finally(() => clearTimeout(timer))
      if (signal.aborted) return false
      const text = decoder.decode(value, { stream: !done })
      for (const event of parser.events(text)) {
        if (signal.aborted) return false
        if (expectedRun && expectedRun !== event.runId) continue
        expectedRun ??= event.runId
        if (event.sequence > 0 && event.sequence <= lastSequence) continue
        if (event.sequence > 0) lastSequence = event.sequence
        await onEvent(event)
        if (isTerminalTaskEvent(event)) return true
      }
      if (done) return false
    }
    return false
  } finally {
    signal.removeEventListener('abort', cancel)
    await cancel()
    reader.releaseLock()
  }
}
