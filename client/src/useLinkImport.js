import { computed, ref, watch } from 'vue'
import { API_BASE, apiRequest, captureAuthSession } from './api.js'
import { importVideo, ImportTrackingInterrupted } from '../../extension/lib/linkImport.js'

// Link jobs run on the server and can outlive a local file transfer.
export function useLinkImport({
  currentUser,
  showMsg,
  openAuthModal,
  fetchList,
  openAgent,
  uploading,
  demo,
}) {
  const videoUrl = ref('')
  const sourceHost = ref(null)
  const importMessage = computed(() => {
    if (sourceHost.value === null) return ''
    if (importPaused.value) return '暂时无法查询进度，服务端可能仍在导入。'
    if (importRetry.value) return '导入进度暂时不可用，正在第 ' + importRetry.value + ' 次重连…'
    if (!sourceHost.value) return '正在恢复上次导入的进度，可继续上传本地文件。'
    return '正在后台导入 ' + sourceHost.value + ' 的视频，可继续上传本地文件。'
  })
  const importRetry = ref(0)
  const importPaused = ref(false)
  let controller, receipt
  // Scope recovery to one browser tab, account and API. Do not persist the source URL.
  const receiptKey = () =>
    'dovideo:import:' + encodeURIComponent(API_BASE) + ':' + currentUser.value.id
  function remember(value) {
    receipt = value
    try {
      if (value) sessionStorage.setItem(receiptKey(), JSON.stringify(value))
      else sessionStorage.removeItem(receiptKey())
    } catch {
      /* The in-memory receipt still works if browser storage is disabled. */
    }
  }
  function restore() {
    if (demo || !currentUser.value?.id || controller) return
    if (!receipt) {
      try {
        const saved = JSON.parse(sessionStorage.getItem(receiptKey()))
        if (
          typeof saved?.id !== 'string' ||
          !saved.id ||
          !Number.isFinite(saved.startedAt) ||
          saved.startedAt > Date.now()
        )
          return
        receipt = saved
      } catch {
        return
      }
    }
    return track(null, receipt)
  }
  watch(
    currentUser,
    (user) => {
      if (user?.id) void restore()
    },
    { flush: 'post' },
  )

  const handleUrlUpload = async () => {
    const normalizedUrl = videoUrl.value.trim()
    if (!normalizedUrl || importMessage.value) return
    if (demo) {
      videoUrl.value = ''
      showMsg('演示模式：已模拟完成链接解析')
      return
    }

    if (!currentUser.value) {
      openAuthModal()
      return
    }

    let parsedUrl
    try {
      parsedUrl = new URL(normalizedUrl)
    } catch {
      parsedUrl = null
    }
    if (!parsedUrl || !['http:', 'https:'].includes(parsedUrl.protocol)) {
      showMsg('⚠️ 请输入合法的 http/https 链接', true)
      return
    }

    sourceHost.value = parsedUrl.hostname

    const form = new FormData()
    form.append('url', normalizedUrl)
    await track(form)
  }

  async function track(form, resume) {
    if (controller) return
    const attempt = new AbortController()
    controller = attempt
    if (resume) sourceHost.value = ''
    importRetry.value = 0
    importPaused.value = false
    const session = captureAuthSession()
    const active = () => controller === attempt && session()
    try {
      const uploadedMedia = await importVideo(
        async (path, options) => {
          const res = await apiRequest(path, options)
          if (!res.ok) throw Object.assign(new Error(await res.text()), { status: res.status })
          return res.json()
        },
        form,
        active,
        {
          resume,
          signal: attempt.signal,
          onQueued: remember,
          onRetry: (count) => {
            importRetry.value = count
          },
        },
      )
      if (!active()) return
      remember(null)
      showMsg('链接资源已入库')
      videoUrl.value = ''
      await fetchList()
      if (active() && !resume && !uploading.value) openAgent(uploadedMedia)
    } catch (error) {
      if (!active()) return
      if (error instanceof ImportTrackingInterrupted) {
        importPaused.value = true
        return
      }
      remember(null)
      const message = error.message?.includes('Unsupported URL')
        ? '不支持该平台链接'
        : error.message
      showMsg(message || '链接导入失败，请检查资料库', true)
    } finally {
      if (controller === attempt) {
        controller = null
        importRetry.value = 0
        if (!importPaused.value) sourceHost.value = null
      }
    }
  }

  function stopTracking() {
    if (!importPaused.value) return
    remember(null)
    importPaused.value = false
    sourceHost.value = null
    videoUrl.value = ''
    showMsg('已停止跟踪，服务端导入会继续，可稍后查看资料库')
  }

  function resetLinkImport() {
    controller?.abort()
    controller = null
    receipt = null
    importRetry.value = 0
    importPaused.value = false
    sourceHost.value = null
    videoUrl.value = ''
  }
  return {
    videoUrl,
    importMessage,
    handleUrlUpload,
    resetLinkImport,
    importPaused,
    resumeImport: restore,
    stopTracking,
  }
}
