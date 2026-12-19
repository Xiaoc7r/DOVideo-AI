<script setup>
import { onMounted, ref, watch } from 'vue'
import { chaptersIn } from '../chapters.js'
import { renderMarkdown } from '../markdown.js'

const props = defineProps({
  content: { type: String, default: '' },
})

const emit = defineEmits(['chapters'])
const host = ref(null)

const update = () => {
  if (!host.value) return
  host.value.replaceChildren(renderMarkdown(props.content))
  emit('chapters', chaptersIn(host.value))
}

onMounted(update)
watch(() => props.content, update, { flush: 'post' })
</script>

<template>
  <div ref="host" class="markdown-content"></div>
</template>
