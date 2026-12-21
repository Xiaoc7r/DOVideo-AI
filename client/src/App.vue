<template>
  <div class="app-stage">
    <div :inert="overlayOpen">
      <header class="navbar">
        <div class="nav-content">
          <a class="brand" :href="DEMO_MODE ? './' : '#workspace'" aria-label="DOVideo 首页"
            ><img width="36" height="36" src="/dovideo.svg" alt="" /><strong>DOVideo</strong
            ><span>AI</span></a
          >
          <div class="nav-controls">
            <span
              v-if="isOffline || uploading || importMessage"
              class="status-pill"
              role="status"
              >{{ systemStatusText }}</span
            >
            <button
              v-else-if="activeTasks.length"
              class="status-pill task-jump"
              aria-controls="background-tasks"
              @click="overviewPanel?.reveal()"
            >
              {{ systemStatusText }}
            </button>
            <a v-if="DEMO_MODE" class="exit-demo" href="./"
              >退出示例 <Icon name="next" :size="16"
            /></a>
            <template v-else>
              <a href="?demo" class="example-link"><Icon name="play" :size="15" />体验示例</a>
              <button v-if="!currentUser" class="auth-btn" @click="openAuthModal">
                登录 / 注册
              </button>
              <div v-else class="user-profile">
                <span class="user-name">{{ currentUser.nickname || currentUser.username }}</span>
                <button class="logout-btn" @click="logout" title="退出登录" aria-label="退出登录">
                  <svg
                    width="16"
                    height="16"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    stroke-width="2"
                  >
                    <path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"></path>
                    <polyline points="16 17 21 12 16 7"></polyline>
                    <line x1="21" y1="12" x2="9" y2="12"></line>
                  </svg>
                </button>
              </div>
            </template>
          </div>
        </div>
      </header>
      <main id="workspace" class="main-container" :class="{ guest: !currentUser }">
        <section v-if="!DEMO_MODE" class="import-section">
          <div v-if="!currentUser" class="guest-heading">
            <h1>让长视频有一份<br /><em>能跳转的笔记。</em></h1>
            <p>提炼要点，点击时间戳回看原片，再继续追问。</p>
          </div>
          <h1 v-else>视频工作台</h1>
          <div v-if="pendingFile && currentUser" class="confirm-file">
            <span>待上传 · {{ pendingFile.name }}（{{ formatBytes(pendingFile.size) }}）</span>
            <button @click="clearSelection">取消</button>
            <button class="primary" @click="confirmSelection">确认上传</button>
          </div>
          <UploadPanel
            v-else
            v-model="videoUrl"
            :import-message="importMessage"
            :import-paused="importPaused"
            @resume-import="resumeImport"
            @stop-tracking="stopTracking"
            :uploading="uploading"
            :upload-progress="uploadProgress"
            :cancellable="!!uploadAbort"
            :resume-hint="resumeHint"
            @select="startUpload"
            @import-url="handleUrlUpload"
            @cancel="cancelUpload"
            @resume="resumeUpload"
            @discard="discardResumableUpload"
          />
          <p v-if="!currentUser" class="import-help">
            支持 MP4、MOV、MKV、AVI、WebM、M4V，登录后上传。
          </p>
        </section>
        <a
          v-if="!currentUser"
          class="preview-link"
          href="?demo"
          aria-label="查看二叉树遍历示例报告"
        >
          <div class="preview-image">
            <img width="1344" height="756" src="/tree-cover.webp" alt="二叉树遍历示例视频" /><span
              ><Icon name="play" :size="15" />01:00</span
            >
          </div>
          <div class="preview-title">
            <strong>试读一份分析报告</strong><span>无需登录<Icon name="next" :size="18" /></span>
          </div>
          <div class="preview-cue">
            <time>00:24</time>
            <p>中序遍历为什么能得到有序序列？</p>
          </div>
        </a>
        <button v-if="audioDownload" class="cyber-btn" @click="audioDownload.abort()">
          取消音频下载 {{ audioBytes ? formatBytes(audioBytes) : '' }}
        </button>
        <TaskOverview
          ref="overviewPanel"
          v-if="
            currentUser && !DEMO_MODE && (activeTasks.length || recentTasks.length || taskSyncError)
          "
          :tasks="activeTasks"
          :recent="recentTasks"
          :sync-error="taskSyncError"
          @open="viewTask"
          @clear="overview.clearRecent"
          @refresh="overview.refresh"
        />
        <section v-if="currentUser" class="workspace-section">
          <div class="section-header">
            <div class="library-title">
              <h2>视频资料库</h2>
              <span v-if="list.length">{{ visibleList.length }}{{ hasMore ? '+' : '' }}</span>
            </div>
            <label class="library-search"
              ><Icon name="search" :size="16" /><input
                v-model="searchQuery"
                type="search"
                placeholder="搜索视频名称"
                aria-label="搜索视频名称"
            /></label>
          </div>
          <div class="card-grid">
            <MediaCard
              v-for="item in visibleList"
              :key="item.id"
              :item="item"
              :task="activeTaskByMedia.get(String(item.id))"
              :deleting="deletingId === item.id"
              @delete="deleteItem"
              @download="downloadAudio"
              @transcribe="transcribe"
              @analyze="openLibraryItem"
            />
          </div>
          <div v-if="listLoading" class="library-empty" role="status">正在加载视频…</div>
          <div v-else-if="listError" class="library-empty" role="alert">
            <p>{{ listError }}</p>
            <button @click="retryList">重新加载</button>
          </div>
          <div v-else-if="!visibleList.length" class="library-empty" role="status">
            <template v-if="searchQuery.trim()"
              ><p>没有找到“{{ searchQuery.trim() }}”</p>
              <button @click="searchQuery = ''">清除搜索</button></template
            >
            <p v-else>
              这里还没有视频。{{
                DEMO_MODE ? '刷新页面可恢复示例。' : '上传文件或粘贴链接即可开始分析。'
              }}
            </p>
          </div>
          <button
            v-else-if="hasMore"
            class="load-more"
            type="button"
            @click="fetchList({ more: true })"
          >
            加载更多
          </button>
        </section>
      </main>
    </div>
    <AnalysisPanel
      v-if="sidebar.visible"
      ref="analysisPanel"
      :key="sidebar.type + '-' + sidebar.mediaId"
      :workspace="workspace"
      :show-msg="showMsg"
      :demo="DEMO_MODE"
      :trap-panel-focus="trapPanelFocus"
    />
    <AuthDialog
      v-if="showAuthModal"
      v-model="authForm"
      :pending-name="pendingFile?.name"
      :auth-mode="authMode"
      :auth-error="authError"
      :auth-message="authMessage"
      :auth-loading="authLoading"
      :trap-panel-focus="trapPanelFocus"
      @close="closeAuthModal()"
      @submit="handleAuth"
      @switch="switchAuthMode()"
    />
    <div
      v-if="message"
      class="notification-bar"
      :class="{ error: messageIsError }"
      :role="messageIsError ? 'alert' : 'status'"
    >
      <span>{{ message }}</span><button
        v-if="messageIsError"
        @click="dismissMessage"
        aria-label="关闭提示"
      >
        <Icon name="close" />
      </button>
    </div>
  </div>
