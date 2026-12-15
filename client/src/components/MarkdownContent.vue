<script setup>
import { onMounted, ref, watch } from 'vue'
import { renderMarkdown } from '../markdown.js'

const props = defineProps({
  content: { type: String, default: '' },
})

const host = ref(null)

const update = () => {
  if (host.value) host.value.replaceChildren(renderMarkdown(props.content))
}

onMounted(update)
watch(() => props.content, update, { flush: 'post' })
</script>

<template>
  <div ref="host" class="markdown-content"></div>
</template>
