<template>
  <article class="media-row">
    <div class="row-identity">
      <svg
        class="media-glyph"
        width="38"
        height="38"
        viewBox="0 0 40 40"
        fill="none"
        aria-hidden="true"
      >
        <rect width="40" height="40" rx="10" fill="currentColor" opacity=".08" />
        <rect
          x="10"
          y="10"
          width="20"
          height="20"
          rx="4"
          stroke="currentColor"
          stroke-width="1.7"
        />
        <path d="M18 15.5v9l7-4.5z" fill="currentColor" />
      </svg>
      <div>
        <h3 :title="item.filename">{{ item.filename }}</h3>
        <time>{{ formatTime(item.uploadTime) }}</time>
      </div>
    </div>
    <span class="media-status" :class="statusClass" :title="statusTitle">{{ statusLabel }}</span>
    <button
      class="row-delete"
      :title="deleting ? '正在删除' : '删除视频'"
      :aria-label="'删除 ' + item.filename"
      :disabled="deleting"
      @click="emit('delete', item)"
    >
      <svg
        width="18"
        height="18"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        stroke-width="1.8"
        stroke-linecap="round"
      >
        <path d="M3 6h18M9 6V3h6v3M6 6l1 15h10l1-15m-8 5v5m4-5v5" />
      </svg>
    </button>
    <button
      class="row-audio"
      :disabled="unavailable"
      :title="actionTitle('下载音频')"
      @click="emit('download', item)"
    >
      下载音频
    </button>
    <button
      class="row-text"
      :disabled="unavailable"
      :title="actionTitle('提取文字')"
      @click="emit('transcribe', item.id)"
    >
      提取文字
    </button>
    <button
      class="ai-core"
      :disabled="unavailable"
      :title="actionTitle('分析')"
      @click="emit('analyze', item)"
    >
      {{ task?.type === 'ai' ? '查看进度' : '视频分析' }}
      <svg
        width="16"
        height="16"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        stroke-width="2"
        stroke-linecap="round"
        stroke-linejoin="round"
      >
        <path d="M5 12h14l-6-6m6 6-6 6" />
      </svg>
    </button>
  </article>
</template>
<script setup>
import { computed } from 'vue'

const props = defineProps({
  item: { type: Object, required: true },
  task: { type: Object, default: null },
  deleting: { type: Boolean, default: false },
})
const emit = defineEmits(['delete', 'download', 'transcribe', 'analyze'])
const statusClass = computed(() =>
  props.task ? 'processing' : mediaStatusClass(props.item.status),
)
const statusLabel = computed(() =>
  props.task?.pending
    ? '提交中'
    : props.task?.state === 'QUEUED'
      ? '排队中'
      : props.task?.state === 'RETRYING'
        ? '等待重试'
        : props.task
          ? props.task.type === 'ai'
            ? '分析中'
            : '转写中'
          : mediaStatusLabel(props.item.status),
)
const statusTitle = computed(() =>
  !props.task
    ? null
    : props.task.type === 'ai'
      ? '可在后台任务中查看分析进度'
      : '可在后台任务中查看转写进度',
)
const actionTitle = (label) =>
  props.item.status === 'COMPLETED' ? null : `视频尚未处理完成，暂时无法${label}`

const mediaStatusClass = (status) =>
  ['COMPLETED', 'PROCESSING', 'FAILED'].includes(status) ? status.toLowerCase() : 'unknown'
const mediaStatusLabel = (status) =>
  ({
    COMPLETED: '可分析',
    PROCESSING: '处理中',
    FAILED: '处理失败',
  })[status] || '等待处理'

const formatTime = (timeStr) => {
  if (!timeStr) return '--'
  const date = new Date(timeStr)
  if (Number.isNaN(date.getTime())) return '--'
  return `${date.getMonth() + 1}/${date.getDate()} ${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`
}
const unavailable = computed(() => props.deleting || props.item.status !== 'COMPLETED')
</script>