</template>
<script setup>
import { useAudioDownload } from './useAudioDownload.js'
import { formatBytes } from './chunkUpload.js'
import UploadPanel from './components/UploadPanel.vue'
import { useVideoUpload } from './useVideoUpload.js'
import AuthDialog from './components/AuthDialog.vue'
import {
  computed,
  defineAsyncComponent,
  h,
  nextTick,
  ref,
  watch,
  onMounted,
  onUnmounted,
} from 'vue'
import { apiRequest, captureAuthSession, clearAuthToken, hasAuthToken, setAuthToken } from './api'
import { DEMO_ITEM } from './demoData'
import Icon from './components/Icon.vue'
import { useMediaLibrary } from './useMediaLibrary.js'
import { createTaskStreams } from './taskEvents'
import { useAnalysisWorkspace } from './useAnalysisWorkspace'
import MediaCard from './components/MediaCard.vue'
import TaskOverview from './components/TaskOverview.vue'
import { useTaskOverview } from './useTaskOverview.js'

// --- 变量定义 ---
const DEMO_MODE = new URLSearchParams(window.location.search).has('demo')
const MESSAGE_TIMEOUT_MS = 4000
const message = ref('')
const messageIsError = ref(false)
let authRequestVersion = 0
const analysisPanel = ref(null)
// The library remains available if a stale tab cannot fetch the new analysis bundle.
const panelNotice = (text) => () =>
  h('div', { class: 'panel-notice', role: 'status' }, [
    h('p', text),
    h('button', { type: 'button', onClick: () => closeSidebar() }, '返回工作台'),
  ])
