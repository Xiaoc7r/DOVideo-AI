import { importVideo } from './lib/linkImport.js'
import { API_BASE, WEB_HOME } from './lib/config.js'
import { normalizeHttpUrl, isSameVideo, parseVideoUrl, withTimestamp } from './lib/urlParser.js'
import { consumeTaskStream } from './lib/sseParser.js'
import { renderResult } from './lib/markdownView.js'
import { ANALYSIS_STAGES, analysisStageLabelOf, analysisStageOf } from './lib/stageProgress.js'

const TASK_KEY = 'activeAnalysis'
const store = chrome.storage.session || chrome.storage.local
let importedMedia
async function forgetTask() {
  await store.remove(TASK_KEY)
}
const TOKEN_KEY = 'authToken'
const DEFAULT_GOAL = '理解视频核心内容，提炼关键结论，并给出带时间戳的证据和可执行建议'
const MAX_RECONNECT = 3
const STAGES = ANALYSIS_STAGES

const $ = (id) => document.getElementById(id)
const els = {
  topStatus: $('top-status'),
  notice: $('notice'),
  loginView: $('login-view'),
  loginForm: $('login-form'),
  loginUsername: $('login-username'),
  loginPassword: $('login-password'),
  loginSubmit: $('login-submit'),
  readyView: $('ready-view'),
  videoUrl: $('video-url'),
  grabBtn: $('grab-btn'),
  goal: $('goal'),
  mode: $('mode'),
  submitBtn: $('submit-btn'),
  runningView: $('running-view'),
  stageList: $('stage-list'),
  statusMessage: $('status-message'),
  result: $('result'),
  backBtn: $('back-btn'),
}

let onAuthExpired = () => {}
let streamController = null
let noticeTimer = null
let lastProgressStage = null
let operationVersion = 0
let sourceVideoUrl = ''

async function getToken() {
  const data = await chrome.storage.local.get(TOKEN_KEY)
  return data[TOKEN_KEY] || null
}

async function setToken(token) {
  await chrome.storage.local.set({ [TOKEN_KEY]: token })
}

async function clearToken() {
  await chrome.storage.local.remove(TOKEN_KEY)
  importedMedia = null
  await forgetTask()
}

function isEnvelope(payload) {
  return (
    payload !== null &&
    typeof payload === 'object' &&
    !Array.isArray(payload) &&
    typeof payload.code === 'number' &&
    'message' in payload
  )
}

function dataAsText(data) {
  if (data === null || data === undefined) return ''
  return typeof data === 'string' ? data : JSON.stringify(data)
}

function unwrap(response, envelope) {
  const payload = envelope.data ?? null
  return {
    ok: response.ok,
    status: response.status,
    headers: response.headers,
    json: async () => payload,
    text: async () => (response.ok ? dataAsText(payload) : envelope.message || ''),
  }
}

async function apiRequest(path, options = {}) {
  const headers = new Headers(options.headers || {})
  const token = await getToken()
  if (token) headers.set('Authorization', `Bearer ${token}`)

  let response
  try {
    response = await fetch(`${API_BASE}${path}`, {
      ...options,
      headers,
      signal:
        options.signal ??
        AbortSignal.timeout(
          path.includes('upload-url') && !path.includes('/jobs') ? 600000 : 30000,
        ),
    })
  } catch (error) {
    if (error?.name === 'AbortError') throw error
    throw new Error(`无法连接后端服务（${API_BASE}），请先启动 server`, { cause: error })
  }
  if (
    response.status === 401 &&
    token &&
    token === (await getToken()) &&
    !path.startsWith('/user/')
  ) {
    await clearToken()
    onAuthExpired()
  }

  const contentType = response.headers.get('content-type') || ''
  if (!contentType.includes('application/json')) return response

  const text = await response.text()
  let envelope
  try {
    envelope = JSON.parse(text)
  } catch {}
  if (!isEnvelope(envelope))
    return new Response(text, {
      headers: response.headers,
      status: response.status,
      statusText: response.statusText,
    })
  return unwrap(response, envelope)
}

async function requestJson(path, options) {
  const response = await apiRequest(path, options)
  if (!response.ok) {
    const error = new Error((await response.text()) || `请求失败（HTTP ${response.status}）`)
    error.status = response.status
    throw error
  }
  return response.json()
}

// 4xx 中除请求超时与限流外都不会自行恢复，继续重连只是空转（同 client 端策略）。
function isTerminalStatus(status) {
  return status >= 400 && status < 500 && status !== 408 && status !== 429
}

