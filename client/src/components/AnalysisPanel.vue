<script setup>
import {
  computed,
  ref,
  shallowRef,
  watch,
  nextTick,
  onMounted,
  onBeforeUnmount,
  defineAsyncComponent,
  h,
} from 'vue'
import { apiRequest } from '../api.js'
import { timeLabel } from '../chapters.js'
import VideoReview from './VideoReview.vue'
import Icon from './Icon.vue'
import AgentDiagnostics from './AgentDiagnostics.vue'
import '../analysis.css'
const MarkdownContent = defineAsyncComponent({
  loader: () => import('./MarkdownContent.vue'),
  delay: 180,
  loadingComponent: () => h('p', { role: 'status' }, '正在排版报告…'),
  errorComponent: () =>
    h('p', { role: 'alert' }, '无法加载报告视图，请先复制或导出正文，稍后刷新重试。'),
})
const props = defineProps({
  workspace: { type: Object, required: true },
  demo: Boolean,
  trapPanelFocus: Function,
  showMsg: Function,
})
const {
  sidebar,
  goalPresets,
  analysisModes,
  traceStages,
  closeSidebar,
  submitAgent,
  startNewAnalysis,
  cancelNewAnalysis,
  startPlanEdit,
  cancelPlanEdit,
  addPlanTask,
  removePlanTask,
  rerunWithPlan,
  submitFollowUp,
  searchEvidence,
  sendFeedback,
  retryPlayback,
  handlePlaybackError,
} = props.workspace
const { showMsg } = props
const sidebarPanel = ref(null)
const sidebarBody = ref(null)
const layout = ref(null)
const reportPane = ref(null)
function resetScroll() {
  if (sidebarBody.value) sidebarBody.value.scrollTop = 0
  // On narrow screens the player and report share the outer scroll container.
  if (!layout.value || !reportPane.value) return
  const offset =
    reportPane.value.getBoundingClientRect().top - layout.value.getBoundingClientRect().top
  if (offset < 0) layout.value.scrollTop += offset
}
const video = ref(null)
const chapters = shallowRef([])
const tab = ref('report')
const tabs = [
  ['report', '分析报告'],
  ['search', '证据检索'],
  ['history', '分析详情'],
]
const isReport = computed(
  () => sidebar.value.type === 'ai' && sidebar.value.mode === 'result' && !sidebar.value.loading,
)
const caption = computed(() => sidebar.value.title.replace(/^(Video Agent|全量文字提取) · /, ''))
const mode = computed(
  () => analysisModes.find((m) => m.value === sidebar.value.analysisMode)?.title,
)
const elapsedSeconds = ref(0)
let elapsedTimer
watch(
  () => sidebar.value.loading,
  (loading) => {
    clearInterval(elapsedTimer)
    elapsedSeconds.value = 0
    if (loading) {
      const start = Date.now()
      elapsedTimer = setInterval(() => {
        elapsedSeconds.value = Math.floor((Date.now() - start) / 1000)
      }, 1000)
    }
  },
  { immediate: true },
)
onBeforeUnmount(() => clearInterval(elapsedTimer))
onMounted(() => sidebarPanel.value?.focus())
watch(
  [isReport, () => sidebar.value.mediaId],
  () => {
    tab.value = 'report'
    chapters.value = []
    resetScroll()
  },
  { flush: 'sync' },
)
function changeTab(key) {
  tab.value = key
  resetScroll()
}
function seekEvidence(event) {
  const a = event.target.closest('a[href^="#video-t="]')
  if (!a) return
  event.preventDefault()
  video.value?.seek(Number(a.getAttribute('href').slice(9)))
}
const formatEvidenceTime = (ms) => timeLabel(ms / 1000)
const elapsedLabel = computed(() => {
  const total = elapsedSeconds.value
  if (total < 1) return ''
  const minutes = String(Math.floor(total / 60)).padStart(2, '0')
  return `${minutes}:${String(total % 60).padStart(2, '0')}`
})

