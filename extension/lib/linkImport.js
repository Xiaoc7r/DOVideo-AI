const PATH = '/media/upload-url/jobs'
const JOB_TIMEOUT = 51 * 60 * 1000
const RETRY_DELAYS = [1500, 3000, 6000, 12000]

function interval(elapsed) {
  if (globalThis.document?.hidden) return 20000
  if (elapsed < 15000) return 1500
  return elapsed < 60000 ? 5000 : 10000
}

function delay(ms, signal) {
  return new Promise((resolve, reject) => {
    const cancel = () => {
      clearTimeout(timer)
      reject(new DOMException('cancelled', 'AbortError'))
    }
    signal?.addEventListener('abort', cancel, { once: true })
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', cancel)
      resolve()
    }, ms)
  })
}

export class ImportTrackingInterrupted extends Error {
  constructor(cause) {
    super('暂时无法获取导入进度，服务端可能仍在处理，请先检查资料库。', { cause })
  }
}

// POST creates the job exactly once. Recovery only reads the acknowledged job ID.
export async function importVideo(
  request,
  body,
  active,
  { resume, signal, onQueued, onRetry } = {},
) {
  const ensureActive = () => {
    if (signal?.aborted || !active()) throw new DOMException('cancelled', 'AbortError')
  }
  ensureActive()
  let job = resume
    ? { state: 'QUEUED', id: resume.id }
    : await request(PATH, { method: 'POST', body, signal })
  ensureActive()
  const startedAt = resume?.startedAt ?? Date.now()
  const id = job?.id
  if (job?.state === 'QUEUED') {
    if (!id) throw new Error('未收到导入任务编号')
    if (!resume) onQueued?.({ id, startedAt })
  }
  let failures = 0
  let wait = resume ? 0 : interval(0)
  while (job?.state === 'QUEUED') {
    ensureActive()
    const remaining = JOB_TIMEOUT - (Date.now() - startedAt)
    if (wait > 0 && remaining > 0) await delay(Math.min(wait, remaining), signal)
    ensureActive()
    if (Date.now() - startedAt >= JOB_TIMEOUT) throw new Error('导入超时，请先检查资料库')
    try {
      job = await request(PATH + '/' + encodeURIComponent(id), { signal })
    } catch (error) {
      ensureActive()
      const status = error.status
      if (
        error.name === 'AbortError' ||
        (status && status !== 408 && status !== 429 && status < 500)
      )
        throw error
      if (failures === RETRY_DELAYS.length) throw new ImportTrackingInterrupted(error)
      wait = RETRY_DELAYS[failures++]
      onRetry?.(failures)
      continue
    }
    ensureActive()
    if (job?.id != null && String(job.id) !== String(id))
      throw new Error('导入任务编号不匹配，请检查资料库')
    if (failures) onRetry?.(0)
    failures = 0
    wait = interval(Date.now() - startedAt)
  }
  if (job?.state === 'FAILED') throw new Error('视频导入失败，请确认链接和下载服务可用')
  // Older servers can return the media directly instead of a job envelope.
  const media = job?.state == null ? job : job?.media
  if (!media?.id) throw new Error('未收到导入结果，请检查资料库')
  return media
}
