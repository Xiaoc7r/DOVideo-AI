import { captureAuthSession } from './api.js'
import { analysisScope } from './analysisGoals.js'

// The stream belongs to a task. Only a matching visible workspace can consume its result.
export function createProgressHandler({
  sidebar,
  taskStreams,
  isCurrentWorkspace,
  refreshAgentMeta,
  findMediaItem,
  showMessage,
}) {
  return (id, type, goal = '', analysisMode = 'GENERAL', runId, filename) => {
    const isCurrentSession = captureAuthSession()
    const resolvedMode = analysisMode || 'GENERAL'
    const scope = type === 'ai' ? analysisScope(goal, resolvedMode) : ''
    const isCurrentTask = () =>
      isCurrentSession() &&
      isCurrentWorkspace(
        id,
        type,
        type === 'ai' ? goal : null,
        type === 'ai' ? resolvedMode : null,
      ) &&
      (type !== 'ai' || sidebar.value.mode === 'result')
    const taskLabel = type === 'ai' ? 'AI 分析' : '文字提取'
    const finish = async (result, failed = false, signal, previous) => {
      if (!isCurrentSession() || signal?.aborted) return
      const watching = sidebar.value.visible && isCurrentTask()
      if (watching) {
        sidebar.value.content = failed ? previous || sidebar.value.content : result
        sidebar.value.loading = false
        sidebar.value.statusMessage = ''
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
        sidebar.value.error = failed ? result : ''
        if (failed && !sidebar.value.content && type === 'ai') sidebar.value.mode = 'compose'
        if (type === 'ai' && !failed) void refreshAgentMeta(id, goal, true, resolvedMode)
      }
      if (!isCurrentSession() || signal?.aborted) return
      // 用户可能已经关掉面板去看别的视频，带上文件名才知道是哪个任务结束了。
      const name = watching ? '' : filename || findMediaItem(id)?.filename
      const suffix = name ? ' · ' + name : ''
      showMessage(
        failed
          ? `${taskLabel}失败${suffix}：${result || '请稍后重试'}`
          : `${taskLabel}完成${suffix}`,
        failed,
      )
    }

    const params = new URLSearchParams({ id: String(id) })
    if (type === 'ai') {
      params.set('goal', goal)
      params.set('mode', resolvedMode)
      if (runId) params.set('runId', runId)
    }
    const path =
      type === 'ai'
        ? `/analysis/analysis-events?${params}`
        : `/analysis/transcription-events?${params}`

    taskStreams.start(
      id,
      type,
      scope,
      path,
      async (status, signal) => {
        if (!isCurrentSession() || signal?.aborted) return
        if (isCurrentTask()) {
          // 收到任何事件都说明连接是通的，先把“重连中”提示撤掉。
          sidebar.value.streamOffline = false
          sidebar.value.streamRetry = 0
          if (status.message && (status.state === 'PROCESSING' || status.state === 'QUEUED')) {
            sidebar.value.statusMessage = status.message
          }
        }
        if (
          type === 'ai' &&
          status.stage === 'PLAN_COMPLETED' &&
          status.state === 'PROCESSING' &&
          isCurrentTask()
        ) {
          void refreshAgentMeta(id, goal, false, resolvedMode)
        }
        if (!isCurrentSession() || signal?.aborted) return
        if (status.state === 'COMPLETED') {
          await finish(status.result || (type === 'ai' ? '分析完成' : ''), false, signal)
        } else if (status.state === 'FAILED') {
          await finish(status.message || '任务执行失败', true, signal, status.result)
        }
      },
      (error, attempt, terminal = false) => {
        // isCurrentTask 保证用户已切换视频或关闭面板时，旧任务的错误不会写到新页面上。
        if (terminal) {
          console.warn('task event stream stopped', error)
          if (!isCurrentTask()) return
          sidebar.value.streamOffline = false
          sidebar.value.streamRetry = 0
          sidebar.value.loading = false
          sidebar.value.error = error?.message || '任务事件流已断开，请稍后重试'
          sidebar.value.statusMessage = ''
          if (type === 'ai') sidebar.value.mode = 'compose'
          return
        }
        console.warn('task event stream reconnecting', error)
        if (!isCurrentTask()) return
        sidebar.value.streamOffline = true
        sidebar.value.streamRetry = attempt || 1
      },
      filename,
    )
  }
}