const loadingHeadline = computed(() => {
  const fallback = sidebar.value.type === 'ai' ? 'Agent 正在分析视频证据' : '正在识别视频语音'
  const headline = sidebar.value.statusMessage || fallback
  // 用“已等待”而不是“已运行”：接管历史任务时计时是从打开面板算起的。
  return elapsedLabel.value ? `${headline} · 已等待 ${elapsedLabel.value}` : headline
})

const transcriptMeta = computed(() => {
  const length = sidebar.value.content?.length || 0
  if (!length) return ''
  return `共 ${length.toLocaleString('zh-CN')} 字`
})

const scrollToLatestAnswer = async () => {
  if (tab.value !== 'report') {
    showMsg('追问已回答，可在分析报告中查看')
    return
  }
  await nextTick()
  const container = sidebarBody.value?.querySelector('.markdown-content')
  if (!container) return
  const headings = [...container.querySelectorAll('h2')].filter(
    (h) => h.textContent.trim() === '追问',
  )
  const anchor = headings.length ? headings[headings.length - 1] : container.lastElementChild
  anchor?.scrollIntoView({
    behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'instant' : 'smooth',
    block: 'start',
  })
}

const focusEvidence = async (hit) => {
  video.value?.seek(hit.startMs / 1000)
  if (hit.expanded || hit.fetching) return
  const id = sidebar.value.mediaId
  hit.fetching = true
  try {
    let detail = hit
    if (!props.demo) {
      const response = await apiRequest(
        '/analysis/evidence-detail?' + new URLSearchParams({ id, startMs: hit.startMs }),
      )
      if (!response.ok) throw new Error('无法读取证据')
      detail = await response.json()
    }
    if (id === sidebar.value.mediaId && sidebar.value.evidenceResults.includes(hit))
      hit.expanded = [detail.transcript, ...(detail.ocrTexts || [])].filter(Boolean).join('\n')
  } catch {
    if (sidebar.value.evidenceResults.includes(hit))
      showMsg('暂时无法加载完整证据，已保留摘要', true)
  } finally {
    hit.fetching = false
  }
}
/** Clipboard API 在非 HTTPS 环境不可用，这里保留一条降级路径，避免“复制失败”变成死路。 */
const copyToClipboard = async (text) => {
  let scratch
  try {
    await navigator.clipboard.writeText(text)
    return true
  } catch {
    // 继续走下面的降级方案。
  }
  try {
    scratch = document.createElement('textarea')
    scratch.value = text
    scratch.setAttribute('readonly', '')
    scratch.style.position = 'fixed'
    scratch.style.top = '0'
    scratch.style.opacity = '0'
    document.body.appendChild(scratch)
    scratch.select()
    const copied = document.execCommand('copy')
    scratch.remove()
    return copied
  } catch {
    return false
  } finally {
    scratch?.remove()
  }
}

const copyResult = async () => {
  const content = sidebar.value.content
  if (!content) {
    showMsg('还没有可复制的内容', true)
    return
  }
  const label = sidebar.value.type === 'ai' ? '分析结果' : '转写全文'
  if (await copyToClipboard(content)) showMsg(`${label}已复制`)
  else showMsg('复制失败，请手动选中内容后复制', true)
}

