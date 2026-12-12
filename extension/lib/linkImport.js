// Stop polling if the user switches accounts or leaves the current operation.
export async function importVideo(request, body, active) {
  const path = '/media/upload-url/jobs'
  let job = await request(path, { method: 'POST', body })
  const deadline = Date.now() + 20 * 60 * 1000
  while (job?.state === 'QUEUED') {
    if (Date.now() >= deadline) throw new Error('导入超时，请先检查资料库')
    await new Promise((resolve) => setTimeout(resolve, 1500))
    if (!active()) throw new DOMException('cancelled', 'AbortError')
    job = await request(path + '/' + encodeURIComponent(job.id))
  }
  if (job?.state === 'FAILED') throw new Error('视频导入失败，请确认链接和下载服务可用')
  return job?.media ?? job
}
