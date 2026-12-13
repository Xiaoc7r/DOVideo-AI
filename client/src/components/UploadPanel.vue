<template>
  <div class="upload-wrapper">
    <input
      type="file"
      id="file-input"
      @change="handleFileChange"
      accept=".mp4,.mov,.mkv,.avi,.webm,.m4v"
      hidden
    />

    <div
      class="upload-magnet"
      :class="{ processing: uploading, 'is-dragover': isDragOver }"
      @dragenter.prevent="handleDragEnter"
      @dragover.prevent="isDragOver = true"
      @dragleave.prevent="handleDragLeave"
      @drop.prevent="handleDrop"
    >
      <div class="split-container" v-if="!uploading">
        <label
          role="button"
          tabindex="0"
          @keydown.enter.prevent="$event.currentTarget.click()"
          @keydown.space.prevent="$event.currentTarget.click()"
          for="file-input"
          class="skew-pane pane-local"
        >
          <div class="pane-content unskew">
            <div class="magnet-icon">
              <svg
                width="42"
                height="42"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="1.5"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"></path>
                <polyline points="17 8 12 3 7 8"></polyline>
                <line x1="12" y1="3" x2="12" y2="15"></line>
              </svg>
            </div>
            <span class="magnet-title">LOCAL FILE</span>
            <span class="magnet-desc">{{ isDragOver ? '松手上传' : '点击 / 拖拽本地文件' }}</span>
          </div>
        </label>

        <div class="split-gap"></div>

        <div class="skew-pane pane-url">
          <div class="pane-content unskew">
            <div class="magnet-icon">
              <svg
                width="42"
                height="42"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="1.5"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <circle cx="12" cy="12" r="10"></circle>
                <line x1="2" y1="12" x2="22" y2="12"></line>
                <path
                  d="M12 2a15.3 15.3 0 0 1 4 10 15.3 15.3 0 0 1-4 10 15.3 15.3 0 0 1 4-10z"
                ></path>
              </svg>
            </div>
            <span class="magnet-title">WEB LINK</span>
            <span class="magnet-desc">B站 / YouTube / 抖音</span>

            <div class="url-input-box" @click.stop>
              <input
                v-model="videoUrl"
                type="text"
                inputmode="url"
                autocomplete="off"
                spellcheck="false"
                placeholder="粘贴视频链接..."
                aria-label="视频链接"
                :disabled="uploading"
                @keyup.enter="$emit('import-url')"
              />
              <button
                class="url-go-btn"
                :disabled="uploading"
                @click="$emit('import-url')"
                aria-label="解析视频链接"
              >
                <svg
                  width="16"
                  height="16"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="3"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                >
                  <polyline points="9 18 15 12 9 6"></polyline>
                </svg>
              </button>
            </div>
          </div>
        </div>
      </div>

      <div class="magnet-content busy" v-else>
        <div class="quantum-loader"></div>
        <span class="busy-text">{{ uploadProgress.label }}</span>
        <span v-if="uploadProgress.filename" class="busy-file">{{ uploadProgress.filename }}</span>
        <div
          v-if="uploadProgress.percent !== null"
          class="upload-progress"
          role="progressbar"
          aria-label="视频上传进度"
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

      <div class="border-glow"></div>
    </div>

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
  uploadProgress: { type: Object, required: true },
  cancellable: Boolean,
  resumeHint: String,
})
const emit = defineEmits(['select', 'import-url', 'cancel', 'resume', 'discard'])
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
