import { ref } from 'vue'
import { apiRequest } from './api.js'
export function useAudioDownload(showMsg, DEMO_MODE) {
  const audioBytes = ref(0)
  const audioDownload = ref(null)
  const downloadAudio = async (item) => {
    if (DEMO_MODE) {
      showMsg(`演示模式：${item.filename} 音频已准备`)
      return
    }
    let fileName = item.filename || 'audio.mp3'
    fileName = fileName.replace(/\.[^/.]+$/, '') + '.mp3'
    audioDownload.value?.abort()
    audioBytes.value = 0
    const controller = new AbortController()
    audioDownload.value = controller
    try {
      const handle = window.showSaveFilePicker
        ? await window.showSaveFilePicker({ suggestedName: fileName })
        : null
      showMsg('正在转码并下载...')
      const res = await apiRequest(`/analysis/download?id=${item.id}`, {
        signal: controller.signal,
        timeoutMs: 600000,
      })
      // 失败时后端返回的是 JSON 信封，api.js 会把 message 解包给 text()，
      // 这里读出来向上抛，避免把“视频不存在 / 无权访问 / 转码失败”统一显示成同一句话。
      if (!res.ok) throw new Error((await res.text()) || '请稍后重试')
      if (handle && res.body) {
        const progress = new TransformStream({
          transform(chunk, writer) {
            audioBytes.value += chunk.byteLength
            writer.enqueue(chunk)
          },
        })
        await res.body
          .pipeThrough(progress)
          .pipeTo(await handle.createWritable(), { signal: controller.signal })
        showMsg('下载完成')
        return
      }
      const blob = await res.blob()
      controller.signal.throwIfAborted()
      const downloadUrl = window.URL.createObjectURL(blob)
      const link = document.createElement('a')
      link.href = downloadUrl
      link.download = fileName
      document.body.appendChild(link)
      link.click()
      document.body.removeChild(link)
      window.URL.revokeObjectURL(downloadUrl)
      showMsg('✅ 下载完成')
    } catch (e) {
      if (e.name !== 'AbortError') showMsg('音频下载失败：' + (e?.message || '请稍后重试'), true)
    } finally {
      if (audioDownload.value === controller) audioDownload.value = null
    }
  }

  return { audioBytes, audioDownload, downloadAudio }
}