const AnalysisPanel = defineAsyncComponent({
  loader: () => import('./components/AnalysisPanel.vue'),
  loadingComponent: panelNotice('正在打开分析面板…'),
  errorComponent: panelNotice('分析面板加载失败，请检查网络或刷新页面后重试。'),
})
const deletingId = ref(null)
const isOffline = ref(typeof navigator !== 'undefined' && navigator.onLine === false)
const streamingTasks = ref([])
const overviewPanel = ref(null)
const currentUser = ref(null)
const showAuthModal = ref(false)
const authMode = ref('login')
const authLoading = ref(false)
const authMessage = ref('')
const authError = ref(false)
const authForm = ref({ username: '', password: '', nickname: '' })
const taskStreams = createTaskStreams({
  onTerminal: (task) => overview.finish(task),
  onPark: (task) => overview.park(task),
  isFocused: (task) =>
    sidebar.value.visible &&
    task.id === sidebar.value.mediaId &&
    task.type === sidebar.value.type &&
    (task.type === 'text' ||
      (task.goal === sidebar.value.goal && task.mode === sidebar.value.analysisMode)),
  onActiveChange: (tasks) => {
    streamingTasks.value = tasks
  },
})
let messageTimer = null

let focusBeforeAuth = null
let focusBeforeSidebar = null

// --- 状态展示 ---
const activeTaskByMedia = computed(() => {
  const tasks = new Map()
  for (const task of activeTasks.value) {
    const key = String(task.id)
    if (!tasks.has(key) || task.type === 'ai') tasks.set(key, task)
  }
  return tasks
})

const systemStatusText = computed(() => {
  if (isOffline.value) return '网络已断开'
  if (uploading.value) {
    if (uploadProgress.value.phase === 'checking')
      return '校验 ' + uploadProgress.value.percent + '%'
    return uploadProgress.value.percent !== null
      ? `上传 ${uploadProgress.value.percent}%`
      : '处理中'
  }
  if (importPaused.value) return '导入待重连'
  if (importMessage.value) return '链接导入中'
  if (activeTasks.value.length) return `后台任务 ${activeTasks.value.length}`
  return '系统就绪'
})

const {
  list,
  visibleList,
  hasMore,
  listError,
  listLoading,
  searchQuery,
  fetchList,
  retryList,
  removeMedia,
  resetLibrary,
} = useMediaLibrary(currentUser, DEMO_MODE)
const workspace = useAnalysisWorkspace({
  demoMode: DEMO_MODE,
  taskStreams,
  showMessage: (...args) => showMsg(...args),
  findMediaItem: (id) => list.value.find((item) => item.id === id),
  onAnswerAppended: () => analysisPanel.value?.scrollToLatestAnswer?.(),
})
const {
  sidebar,
  transcribe,
  closeSidebar,
  openAgent,
  showDemoResult,
  resetWorkspace,
  discardMediaWorkspace,
} = workspace
const overview = useTaskOverview({
  currentUser,
  demo: DEMO_MODE,
  streaming: streamingTasks,
  pending: workspace.pendingTasks,
})
const { active: activeTasks, ended: recentTasks, error: taskSyncError } = overview
function viewTask(task) {
  if (task.type === 'text') return transcribe(task.id, task)
  return openAgent(task, task)
}
function openLibraryItem(item) {
  const task = activeTaskByMedia.value.get(String(item.id))
  return task?.type === 'ai' ? openAgent(item, task) : openAgent(item)
}
const {
  videoUrl,
  importMessage,
  importPaused,
  resumeImport,
  stopTracking,
  pendingFile,
  confirmSelection,
  clearSelection,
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
} = useVideoUpload({
  currentUser,
  demo: DEMO_MODE,
  showMsg: (...args) => showMsg(...args),
  fetchList,
  openAuthModal: () => openAuthModal(),
  openAgent: (media) => {
    // An upload can finish while the user is reading a different report.
    if (!sidebar.value.visible && !showAuthModal.value) return openAgent(media)
  },
})

/** 成功提示自动消失；错误提示保留到用户点掉，避免关键失败原因 4 秒后就没了。 */
const showMsg = (msg, isError = false) => {
  clearTimeout(messageTimer)
  messageTimer = null
  message.value = msg
  messageIsError.value = isError
  if (isError) return
  messageTimer = setTimeout(() => {
    if (message.value !== msg) return
    message.value = ''
    messageIsError.value = false
  }, MESSAGE_TIMEOUT_MS)
}