function showNotice(text, isError = false) {
  clearTimeout(noticeTimer)
  els.notice.textContent = text
  els.notice.classList.toggle('error', isError)
  els.notice.hidden = false
  if (!isError) {
    noticeTimer = setTimeout(() => {
      els.notice.hidden = true
    }, 4000)
  }
}

function showView(name) {
  $('logout').hidden = name === 'login'
  $('reconnect').hidden = true
  els.loginView.hidden = name !== 'login'
  els.readyView.hidden = name !== 'ready'
  els.runningView.hidden = name !== 'running'
}

function setBusy(busy) {
  els.submitBtn.disabled = busy
  els.grabBtn.disabled = busy
  els.loginSubmit.disabled = busy
}

function renderStageList() {
  els.stageList.replaceChildren(
    ...STAGES.map(([key, label]) => {
      const li = document.createElement('li')
      li.dataset.stage = key
      li.textContent = label
      return li
    }),
  )
}

function markStages(currentStage, failed = false) {
  const currentIndex = STAGES.findIndex(([key]) => key === currentStage)
  for (const li of els.stageList.children) {
    const index = STAGES.findIndex(([key]) => key === li.dataset.stage)
    li.classList.toggle('done', !failed && currentIndex >= 0 && index < currentIndex)
    li.classList.toggle('active', !failed && index === currentIndex)
    li.classList.toggle('failed', failed && index === currentIndex)
  }
}

function resetRunningView() {
  els.statusMessage.textContent = ''
  els.result.replaceChildren()
  els.result.className = 'result'
  els.backBtn.hidden = true
  lastProgressStage = null
  markStages(null)
  setTopStatus('')
}

function stopStream() {
  streamController?.abort()
  streamController = null
}

function setTopStatus(text) {
  els.topStatus.textContent = text
}

function finishRunning({ failed, text }) {
  els.result.replaceChildren()
  if (failed) {
    // 失败信息是后端给的纯文本，直接作为文本节点放入，不做 Markdown 解析。
    els.result.textContent = text
  } else {
    els.result.append(renderResult(text, { onSeek: seekTo }))
  }
  els.result.className = `result visible${failed ? ' failed' : ''}`
  els.statusMessage.textContent = ''
  els.backBtn.hidden = false
  setBusy(false)
  setTopStatus(failed ? '分析失败' : '分析完成')
}

/**
 * 点击结果里的时间戳胶囊时，把当前标签页跳到视频对应位置。
 * 跳转前先确认当前页确实是本次分析的那个视频 —— 分析期间用户可能已经切到别的页面，
 * 在无关页面上做 t 参数跳转既无意义也可能覆盖用户正在看的内容。
 */
async function seekTo(seconds) {
  try {
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true })
    if (!tab?.url || !isSameVideo(tab.url, sourceVideoUrl)) {
      showNotice('当前标签页不是本次分析的视频，无法跳转', true)
      return
    }
    const target = withTimestamp(tab.url, seconds)
    if (!target) {
      showNotice('无法为该地址生成跳转链接', true)
      return
    }
    await chrome.tabs.update(tab.id, { url: target })
  } catch {
    showNotice('无法访问当前标签页，请重新打开视频页面后重试', true)
  }
}

function handleTaskEvent(event) {
  const { state, stage, message, result } = event
  const progressStage = analysisStageOf(stage)
  if (progressStage) {
    lastProgressStage = progressStage
    markStages(progressStage)
  }
  if (state === 'COMPLETED') {
    for (const li of els.stageList.children) {
      li.classList.remove('active', 'failed')
      li.classList.add('done')
    }
    stopStream()
    finishRunning({
      failed: false,
      text: typeof result === 'string' ? result : JSON.stringify(result, null, 2),
    })
  } else if (state === 'FAILED') {
    if (lastProgressStage) markStages(lastProgressStage, true)
    stopStream()
    finishRunning({ failed: true, text: message || '分析失败，请稍后重试' })
  } else {
    els.statusMessage.textContent =
      message || (state === 'QUEUED' ? '任务已受理，排队中…' : '分析进行中…')
    const stageLabel = analysisStageLabelOf(stage)
    setTopStatus(stageLabel || '处理中…')
  }
}

function sleep(delay, signal) {
  if (signal.aborted) return Promise.resolve()
  return new Promise((resolve) => {
    const timer = setTimeout(finish, delay)
    signal.addEventListener('abort', finish, { once: true })

    function finish() {
      clearTimeout(timer)
      signal.removeEventListener('abort', finish)
      resolve()
    }
  })
}

