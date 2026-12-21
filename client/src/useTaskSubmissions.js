import { computed, shallowReactive } from 'vue'
import { apiRequest, captureAuthSession } from './api.js'
import { ANALYSIS_MODES, analysisScope, modeTitle, saveModeDraft } from './analysisGoals.js'

const routeMode = async (goal, signal) => {
  const response = await apiRequest('/analysis/route', {
    method: 'POST',
    signal,
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ goal }),
  })
  if (!response.ok) throw new Error(await response.text())
  return response.json()
}

// A submission belongs to the authenticated session and media, not the visible panel.
// Once the server acknowledges it, taskStreams takes over.
export function useTaskSubmissions({
  sidebar,
  taskStreams,
  startTaskStream,
  showMessage,
  refreshAgentMeta,
}) {
  const pending = shallowReactive(new Map())
  const keyOf = (id, type) => type + ':' + id
  const pendingTasks = computed(() =>
    Array.from(pending.values(), ({ panel }) => ({
      id: panel.mediaId,
      type: panel.type,
      pending: true,
      filename: panel.filename,
      mode: panel.analysisMode,
      goal: panel.goal,
    })),
  )
  function cancel(mediaId) {
    for (const [key, entry] of pending) {
      if (mediaId != null && String(entry.panel.mediaId) !== String(mediaId)) continue
      pending.delete(key)
      entry.controller.abort()
    }
  }

  async function run(panel, action) {
    const key = keyOf(panel.mediaId, panel.type)
    if (pending.has(key)) return
    const controller = new AbortController()
    const session = captureAuthSession()
    const current = () => !controller.signal.aborted && session()
    const visible = () => panel === sidebar.value && panel.visible
    pending.set(key, { panel, controller })
    try {
      await action({ current, visible, signal: controller.signal })
    } catch (error) {
      if (!current()) return
      panel.loading = false
      panel.statusMessage = ''
      panel.error = error.message || '任务提交失败，请稍后重试'
      if (panel.type === 'ai' && !panel.rerunLoading) panel.mode = 'compose'
      if (!visible() || panel.rerunLoading) showMessage(panel.title + ' · ' + panel.error, true)
    } finally {
      panel.rerunLoading = false
      if (pending.get(key)?.controller === controller) pending.delete(key)
    }
  }
  const analyze = (panel) =>
    run(panel, async ({ current, visible, signal }) => {
      const { mediaId: id, goal } = panel
      let mode = panel.analysisMode || 'GENERAL'
      Object.assign(panel, {
        mode: 'result',
        loading: true,
        content: '',
        streamOffline: false,
        streamRetry: 0,
      })
      if (mode === 'AUTO') {
        panel.statusMessage = '正在识别分析意图…'
        let decision
        try {
          decision = await routeMode(goal, signal)
        } catch (error) {
          if (!current()) return
          if (error.name === 'AbortError') throw error
        }
        if (!current()) return
        const valid = ANALYSIS_MODES.some((m) => m.value === decision?.mode && m.value !== 'AUTO')
        mode = valid ? decision.mode : 'GENERAL'
        if (visible())
          showMessage(
            valid
              ? '已识别为「' + modeTitle(mode) + '」模式'
              : '意图识别暂不可用，已按通用模式分析',
            !valid,
          )
        panel.analysisMode = mode
      }
      saveModeDraft(id, mode)
      if (taskStreams.has(id, 'ai', analysisScope(goal, mode))) {
        panel.statusMessage = '这个目标已有分析在进行，正在接管进度'
        if (visible()) void refreshAgentMeta(id, goal, false, mode)
        return
      }
      panel.statusMessage = '正在提交分析任务…'
      const params = new URLSearchParams({ id: String(id), goal, mode })
      const response = await apiRequest('/analysis/ai?' + params, { method: 'POST', signal })
      if (!current()) return
      if (!response.ok && response.status !== 409) throw new Error(await response.text())
      panel.statusMessage = '分析任务已提交，正在等待进度'
      startTaskStream(id, 'ai', goal, mode, response.headers.get('X-Analysis-Run'), panel.filename)
      if (visible()) void refreshAgentMeta(id, goal, false, mode)
    })
  const transcribe = (panel, readOnly = false) =>
    run(panel, async ({ current, signal, visible }) => {
      const id = panel.mediaId
      if (taskStreams.has(id, 'text')) {
        panel.statusMessage = '文字提取正在后台继续，进度会自动同步'
        return
      }
      panel.statusMessage = '正在检查转写进度'
      const response = await apiRequest('/analysis/transcription-status?id=' + id, { signal })
      if (!response.ok) throw new Error(await response.text())
      const status = await response.json()
      if (!current()) return
      if (status.state === 'COMPLETED') {
        panel.content = status.result || ''
        panel.loading = false
        panel.statusMessage = ''
        if (!visible()) showMessage(panel.title + ' · 转写已完成')
        return
      }
      if (!['PROCESSING', 'QUEUED'].includes(status.state)) {
        if (status.state === 'FAILED') panel.content = status.result || ''
        if (readOnly) {
          panel.loading = false
          panel.statusMessage = ''
          panel.error = status.message || '没有可用的转写结果，请从视频资料库重新提取'
          return
        }
        const submitted = await apiRequest('/analysis/transcribe?id=' + id, {
          method: 'POST',
          signal,
        })
        if (!current()) return
        if (!submitted.ok && submitted.status !== 409) throw new Error(await submitted.text())
      }
      panel.statusMessage = '转写任务已提交，正在等待进度'
      startTaskStream(id, 'text', '', 'GENERAL', null, panel.filename)
    })
  const revise = (panel, tasks) =>
    run(panel, async ({ current, signal }) => {
      const { mediaId, goal, analysisMode } = panel
      panel.rerunLoading = true
      panel.error = ''
      const reviseParams = new URLSearchParams({ mode: analysisMode })
      const response = await apiRequest(`/analysis/agent-revise?${reviseParams}`, {
        method: 'POST',
        signal,
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          mediaId,
          goal,
          correctedTasks: tasks,
          comment: '用户调整 Planner 任务后重新执行',
        }),
      })

      if (!current()) return
      if (!response.ok) throw new Error((await response.text()) || '重新提交失败')
      Object.assign(panel, {
        plan: { ...panel.plan, tasks },
        editingPlan: false,
        planDraft: [],
        trace: null,
        evaluation: null,
        feedback: null,
        loading: true,
        statusMessage: '已按新计划重新提交，正在重新执行',
        streamOffline: false,
        streamRetry: 0,
      })
      startTaskStream(
        mediaId,
        'ai',
        goal,
        analysisMode,
        response.headers.get('X-Analysis-Run'),
        panel.filename,
      )
    })
  return {
    analyze,
    transcribe,
    revise,
    pendingTasks,
    cancel,
    reset: () => cancel(),
    find: (id, type) => pending.get(keyOf(id, type))?.panel,
  }
}
