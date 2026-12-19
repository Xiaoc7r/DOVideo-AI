<script setup>
import { ref, watch, onBeforeUnmount } from 'vue'
import { currentChapter, timeLabel } from '../chapters.js'
import Icon from './Icon.vue'
const props = defineProps({
  panel: { type: Object, required: true },
  chapters: { type: Array, required: true },
  demo: Boolean,
})
const emit = defineEmits(['message', 'retry', 'failed'])
const player = ref(null)
const active = ref(-1)
const cueList = ref(null)
let pendingSeek
function updateChapter() {
  active.value = currentChapter(props.chapters, player.value?.currentTime ?? 0)
}
function stop() {
  pendingSeek?.abort()
  player.value?.pause()
}
watch(() => props.panel.playbackUrl, stop, { flush: 'sync' })
watch(() => props.chapters, updateChapter, { immediate: true })
// Reposition only the time rail. Scrolling the whole page would interrupt reading.
watch(
  active,
  (index) => {
    const rail = cueList.value
    const item = rail?.children[index]
    if (!item) return
    const box = rail.getBoundingClientRect()
    const cue = item.getBoundingClientRect()
    if (cue.left < box.left || cue.right > box.right) rail.scrollLeft += cue.left - box.left - 3
    if (cue.top < box.top || cue.bottom > box.bottom) rail.scrollTop += cue.top - box.top - 3
  },
  { flush: 'post' },
)
onBeforeUnmount(stop)
function seek(seconds) {
  pendingSeek?.abort()
  if (!Number.isFinite(seconds)) return
  const video = player.value
  if (!video) {
    emit(
      'message',
      props.panel.playbackLoading ? '视频还在载入，请稍后再试' : '原视频不可用，请重新加载',
      true,
    )
    return
  }
  if (video.readyState === 0) {
    pendingSeek = new AbortController()
    video.addEventListener('loadedmetadata', () => seek(seconds), {
      once: true,
      signal: pendingSeek.signal,
    })
    return
  }
  const limit = Number.isFinite(video.duration)
    ? Math.max(0, video.duration - 0.1)
    : Number.MAX_SAFE_INTEGER
  video.currentTime = Math.max(0, Math.min(seconds, limit))
  video.play().catch((error) => {
    if (error.name !== 'AbortError' && video === player.value)
      emit('message', '已定位，请在播放器中点击播放')
  })
  updateChapter()
  if (video.getBoundingClientRect().top < 0)
    video.scrollIntoView({
      block: 'nearest',
      behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'instant' : 'smooth',
    })
}
defineExpose({ seek })
</script>
<template>
  <section class="source-video" aria-label="视频与时间轴">
    <video
      v-if="panel.playbackUrl"
      ref="player"
      :src="panel.playbackUrl"
      :poster="demo ? '/tree-cover.webp' : undefined"
      controls
      playsinline
      preload="metadata"
      aria-label="视频原片"
      @timeupdate="updateChapter"
      @seeked="updateChapter"
      @error="emit('failed')"
    ></video>
    <div v-else class="video-fallback" role="status">
      <p>{{ panel.playbackLoading ? '正在载入视频…' : panel.playbackError || '原视频暂不可用' }}</p>
      <button v-if="!panel.playbackLoading" type="button" @click="emit('retry')">重新加载</button>
    </div>
    <div v-if="chapters.length && !panel.loading && panel.mode === 'result'" class="chapters">
      <h3>
        <Icon name="timeline" />关键时间点 <span>{{ chapters.length }}</span>
      </h3>
      <div ref="cueList" class="cue-list">
        <button
          v-for="(cue, index) in chapters"
          :key="cue.time"
          :aria-current="index === active ? 'time' : undefined"
          :title="cue.title"
          @click="seek(cue.time)"
        >
          <Icon :name="index === active ? 'play' : 'next'" :size="14" /><time>{{
            timeLabel(cue.time)
          }}</time
          ><span>{{ cue.title }}</span>
        </button>
      </div>
    </div>
    <p v-else-if="panel.playbackUrl" class="video-caption">
      {{ demo ? '示例课程使用预设报告，支持跳转画面和检索。' : '播放原片，随时对照分析结果。' }}
    </p>
  </section>
</template>