function startStream(mediaId, goal, mode, runId) {
  stopStream()
  const controller = new AbortController()
  streamController = controller
  const isActive = () => streamController === controller && !controller.signal.aborted
  let attempt = 0,
    previousStage
  const params = new URLSearchParams({ id: String(mediaId), goal, mode })

  if (runId) params.set('runId', runId)
  const run = async () => {
    while (isActive() && attempt < MAX_RECONNECT) {
      try {
        const response = await apiRequest(`/analysis/analysis-events?${params}`, {
          headers: { Accept: 'text/event-stream' },
          signal: controller.signal,
        })
        if (!isActive()) {
          await response.body?.cancel().catch(() => {})
          return
        }
        if (!response.ok) {
          const error = new Error(
            (await response.text()) || `事件流连接失败（HTTP ${response.status}）`,
          )
          if (!isActive()) return
          if (isTerminalStatus(response.status)) {
            finishRunning({ failed: true, text: error.message })
            return
          }
          throw error
        }
        if (!response.headers.get('content-type')?.match(/^text\/event-stream(?:\s*;|$)/i)) {
          await response.body?.cancel().catch(() => {})
          throw new Error('服务端未返回事件流，请检查后端地址')
        }
        if (!response.body) throw new Error('服务端未返回事件流')
        const terminal = await consumeTaskStream(
          response.body,
          (event) => {
            if (!isActive()) return
            if (!runId && event.runId) {
              runId = event.runId
              params.set('runId', runId)
            }
            if (previousStage && event.stage && previousStage !== event.stage) attempt = 0
            if (event.stage) previousStage = event.stage
            handleTaskEvent(event)
          },
          controller.signal,
          45000,
          runId,
        )
        if (terminal) return
      } catch (error) {
        if (!isActive() || error?.name === 'AbortError') return
      }
      if (!isActive() || ++attempt >= MAX_RECONNECT) break
      const delay = Math.min(15000, 1000 * 2 ** (attempt - 1))
      els.statusMessage.textContent = `连接中断，${Math.round(delay / 1000)} 秒后重连（第 ${attempt} 次）…`
      await sleep(delay, controller.signal)
    }
    if (isActive()) {
      els.statusMessage.textContent = '连接已中断，后台任务可能仍在执行'
      setTopStatus('连接已断开')
      $('reconnect').hidden = false
      $('reconnect').onclick = () => {
        $('reconnect').hidden = true
        startStream(mediaId, goal, mode, runId)
      }
      els.backBtn.hidden = false
    }
  }

  run().catch((error) => {
    if (isActive())
      finishRunning({ failed: true, text: error.message || '任务连接异常，请稍后重试' })
  })
}

async function prefillFromActiveTab() {
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true })
  if (!tab?.url) return null
  const parsed = parseVideoUrl(tab.url)
  return parsed.ok ? parsed.url : null
}

async function enterReadyView({ silentPrefill = false } = {}) {
  const version = operationVersion
  const previousUrl = els.videoUrl.value
  showView('ready')
  if (!els.goal.value) els.goal.value = DEFAULT_GOAL
  try {
    const url = await prefillFromActiveTab()
    if (version !== operationVersion || els.readyView.hidden || els.videoUrl.value !== previousUrl)
      return
    if (url) {
      els.videoUrl.value = url
      if (!silentPrefill) showNotice('已抓取当前页视频链接')
    } else if (!silentPrefill) {
      showNotice('未能识别当前页面的视频链接，请手动粘贴', true)
    }
  } catch {
    if (version === operationVersion && !silentPrefill) {
      showNotice('无法读取当前标签页，请手动粘贴视频链接', true)
    }
  }
}

