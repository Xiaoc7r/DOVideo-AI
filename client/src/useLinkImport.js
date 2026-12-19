import { ref } from 'vue'
import { apiRequest, captureAuthSession } from './api.js'
import { importVideo } from '../../extension/lib/linkImport.js'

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
  const importingHost = ref('')
  let linkVersion = 0

  const handleUrlUpload = async () => {
    const normalizedUrl = videoUrl.value.trim()
    if (!normalizedUrl || importingHost.value) return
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

    importingHost.value = parsedUrl.hostname
    const version = ++linkVersion
    const session = captureAuthSession()
    const active = () => version === linkVersion && session()
    const formData = new FormData()
    formData.append('url', normalizedUrl)

    try {
      const uploadedMedia = await importVideo(
        async (path, options) => {
          const res = await apiRequest(path, options)
          if (!res.ok) throw new Error(await res.text())
          return await res.json()
        },
        formData,
        active,
      )
      if (!active()) return

      showMsg('✅ 链接资源已入库')
      videoUrl.value = ''
      await fetchList()
      if (!active()) return
      if (!uploading.value) openAgent(uploadedMedia)
    } catch (error) {
      if (!active()) return
      console.error(error)
      let errMsg = error.message
      if (errMsg.includes('Unsupported URL')) errMsg = '不支持该平台链接'
      showMsg('❌ 解析失败: ' + errMsg, true)
    } finally {
      if (active()) importingHost.value = ''
    }
  }

  function resetLinkImport() {
    linkVersion++
    importingHost.value = ''
    videoUrl.value = ''
  }

  return { videoUrl, importingHost, handleUrlUpload, resetLinkImport }
}
