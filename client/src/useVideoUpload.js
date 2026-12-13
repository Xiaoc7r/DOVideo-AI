import { ref, computed } from 'vue'
import { apiRequest, captureAuthSession } from './api.js'
import { importVideo } from '../../extension/lib/linkImport.js'
import {
  abandonUpload,
  formatBytes,
  formatDurationText,
  hasUploadProgress,
  uploadVideoInChunks,
  validateVideoFile,
} from './chunkUpload.js'

export function useVideoUpload({
  currentUser,
  showMsg,
  openAuthModal,
  fetchList,
  openAgent,
  demo = false,
}) {
  const file = ref(null)
  const videoUrl = ref('')
  const uploading = ref(false)
  const uploadProgress = ref({
    label: '准备上传',
    filename: '',
    percent: null,
    detail: '',
    warning: '',
  })
  const uploadAbort = ref(null)
  const resumableFile = ref(null)
  const resumableChunks = ref({ done: 0, total: 0 })
  let uploadRequestVersion = 0
  let lastUploadProgress = {}
  const resumeHint = computed(() => {
    const target = resumableFile.value
    if (!target) return ''
    const { done, total } = resumableChunks.value
    const progress = total ? `已完成 ${Math.round((done / total) * 100)}%` : '已保留上传进度'
    return `${target.name} ${progress}，可继续未完成的上传`
  })
  /** 统一入口：登录、格式、体积三道校验全部在进入上传态之前完成。 */
  const startUpload = async (selectedFile, extraFileCount = 0) => {
    if (uploading.value) {
      showMsg('已有上传任务在进行，请等当前任务结束', true)
      return
    }
    if (!currentUser.value) {
      showMsg('⚠️ 权限受限：请先登录系统', true)
      openAuthModal()
      return
    }
    if (!selectedFile) return
    const invalid = validateVideoFile(selectedFile)
    if (invalid) {
      showMsg(`⚠️ ${invalid}`, true)
      return
    }
    if (extraFileCount > 0) {
      showMsg(`一次只处理一个视频，已选择 ${selectedFile.name}，其余 ${extraFileCount} 个已忽略`)
    }
    file.value = selectedFile
    videoUrl.value = ''
    await uploadFile()
  }

  const buildUploadWarning = (progress) => {
    if (progress.retryingCount) {
      return `网络不稳定，正在重试 ${progress.retryingCount} 个分片（第 ${progress.retryAttempt}/${progress.retryMaxAttempts} 次）`
    }
    if (progress.resumedChunks) {
      return `已续传：跳过 ${progress.resumedChunks} 个此前完成的分片`
    }
    return ''
  }

  const applyUploadProgress = (progress) => {
    lastUploadProgress = progress
    const merging = progress.phase === 'merging'
    const detail = [`${formatBytes(progress.uploadedBytes)} / ${formatBytes(progress.totalBytes)}`]
    detail.push(`分片 ${progress.completedChunks}/${progress.totalChunks}`)
    if (!merging && progress.bytesPerSecond) {
      detail.push(`${formatBytes(progress.bytesPerSecond)}/s`)
      const eta = formatDurationText(progress.etaSeconds)
      if (eta) detail.push(`剩余约 ${eta}`)
    }
    uploadProgress.value = {
      label: merging ? '分片已全部送达，正在服务端合并' : '正在安全上传',
      filename: file.value?.name || uploadProgress.value.filename,
      percent: progress.percent,
      detail: detail.join(' · '),
      warning: buildUploadWarning(progress),
    }
  }

  const rememberResumableUpload = (target) => {
    if (!target || !hasUploadProgress(target, currentUser.value?.id)) {
      resumableFile.value = null
      return
    }
    resumableFile.value = target
    resumableChunks.value = {
      done: lastUploadProgress.completedChunks || 0,
      total: lastUploadProgress.totalChunks || 0,
    }
  }

  const uploadFile = async () => {
    const target = file.value
    if (!target) return
    if (demo) {
      file.value = null
      showMsg('演示模式：已模拟完成分片上传')
      return
    }

    const controller = new AbortController()
    const requestVersion = ++uploadRequestVersion
    const isCurrentSession = captureAuthSession()
    const isCurrentUpload = () => requestVersion === uploadRequestVersion && isCurrentSession()
    uploadAbort.value = controller
    uploading.value = true
    resumableFile.value = null
    lastUploadProgress = {}
    const uploadUserId = currentUser.value?.id
    uploadProgress.value = {
      label: hasUploadProgress(target, uploadUserId) ? '正在核对已上传分片' : '准备分片上传',
      filename: target.name,
      percent: 0,
      detail: `0 B / ${formatBytes(target.size)}`,
      warning: '',
    }

    try {
      const uploadedMedia = await uploadVideoInChunks(
        target,
        (progress) => {
          if (isCurrentUpload()) applyUploadProgress(progress)
        },
        controller.signal,
        uploadUserId,
      )
      if (!isCurrentUpload()) return
      resumableFile.value = null
      showMsg(`✅ ${target.name} 上传完成`)
      await fetchList({ notify: true })
      if (!isCurrentUpload()) return
      openAgent(uploadedMedia)
    } catch (error) {
      if (!isCurrentUpload()) return
      rememberResumableUpload(target)
      if (error?.aborted) {
        showMsg(resumableFile.value ? '上传已取消，进度已保留，可点“继续上传”接着传' : '上传已取消')
        return
      }
      console.error(error)
      showMsg(
        resumableFile.value
          ? `❌ 上传中断：${error.message}（进度已保留，可继续上传）`
          : `❌ 上传失败：${error.message}`,
        true,
      )
    } finally {
      if (isCurrentUpload()) {
        uploading.value = false
        uploadAbort.value = null
        file.value = null
      }
    }
  }

  const cancelUpload = () => {
    if (!uploadAbort.value) return
    uploadProgress.value = { ...uploadProgress.value, label: '正在取消上传', warning: '' }
    uploadAbort.value.abort()
  }

  const resumeUpload = async () => {
    const target = resumableFile.value
    if (!target || uploading.value) return
    file.value = target
    await uploadFile()
  }

  const discardResumableUpload = async () => {
    const target = resumableFile.value
    if (!target || uploading.value) return
    const version = uploadRequestVersion
    const current = captureAuthSession()
    const active = () =>
      version === uploadRequestVersion && current() && target === resumableFile.value
    try {
      await abandonUpload(target, currentUser.value?.id)
      if (!active()) return
    } catch (error) {
      if (!active()) return
      showMsg(error.message, true)
      return
    }
    resumableFile.value = null
    resumableChunks.value = { done: 0, total: 0 }
    showMsg('已清除保留的上传进度，下次将从头开始')
  }

  const handleUrlUpload = async () => {
    const normalizedUrl = videoUrl.value.trim()
    if (!normalizedUrl) return
    if (uploading.value) {
      showMsg('已有上传任务在进行，请等当前任务结束', true)
      return
    }
    if (demo) {
      videoUrl.value = ''
      showMsg('演示模式：已模拟完成链接解析')
      return
    }

    if (!currentUser.value) {
      showMsg('⚠️ 权限受限：请先登录系统', true)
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

    uploading.value = true
    const requestVersion = ++uploadRequestVersion
    const isCurrentSession = captureAuthSession()
    const isCurrentUpload = () => requestVersion === uploadRequestVersion && isCurrentSession()
    uploadProgress.value = {
      label: '正在解析视频链接',
      filename: parsedUrl.hostname,
      percent: null,
      detail: '服务端正在拉取源视频，时长取决于源站速度',
      warning: '',
    }
    showMsg('正在解析链接并极速下载 (低码率模式)...')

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
        isCurrentUpload,
      )
      if (!isCurrentUpload()) return

      showMsg('✅ 链接资源已入库')
      videoUrl.value = ''
      await fetchList({ notify: true })
      if (!isCurrentUpload()) return
      openAgent(uploadedMedia)
    } catch (error) {
      if (!isCurrentUpload()) return
      console.error(error)
      let errMsg = error.message
      if (errMsg.includes('Unsupported URL')) errMsg = '不支持该平台链接'
      showMsg('❌ 解析失败: ' + errMsg, true)
    } finally {
      if (isCurrentUpload()) uploading.value = false
    }
  }

  function resetUpload() {
    uploadRequestVersion += 1
    uploadAbort.value?.abort()
    uploadAbort.value = null
    videoUrl.value = ''
    file.value = null
    resumableFile.value = null
    resumableChunks.value = { done: 0, total: 0 }
    uploading.value = false
    lastUploadProgress = {}
    uploadProgress.value = {
      label: '准备上传',
      filename: '',
      percent: null,
      detail: '',
      warning: '',
    }
  }
  return {
    videoUrl,
    uploading,
    uploadProgress,
    resumeHint,
    uploadAbort,
    startUpload,
    cancelUpload,
    resumeUpload,
    discardResumableUpload,
    handleUrlUpload,
    resetUpload,
  }
}