async function submitAnalysis() {
  if (els.submitBtn.disabled) return
  const url = normalizeHttpUrl(els.videoUrl.value)
  const goal = els.goal.value.trim()
  if (!url) {
    showNotice('请填写合法的 http/https 视频链接', true)
    return
  }
  if (!goal) {
    showNotice('请填写分析目标', true)
    return
  }
  if (goal.length > 500) {
    showNotice('分析目标不能超过 500 字', true)
    return
  }
  const version = ++operationVersion
  sourceVideoUrl = url
  els.videoUrl.value = url
  setBusy(true)
  showView('running')
  resetRunningView()
  setTopStatus('处理中…')
  els.statusMessage.textContent = '正在登记视频链接…'
  try {
    const form = new FormData()
    form.append('url', url)
    const media =
      importedMedia?.url === url
        ? importedMedia
        : await importVideo(requestJson, form, () => version === operationVersion, {
            onRetry: (count) => {
              els.statusMessage.textContent = count
                ? '导入进度暂不可用，正在第 ' + count + ' 次重连…'
                : '正在导入视频…'
            },
          })
    if (version !== operationVersion) return
    const mediaId = media?.id
    if (!mediaId) throw new Error('后端未返回视频 ID，无法提交分析')

    importedMedia = { url, id: mediaId }
    await store.set({ [TASK_KEY]: { mediaId, url, goal, pending: true } })
    if (version !== operationVersion) return
    els.statusMessage.textContent = '正在提交分析任务…'
    let mode = els.mode.value || 'AUTO'
    if (mode === 'AUTO') {
      try {
        const decision = await requestJson('/analysis/route', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ goal }),
        })
        mode = decision?.mode || 'GENERAL'
      } catch (error) {
        if (version !== operationVersion || error.status === 401) return
        // 路由不可用时回退通用模式，不阻断分析（与 README 行为一致）。
        mode = 'GENERAL'
      }
    }
    if (version !== operationVersion) return

    const params = new URLSearchParams({ id: String(mediaId), goal, mode })
    const response = await apiRequest(`/analysis/ai?${params}`, { method: 'POST' })
    const message = await response.text()
    if (version !== operationVersion) return
    if (response.ok || response.status === 409) {
      // 202 受理 / 200 已有结果 / 409 同任务进行中，都通过 SSE 拿阶段与终态。
      els.statusMessage.textContent = '任务已提交，正在等待 Agent 流水线…'
      const runId = response.headers?.get?.('X-Analysis-Run')
      await store.set({ [TASK_KEY]: { mediaId, url, goal, mode, runId } })
      if (version === operationVersion) startStream(mediaId, goal, mode, runId)
    } else {
      if (response.status === 404) {
        importedMedia = null
        await forgetTask()
      }
      showView('ready')
      setBusy(false)
      showNotice(message || '提交失败', true)
    }
  } catch (error) {
    if (version !== operationVersion) return
    showView('ready')
    setBusy(false)
    showNotice(error.message || String(error), true)
  }
}

async function handleLogin(event) {
  event.preventDefault()
  if (els.loginSubmit.disabled) return
  const username = els.loginUsername.value.trim()
  const password = els.loginPassword.value
  if (!username || !password) {
    showNotice('请输入用户名和密码', true)
    return
  }
  setBusy(true)
  const version = ++operationVersion
  try {
    const data = await requestJson('/user/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password }),
    })
    if (version !== operationVersion) return
    if (!data?.token) throw new Error('登录接口未返回有效令牌')
    await setToken(data.token)
    els.loginPassword.value = ''
    await enterReadyView({ silentPrefill: true })
  } catch (error) {
    showNotice(error.message || String(error), true)
  } finally {
    setBusy(false)
  }
}

async function init() {
  renderStageList()
  $('web-home').href = WEB_HOME
  $('logout').addEventListener('click', async () => {
    operationVersion++
    stopStream()
    const token = await getToken()
    await clearToken()
    if (token)
      void fetch(API_BASE + '/user/logout', {
        method: 'POST',
        headers: { Authorization: 'Bearer ' + token },
      }).catch(() => {})
    setBusy(false)
    resetRunningView()
    els.goal.value = ''
    els.videoUrl.value = ''
    els.loginPassword.value = ''
    setTopStatus('')
    showView('login')
  })
  onAuthExpired = () => {
    operationVersion += 1
    stopStream()
    setBusy(false)
    showView('login')
    showNotice('登录已过期，请重新登录', true)
  }

  els.loginForm.addEventListener('submit', handleLogin)
  els.grabBtn.addEventListener('click', () => enterReadyView())
  els.submitBtn.addEventListener('click', submitAnalysis)
  els.backBtn.addEventListener('click', () => {
    void forgetTask()
    operationVersion += 1
    stopStream()
    setBusy(false)
    showView('ready')
  })

  if (await getToken()) {
    const task = (await store.get(TASK_KEY))[TASK_KEY]
    if (task?.mediaId) {
      sourceVideoUrl = task.url
      els.videoUrl.value = task.url
      els.goal.value = task.goal
      importedMedia = { url: task.url, id: task.mediaId }
      if (task.pending) {
        showView('ready')
        return
      }
      els.mode.value = task.mode
      showView('running')
      setBusy(true)
      resetRunningView()
      startStream(task.mediaId, task.goal, task.mode, task.runId)
      return
    }
    await enterReadyView({ silentPrefill: true })
  } else {
    showView('login')
  }
}

init().catch((error) => showNotice(error.message || '初始化失败，请重新打开扩展', true))