const dismissMessage = () => {
  if (!messageIsError.value) return
  clearTimeout(messageTimer)
  messageTimer = null
  message.value = ''
  messageIsError.value = false
}

const deleteItem = async (item) => {
  if (DEMO_MODE) {
    removeMedia(item.id)
    discardMediaWorkspace(item.id)
    showMsg('演示任务已移除')
    return
  }
  if (deletingId.value) return
  const runningTask = activeTaskByMedia.value.get(String(item.id))
  const warning = runningTask
    ? '\n\n注意：该视频还有任务正在后台执行，删除后这次的结果会丢失。'
    : ''
  if (!confirm(`确认要永久删除 "${item.filename}" 吗？${warning}`)) return
  deletingId.value = item.id
  const isCurrentSession = captureAuthSession()
  try {
    const res = await apiRequest(`/media/delete?id=${item.id}`, { method: 'DELETE' })
    const text = await res.text()
    if (!isCurrentSession()) return
    if (res.ok) {
      showMsg(`已删除 ${item.filename}`)
      removeMedia(item.id)
      overview.forget(item.id)
      discardMediaWorkspace(item.id)
    } else {
      showMsg('❌ ' + text, true)
    }
  } catch (e) {
    if (!isCurrentSession()) return
    showMsg('❌ 删除请求失败', true)
  } finally {
    if (isCurrentSession()) deletingId.value = null
  }
}

const { audioBytes, audioDownload, downloadAudio } = useAudioDownload(showMsg, DEMO_MODE)
const restoreFocus = (element) => {
  if (element?.isConnected && typeof element.focus === 'function') element.focus()
}

const openAuthModal = () => {
  if (showAuthModal.value) return
  focusBeforeAuth = document.activeElement
  showAuthModal.value = true
  authMessage.value = ''
  authForm.value = { username: '', password: '', nickname: '' }
}
const closeAuthModal = (keepSelection = false) => {
  if (!keepSelection) clearSelection()
  authForm.value.password = ''
  authRequestVersion += 1
  authLoading.value = false
  showAuthModal.value = false
  const previous = focusBeforeAuth
  nextTick(() => restoreFocus(previous))
  focusBeforeAuth = null
}
const closeActiveOverlay = () => {
  if (showAuthModal.value) closeAuthModal()
  else if (sidebar.value.visible) closeSidebar()
}
const handleKeydown = (event) => {
  if (!event.isComposing && event.key === 'Escape') closeActiveOverlay()
}

/** 弹窗内循环 Tab，键盘用户不会一路跳到被遮住的背景里。 */
const trapPanelFocus = (event, panel) => {
  if (event.key !== 'Tab' || !panel) return
  const focusable = [
    ...panel.querySelectorAll(
      'button, input, textarea, select, a[href], summary, [tabindex]:not([tabindex="-1"])',
    ),
  ].filter((element) => !element.disabled && element.offsetParent !== null)
  if (!focusable.length) return
  const first = focusable[0]
  const last = focusable[focusable.length - 1]
  const active = document.activeElement
  if (event.shiftKey && (active === first || active === panel || !panel.contains(active))) {
    event.preventDefault()
    last.focus()
  } else if (!event.shiftKey && active === last) {
    event.preventDefault()
    first.focus()
  }
}

