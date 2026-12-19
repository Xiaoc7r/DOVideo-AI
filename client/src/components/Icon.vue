<script setup>
defineProps({ name: { type: String, required: true }, size: { type: Number, default: 18 } })
const paths = {
  back: 'M19 12H5m6-6-6 6 6 6',
  copy: 'M9 9h11v12H9zM5 15H3V3h11v2',
  download: 'M12 3v12m-5-5 5 5 5-5M4 16v4h16v-4',
  play: 'M7 4v16l13-8z',
  search: 'M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0M15 15l6 6',
  report: 'M5 3h10l4 4v14H5zM9 12h6m-6 4h4M14 3v5h5',
  history: 'M4 6v5h5M4 10a8 8 0 1 1 1 7M12 8v5l3 2',
  timeline: 'M9 6h11M9 12h9M9 18h11M4 6h.5M4 12h.5M4 18h.5',
  send: 'M12 20V4m-7 7 7-7 7 7',
  close: 'M6 6l12 12M6 18 18 6',
  edit: 'm4 16-1 5 5-1L21 7l-4-4zM14 6l4 4',
  next: 'M5 12h14l-6-6m6 6-6 6',
  up: 'M5 11h4l4-8c2 0 3 1 2 4l-1 3h5q3 0 2 3l-2 7H5zM8 11v9',
  down: 'M5 13h4l4 8c2 0 3-1 2-4l-1-3h5q3 0 2-3l-2-7H5zM8 13V4',
}
</script>
<template>
  <svg
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    stroke-width="1.8"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
  >
    <path :d="paths[name]" />
  </svg>
</template>
