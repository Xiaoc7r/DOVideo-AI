// Stop polling if the user switches accounts or leaves the current operation.
export async function importVideo(request, body, active) {
  const path = '/media/upload-url/jobs'
  let job = await request(path, { method: 'POST', body })
  const startedAt = Date.now()
  const timeout = 51 * 60 * 1000
  while (job?.state === 'QUEUED') {
    if (!active()) throw new DOMException('cancelled', 'AbortError')
    const elapsed = Date.now() - startedAt
    if (elapsed >= timeout) throw new Error('导入超时，请先检查资料库')
    // Keep short jobs responsive. Long downloads and hidden tabs need fewer requests.
    const interval = globalThis.document?.hidden
      ? 20000
      : elapsed < 15000
        ? 1500
        : elapsed < 60000
          ? 5000
          : 10000
    await new Promise((resolve) => setTimeout(resolve, Math.min(interval, timeout - elapsed)))
    if (!active()) throw new DOMException('cancelled', 'AbortError')
    if (Date.now() - startedAt >= timeout) throw new Error('导入超时，请先检查资料库')
    job = await request(path + '/' + encodeURIComponent(job.id))
  }
  if (job?.state === 'FAILED') throw new Error('视频导入失败，请确认链接和下载服务可用')
  return job?.media ?? job
}