const switchAuthMode = ({ keepMessage = false } = {}) => {
  authMode.value = authMode.value === 'login' ? 'register' : 'login'
  if (!keepMessage) authMessage.value = ''
}
const handleAuth = async () => {
  if (authLoading.value) return
  if (!authForm.value.username || !authForm.value.password) {
    authMessage.value = '请输入完整的账号和密码'
    authError.value = true
    return
  }
  authLoading.value = true
  authMessage.value = ''
  const requestVersion = ++authRequestVersion
  const mode = authMode.value
  const endpoint = mode === 'login' ? '/user/login' : '/user/register'
  try {
    const res = await apiRequest(endpoint, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(authForm.value),
    })
    if (requestVersion !== authRequestVersion) return
    if (!res.ok) {
      const message = await res.text()
      if (requestVersion !== authRequestVersion) return
      authMessage.value = message || `请求失败（HTTP ${res.status}）`
      authError.value = true
      return
    }
    const data = await res.json().catch(() => null)
    if (requestVersion !== authRequestVersion) return
    if (!data?.userInfo) {
      authMessage.value = '服务端返回异常，请稍后重试'
      authError.value = true
      return
    }
    if (mode === 'login') {
      setAuthToken(data.token)
      currentUser.value = data.userInfo
      localStorage.setItem('user', JSON.stringify(data.userInfo))
      closeAuthModal(true)
      showMsg(`欢迎回来，${data.userInfo.nickname}`)
      fetchList()
    } else {
      authMessage.value = '注册成功，账号密码已保留，直接点“立即登录”即可'
      authError.value = false
      switchAuthMode({ keepMessage: true })
    }
  } catch (e) {
    if (requestVersion !== authRequestVersion) return
    console.error(e)
    authMessage.value = e?.message || '网络连接错误'
    authError.value = true
  } finally {
    if (requestVersion === authRequestVersion) authLoading.value = false
  }
}
/** 退出与登录失效走同一套清理，避免两处漏掉不同的字段。 */
const onExternalSession = (event) => {
  if (!['authToken', 'user', null].includes(event.key) || DEMO_MODE) return
  resetSessionState(false)
  dismissMessage()
  const saved = localStorage.getItem('user')
  if (saved && hasAuthToken()) {
    try {
      currentUser.value = JSON.parse(saved)
      closeAuthModal()
      void fetchList()
    } catch {}
  }
}
const resetSessionState = (removeUser = true) => {
  audioDownload.value?.abort()
  resetUpload()
  resetLibrary()
  authRequestVersion += 1
  authLoading.value = false
  deletingId.value = null
  taskStreams.stopAll()
  resetWorkspace()
  currentUser.value = null
  if (removeUser) localStorage.removeItem('user')
}

const logout = () => {
  if (hasAuthToken()) {
    apiRequest('/user/logout', { method: 'POST' }).catch(() => {})
  }
  resetSessionState()
  clearAuthToken()
  showMsg('已退出系统')
}

const handleAuthExpired = () => {
  resetSessionState()
  showMsg('登录状态已失效，请重新登录', true)
  openAuthModal()
}

const handleOnline = () => {
  isOffline.value = false
  void overview.refresh()
  if (importPaused.value) void resumeImport()
  showMsg('网络已恢复，正在同步最新状态')
  if (!DEMO_MODE && currentUser.value) fetchList()
}

const handleOffline = () => {
  isOffline.value = true
  showMsg('网络已断开：上传会自动重试，后台任务会在恢复后继续', true)
}

// 上传中误关标签页会白丢已传分片，这里让浏览器先问一句。
const handleBeforeUnload = (event) => {
  if (!uploading.value) return
  event.preventDefault()
  event.returnValue = ''
}

// Lock the background while either dialog owns focus.
const overlayOpen = computed(() => sidebar.value.visible || showAuthModal.value)
watch(overlayOpen, (open) => {
  document.body.classList.toggle('overlay-open', open)
})

watch(
  () => sidebar.value.visible,
  async (visible) => {
    if (visible) {
      focusBeforeSidebar = document.activeElement
      await nextTick()
      return
    }
    await nextTick()
    restoreFocus(focusBeforeSidebar)
    focusBeforeSidebar = null
  },
)

onMounted(() => {
  window.addEventListener('storage', onExternalSession)
  window.addEventListener('auth-expired', handleAuthExpired)
  window.addEventListener('keydown', handleKeydown)
  window.addEventListener('online', handleOnline)
  window.addEventListener('offline', handleOffline)
  window.addEventListener('beforeunload', handleBeforeUnload)
  if (DEMO_MODE) {
    currentUser.value = { id: 1, nickname: 'Agent Demo' }
    list.value = [DEMO_ITEM]
    openAgent(DEMO_ITEM)
    showDemoResult()
    return
  }
  const savedUser = localStorage.getItem('user')
  if (savedUser && hasAuthToken()) {
    try {
      currentUser.value = JSON.parse(savedUser)
    } catch (e) {}
  }
  fetchList()
})
onUnmounted(() => {
  audioDownload.value?.abort()
  resetUpload()
  resetLibrary()
  authRequestVersion += 1
  resetWorkspace()
  window.removeEventListener('storage', onExternalSession)
  window.removeEventListener('auth-expired', handleAuthExpired)
  window.removeEventListener('keydown', handleKeydown)
  window.removeEventListener('online', handleOnline)
  window.removeEventListener('offline', handleOffline)
  window.removeEventListener('beforeunload', handleBeforeUnload)
  clearTimeout(messageTimer)
  document.body.classList.remove('overlay-open')
  taskStreams.stopAll()
})
</script>