const resultFileBaseName = () => {
  const title = sidebar.value.title || ''
  const raw = title.split(' · ').slice(1).join(' · ') || title
  const cleaned = raw
    .replace(/\.[^/.]+$/, '')
    .replace(/[\\/:*?"<>|]/g, '_')
    .trim()
  return cleaned || (sidebar.value.type === 'ai' ? 'analysis' : 'transcript')
}

const downloadResult = () => {
  const content = sidebar.value.content
  if (!content) {
    showMsg('还没有可导出的内容', true)
    return
  }
  const isMarkdown = sidebar.value.type === 'ai'
  const blob = new Blob([content], {
    type: isMarkdown ? 'text/markdown;charset=utf-8' : 'text/plain;charset=utf-8',
  })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `${resultFileBaseName()}.${isMarkdown ? 'md' : 'txt'}`
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  // 立刻 revoke 在部分浏览器会导致下载拿不到内容，延后一拍更稳。
  setTimeout(() => URL.revokeObjectURL(url), 0)
  showMsg(`已导出 ${link.download}`)
}

defineExpose({ scrollToLatestAnswer })
</script>
<template>
  <div
    ref="sidebarPanel"
    role="dialog"
    aria-modal="true"
    tabindex="-1"
    :aria-label="sidebar.title || '任务详情'"
    class="analysis-panel"
    @keydown="trapPanelFocus($event, sidebarPanel)"
  >
    <header class="analysis-head">
      <button class="back" @click="closeSidebar" aria-label="关闭分析面板">
        <Icon name="back" /> <span>工作台</span>
      </button>
      <h2 :title="caption">{{ caption }}</h2>
      <span v-if="demo" class="sample-badge">示例</span>
      <button v-if="sidebar.previousReport" class="back restore-report" @click="cancelNewAnalysis">
        返回报告
      </button>
      <div v-if="isReport" class="result-actions">
        <button
          type="button"
          :disabled="!sidebar.content"
          @click="copyResult"
          aria-label="复制结果"
          title="复制结果"
        >
          <Icon name="copy" /><span>复制</span>
        </button>
        <button
          type="button"
          :disabled="!sidebar.content"
          @click="downloadResult"
          aria-label="导出 Markdown"
          title="导出 Markdown"
        >
          <Icon name="download" /><span>导出</span>
        </button>
        <button
          class="new-goal"
          @click="startNewAnalysis"
          title="重新分析"
          aria-label="重新分析"
          :disabled="sidebar.rerunLoading"
        >
          <Icon name="edit" /><span>重新分析</span>
        </button>
      </div>
    </header>
    <div ref="layout" class="analysis-layout" :class="{ 'text-only': sidebar.type === 'text' }">
      <VideoReview
        v-if="sidebar.type === 'ai'"
        ref="video"
        :chapters="chapters"
        :panel="sidebar"
        :demo="demo"
        @failed="handlePlaybackError"
        @retry="retryPlayback"
        @message="showMsg"
      />
      <section ref="reportPane" class="report-pane">
        <div v-if="isReport" class="report-tabs" role="group" aria-label="分析视图">
          <button
            v-for="[key, label] in tabs"
            :key="key"
            :aria-pressed="tab === key"
            @click="changeTab(key)"
          >
            <Icon :name="key" :size="16" />{{ label }}
          </button>
        </div>
        <div ref="sidebarBody" class="report-scroll">
          <div v-if="sidebar.type === 'ai' && sidebar.mode === 'compose'" class="agent-composer">
            <h2>想从视频中了解什么？</h2>
            <p v-if="demo" class="sample-note">示例使用预设内容，不会调用模型。</p>
            <p class="agent-caption">分析模式</p>
            <div class="goal-presets agent-mode-row">
              <button
                v-for="m in analysisModes"
                :key="m.value"
                :aria-pressed="sidebar.analysisMode === m.value"
                :class="{ active: sidebar.analysisMode === m.value }"
                @click="sidebar.analysisMode = m.value"
              >
                <strong>{{ m.title }}</strong>
                <span>{{ m.description }}</span>
              </button>
            </div>
            <p class="agent-caption">分析目标</p>
            <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
            <textarea
              v-model="sidebar.goal"
              aria-label="分析目标"
              maxlength="500"
              placeholder="例如：梳理核心观点，给出带时间戳的证据和可执行建议（Ctrl / ⌘ + Enter 提交）"
              @keydown.ctrl.enter.prevent="submitAgent"
              @keydown.meta.enter.prevent="submitAgent"
            ></textarea>
            <p class="field-counter">Ctrl / ⌘ + Enter 提交　{{ sidebar.goal.length }} / 500</p>
            <div class="goal-presets">
              <button
                v-for="preset in goalPresets"
                :key="preset.title"
                :class="{ active: sidebar.goal === preset.prompt }"
                @click="sidebar.goal = preset.prompt"
              >
                <strong>{{ preset.title }}</strong>
                <span>{{ preset.description }}</span>
              </button>
            </div>
            <button
              class="agent-run-btn primary"
              :disabled="!sidebar.goal.trim()"
              @click="submitAgent"
            >
              {{ demo ? '查看示例报告' : sidebar.error ? '重试分析' : '开始分析' }}
              <Icon name="next" />
            </button>
          </div>

          <div v-else-if="sidebar.loading" class="agent-running">
            <div class="loading-state" role="status">
              <div class="quantum-loader small"></div>
              <p aria-live="polite">{{ loadingHeadline }}</p>
              <p v-if="sidebar.streamOffline" class="stream-offline" role="status">
                连接中断，正在自动重连（第 {{ sidebar.streamRetry }} 次）· 任务仍在服务端继续
              </p>
              <p class="loading-hint">可以返回工作台，任务完成后会在本页提醒你。</p>
            </div>
            <div v-if="sidebar.plan?.tasks?.length" class="agent-meta-block">
              <span class="meta-label">任务计划</span>
              <ol>
                <li v-for="task in sidebar.plan.tasks" :key="task">{{ task }}</li>
              </ol>
            </div>
            <AgentDiagnostics title="已完成阶段" :trace-stages="traceStages" />
          </div>

          <div v-else-if="isReport" class="report-view">
            <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
            <section v-show="tab === 'report'">
              <div class="report-summary">
                <span>{{ mode }}模式</span><span v-if="demo">预设报告</span
                ><span v-if="chapters.length">{{ chapters.length }} 个时间点</span>
              </div>
              <MarkdownContent
                :content="sidebar.content"
                @chapters="chapters = $event"
                @click="seekEvidence"
              />
              <p v-if="!sidebar.content" class="empty-note">本次没有可显示的正文，可重新分析。</p>
              <div class="feedback-row">
                <span>这份报告有帮助吗？</span>
                <button
                  v-for="rating in [1, -1]"
                  :key="rating"
                  :disabled="sidebar.feedbackLoading"
                  :aria-pressed="sidebar.feedback === rating"
                  @click="sendFeedback(rating)"
                  :aria-label="rating === 1 ? '有帮助' : '需改进'"
                >
                  <Icon :name="rating === 1 ? 'up' : 'down'" />
                </button>
              </div>
            </section>
            <section v-show="tab === 'search'">
              <h2>定位原片证据</h2>
              <p class="view-note">
                {{
                  demo
                    ? '试试搜索“遍历”，点击结果跳转到对应画面。'
                    : '搜索字幕或画面文字，点击结果查看上下文。'
                }}
              </p>
              <div class="evidence-search">
                <div class="evidence-search-form">
                  <input
                    v-model="sidebar.evidenceQuery"
                    aria-label="视频证据检索"
                    maxlength="500"
                    placeholder="定位 PPT、字幕、代码或某段讲解"
                    @keydown.enter.prevent="!$event.isComposing && searchEvidence()"
                  />
                  <button
                    type="button"
                    :disabled="sidebar.evidenceLoading || !sidebar.evidenceQuery.trim()"
                    @click="searchEvidence"
                  >
                    {{ sidebar.evidenceLoading ? '检索中' : '定位证据' }}
                  </button>
                </div>
                <p v-if="sidebar.evidenceError" class="evidence-search-error" aria-live="polite">
                  {{ sidebar.evidenceError }}
                </p>
                <div
                  v-if="sidebar.evidenceResults.length"
                  class="evidence-search-results"
                  aria-live="polite"
                >
                  <button
                    v-for="(hit, index) in sidebar.evidenceResults"
                    :key="index"
                    type="button"
                    :title="hit.snippet || '该时间段暂无可展示文本'"
                    @click="focusEvidence(hit)"
                  >
                    <strong>{{ formatEvidenceTime(hit.startMs) }}</strong>
                    <small>{{ hit.source || '视频证据' }}</small>
                    <span>{{ hit.snippet || '该时间段暂无可展示文本' }}</span>
                    <span v-if="hit.expanded" class="evidence-full">{{ hit.expanded }}</span>
                  </button>
                </div>
              </div>
            </section>
            <section v-show="tab === 'history'">
              <h2>分析详情</h2>
              <p class="view-note">
                {{ demo ? '示例任务，阶段用时和质量数据均为演示值。' : sidebar.goal }}
              </p>
              <p
                v-if="!sidebar.plan?.tasks?.length && !traceStages.length && !sidebar.evaluation"
                class="empty-note"
              >
                暂无可展示的分析记录。
              </p>
              <div class="agent-inspector-content">
                <div v-if="sidebar.plan?.tasks?.length" class="agent-meta-block">
                  <span class="meta-label">分析计划</span>
                  <div v-if="sidebar.editingPlan" class="plan-editor">
                    <div
                      v-for="(_, index) in sidebar.planDraft"
                      :key="index"
                      class="plan-editor-row"
                    >
                      <input
                        v-model="sidebar.planDraft[index]"
                        maxlength="500"
                        :aria-label="`任务 ${index + 1}`"
                      />
                      <button
                        type="button"
                        aria-label="删除任务"
                        :disabled="sidebar.planDraft.length <= 1"
                        @click="removePlanTask(index)"
                      >
                        <Icon name="close" />
                      </button>
                    </div>
                    <button v-if="sidebar.planDraft.length < 5" type="button" @click="addPlanTask">
                      添加任务
                    </button>
                    <div class="plan-editor-actions">
                      <button type="button" @click="cancelPlanEdit">取消</button>
                      <button type="button" :disabled="sidebar.rerunLoading" @click="rerunWithPlan">
                        {{ sidebar.rerunLoading ? '提交中' : '按新计划重跑' }}
                      </button>
                    </div>
                  </div>
                  <template v-else>
                    <ol>
                      <li v-for="task in sidebar.plan.tasks" :key="task">{{ task }}</li>
                    </ol>
                    <button type="button" class="plan-edit-trigger" @click="startPlanEdit">
                      调整计划
                    </button>
                  </template>
                </div>
                <AgentDiagnostics :trace-stages="traceStages" :evaluation="sidebar.evaluation" />
              </div>
            </section>
          </div>
          <div v-else class="text-content">
            <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
            <template v-if="sidebar.content">
              <div class="result-actions">
                <button type="button" @click="copyResult">复制全文</button>
                <button type="button" @click="downloadResult">导出文本</button>
              </div>
              <p class="text-meta">{{ transcriptMeta }}</p>
              <pre>{{ sidebar.content }}</pre>
            </template>
            <p v-else-if="!sidebar.error" class="text-meta">这个视频还没有可展示的转写文本。</p>
          </div>
        </div>
        <div v-if="isReport && tab === 'report'" class="follow-up-box">
          <textarea
            v-model="sidebar.followUp"
            aria-label="基于视频继续追问"
            maxlength="500"
            :placeholder="demo ? '试试追问：前序遍历是什么意思？' : '继续追问视频内容…'"
            @keydown.ctrl.enter.prevent="submitFollowUp"
            @keydown.meta.enter.prevent="submitFollowUp"
          ></textarea>
          <button
            :disabled="sidebar.followUpLoading || !sidebar.followUp.trim()"
            @click="submitFollowUp"
          >
            <Icon name="send" :size="16" />{{ sidebar.followUpLoading ? '思考中' : '追问' }}
          </button>
        </div>
      </section>
    </div>
  </div>
</template>
