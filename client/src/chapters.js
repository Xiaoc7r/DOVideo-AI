// Use sanitized anchors so code snippets, escaped timestamps and invalid times stay literal.
export function chaptersIn(root) {
  const byTime = new Map()
  for (const a of root.querySelectorAll('a[href^="#video-t="]')) {
    const match = /^#video-t=(\d+)$/.exec(a.getAttribute('href'))
    if (!match) continue
    const time = Number(match[1])
    if (!Number.isSafeInteger(time) || byTime.has(time)) continue
    const block = a.closest('p,li,tr,h2,h3,blockquote') || a.parentElement
    const title =
      block.querySelector('strong')?.textContent ||
      block.textContent
        .replace(a.textContent, '')
        .replace(/^\s*[·:：–-]+/, '')
        .trim()
    byTime.set(time, { time, title: title?.slice(0, 128) || '视频片段' })
  }
  return [...byTime.values()].sort((a, b) => a.time - b.time)
}
export function currentChapter(chapters, seconds) {
  let lo = 0,
    hi = chapters.length
  while (lo < hi) {
    const mid = (lo + hi) >>> 1
    if (chapters[mid].time <= seconds) lo = mid + 1
    else hi = mid
  }
  return lo - 1
}
export function timeLabel(seconds) {
  const total = Math.max(0, Math.floor(seconds) || 0)
  const two = (n) => String(n).padStart(2, '0')
  return (
    (total >= 3600 ? two(Math.floor(total / 3600)) + ':' : '') +
    two(Math.floor(total / 60) % 60) +
    ':' +
    two(total % 60)
  )
}
