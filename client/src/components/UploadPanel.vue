<template>
  <div class="upload-wrapper">
    <input
      type="file"
      id="file-input"
      @change="handleFileChange"
      accept=".mp4,.mov,.mkv,.avi,.webm,.m4v"
      hidden
      :disabled="uploading"
    />
    <div
      class="upload-magnet"
      :class="{ 'is-dragover': isDragOver }"
      @dragenter.prevent="handleDragEnter"
      @dragover.prevent="isDragOver = true"
      @dragleave.prevent="handleDragLeave"
      @drop.prevent="handleDrop"
    >
      <template v-if="!uploading">
        <label
          role="button"
          tabindex="0"
          @keydown.enter.prevent="$event.currentTarget.click()"
          @keydown.space.prevent="$event.currentTarget.click()"
          for="file-input"
          class="drop-target"
        >
          <svg
            width="25"
            height="25"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="1.8"
            stroke-linecap="round"
            stroke-linejoin="round"
          >
            <path d="M3 15v4a2 2 0 002 2h14a2 2 0 002-2v-4M6 9l6-6 6 6M12 3v12" />
          </svg>
          <span
            ><strong>{{ isDragOver ? '松开以上传' : '选择视频文件' }}</strong
            ><small>或拖到这里 · 最大 2 GB</small></span
          >
        </label>
        <form v-if="!importMessage" class="link-input" @submit.prevent="$emit('import-url')">
          <svg
            width="20"
            height="20"
            viewBox="0 0 24 24"
            stroke="currentColor"
            fill="none"
            stroke-width="1.8"
            stroke-linecap="round"
          >
            <path d="M9 15l6-6m-5-4 2-2a6 6 0 1 1 9 9l-2 2M5 10l-2 2a6 6 0 0 0 9 9l2-2" />
          </svg>
          <input
            v-model="videoUrl"
            type="text"
            inputmode="url"
            autocomplete="off"
            spellcheck="false"
            placeholder="粘贴视频链接"
            aria-label="视频链接"
          />
          <button :disabled="!videoUrl.trim()" aria-label="导入视频链接">导入</button>
        </form>
      </template>
      <div class="magnet-content busy" v-else>
        <div class="quantum-loader"></div>
        <span class="busy-text">{{ uploadProgress.label }}</span>
        <span v-if="uploadProgress.filename" class="busy-file">{{ uploadProgress.filename }}</span>
        <div
          v-if="uploadProgress.percent !== null"
          class="upload-progress"
          role="progressbar"
          :aria-label="uploadProgress.label"
          aria-valuemin="0"
          aria-valuemax="100"
          :aria-valuenow="uploadProgress.percent"
        >
          <span :style="{ width: `${uploadProgress.percent}%` }"></span>
        </div>
        <span v-if="uploadProgress.detail" class="busy-stat" aria-live="polite">{{
          uploadProgress.detail
        }}</span>
        <span v-if="uploadProgress.warning" class="busy-warning" role="status">{{
          uploadProgress.warning
        }}</span>
        <div v-if="cancellable" class="busy-actions">
          <button type="button" @click="$emit('cancel')">取消上传</button>
        </div>
      </div>
    </div>

    <div v-if="importPaused" class="upload-resume" role="status">
      <span>{{ importMessage }}</span>
      <button type="button" @click="$emit('resume-import')">重新连接</button>
      <button type="button" @click="$emit('stop-tracking')">停止跟踪</button>
    </div>
    <p v-else-if="importMessage" class="import-help" role="status">{{ importMessage }}</p>
    <div v-if="resumeHint && !uploading" class="upload-resume" role="status">
      <span>{{ resumeHint }}</span>
      <button type="button" @click="$emit('resume')">继续上传</button>
      <button type="button" @click="$emit('discard')">重新开始</button>
    </div>
  </div>
</template>
<script setup>
import { ref } from 'vue'
const videoUrl = defineModel({ type: String, required: true })
defineProps({
  uploading: Boolean,
  importMessage: String,
  importPaused: Boolean,
  uploadProgress: { type: Object, required: true },
  cancellable: Boolean,
  resumeHint: String,
})
const emit = defineEmits([
  'select',
  'import-url',
  'resume-import',
  'stop-tracking',
  'cancel',
  'resume',
  'discard',
])
const isDragOver = ref(false)
let dragDepth = 0
const handleDragEnter = () => {
  dragDepth += 1
  isDragOver.value = true
}

// 拖过子元素也会触发 dragleave，用进出计数避免提示文案反复闪烁。
const handleDragLeave = () => {
  dragDepth = Math.max(0, dragDepth - 1)
  if (!dragDepth) isDragOver.value = false
}

const resetDragState = () => {
  dragDepth = 0
  isDragOver.value = false
}

function handleFileChange(event) {
  const files = Array.from(event.target.files || [])
  event.target.value = ''
  if (files.length) emit('select', files[0], files.length - 1)
}
function handleDrop(event) {
  resetDragState()
  const files = event.dataTransfer?.files
  if (files?.length) emit('select', files[0], files.length - 1)
}
</script>
