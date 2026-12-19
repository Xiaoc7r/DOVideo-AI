import { ref, computed, shallowRef } from 'vue'
import { captureAuthSession } from './api.js'
import { useLinkImport } from './useLinkImport.js'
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
  // Keep an unauthenticated selection in this tab only. Confirm before transferring any bytes.
  const pendingFile = shallowRef(null)
  const clearSelection = () => {
    pendingFile.value = null
  }
  const confirmSelection = async () => {
    if (!pendingFile.value || uploading.value) return
    const selected = pendingFile.value
    clearSelection()
    await startUpload(selected)
  }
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
    if (!selectedFile) return
    if (!currentUser.value) {
      pendingFile.value = selectedFile
      openAuthModal()
      return
    }
    clearSelection()
    const invalid = validateVideoFile(selectedFile)
    if (invalid) {
      showMsg(`⚠️ ${invalid}`, true)
      return
    }
    if (extraFileCount > 0) {
      showMsg(`一次只处理一个视频，已选择 ${selectedFile.name}，其余 ${extraFileCount} 个已忽略`)
    }
    file.value = selectedFile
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
    if (progress.phase === 'checking') {
      uploadProgress.value = {
        ...uploadProgress.value,
        phase: progress.phase,
        label: progress.percent === 100 ? '正在确认续传进度' : '正在校验本地文件',
        percent: progress.percent,
        detail: formatBytes(progress.checkedBytes) + ' / ' + formatBytes(progress.totalBytes),
      }
      return
    }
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
      await fetchList()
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

  const {
    videoUrl,
    importMessage,
    handleUrlUpload,
    resetLinkImport,
    importPaused,
    resumeImport,
    stopTracking,
  } = useLinkImport({
    currentUser,
    showMsg,
    openAuthModal,
    fetchList,
    openAgent,
    uploading,
    demo,
  })

  function resetUpload() {
    clearSelection()
    uploadRequestVersion += 1
    uploadAbort.value?.abort()
    uploadAbort.value = null
    resetLinkImport()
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
    importMessage,
    importPaused,
    resumeImport,
    stopTracking,
    uploading,
    uploadProgress,
    resumeHint,
    uploadAbort,
    pendingFile,
    clearSelection,
    confirmSelection,
    startUpload,
    cancelUpload,
    resumeUpload,
    discardResumableUpload,
    handleUrlUpload,
    resetUpload,
  }
}
