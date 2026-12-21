<script setup>
import { ref } from 'vue'
import Icon from './Icon.vue'
import { modeTitle } from '../analysisGoals.js'
import { taskKey } from '../useTaskOverview.js'

defineProps({
  tasks: { type: Array, required: true },
  recent: { type: Array, required: true },
  syncError: Boolean,
})
const emit = defineEmits(['open', 'refresh', 'clear'])
const panel = ref(null)
defineExpose({
  reveal() {
    panel.value.open = true
    panel.value.querySelector('summary').focus({ preventScroll: true })
    panel.value.scrollIntoView({ block: 'nearest' })
  },
})
const states = {
  QUEUED: '排队中',
  PROCESSING: '处理中',
  RETRYING: '待重试',
  COMPLETED: '已完成',
  FAILED: '未完成',
  ENDED: '已结束',
}
const label = (task) => (task.pending ? '提交中' : states[task.state] || '进行中')
const action = (task) =>
  task.state === 'COMPLETED'
    ? '查看结果'
    : ['FAILED', 'ENDED'].includes(task.state)
      ? '查看详情'
      : '查看进度'
</script>
<template>
  <details ref="panel" id="background-tasks" class="task-overview" open>
    <summary>
      <Icon name="timeline" :size="19" />
      <strong>后台任务</strong>
      <span role="status">{{
        tasks.length
          ? tasks.length + ' 项进行中'
          : recent.length
            ? '最近 ' + recent.length + ' 项'
            : '同步中断'
      }}</span>
      <Icon name="next" :size="16" />
    </summary>
    <div v-if="syncError" role="status" class="sync-error">
      <span>进度暂时无法同步，已提交的任务可在后台继续。</span>
      <button @click="emit('refresh')">重新同步</button>
    </div>
    <ul v-if="tasks.length || recent.length" aria-label="任务列表">
      <li v-for="task in [...tasks, ...recent]" :key="taskKey(task)">
        <button class="task-row" @click="emit('open', task)">
          <span class="state" :data-state="task.state">{{ label(task) }}</span>
          <span class="identity">
            <strong :title="task.filename">{{ task.filename || '视频 ' + task.id }}</strong>
            <span :title="task.goal">{{
              task.type === 'text'
                ? '文字提取'
                : modeTitle(task.mode || 'GENERAL') + ' · ' + task.goal
            }}</span>
          </span>
          <span class="open-task">{{ action(task) }}<Icon name="next" :size="16" /></span>
        </button>
      </li>
    </ul>
    <div class="clear" v-if="recent.length">
      <button title="仅清除本页已结束的任务提示，保留报告和转写" @click="emit('clear')">
        清除已结束提示
      </button>
    </div>
  </details>
</template>
<style scoped>
.task-overview {
  margin-top: 30px;
  border-block: 1px solid var(--line);
}
.task-overview + :global(.workspace-section) {
  margin-top: 32px;
}
summary,
.task-row,
.sync-error,
.open-task,
.state {
  display: flex;
  align-items: center;
}
summary {
  cursor: pointer;
  min-height: 52px;
  gap: 10px;
  list-style: none;
}
summary::-webkit-details-marker {
  display: none;
}
summary > svg:first-child {
  color: var(--lime);
}
summary > svg:last-child {
  margin-left: auto;
  transform: rotate(90deg);
}
details[open] summary > svg:last-child {
  transform: rotate(-90deg);
}
summary span,
.identity span,
.clear,
.sync-error {
  color: var(--muted);
  font-size: 13px;
}
ul {
  padding: 0;
  list-style: none;
  max-height: min(300px, 42vh);
  overflow: auto;
  overscroll-behavior: contain;
}
.task-row {
  width: 100%;
  gap: 20px;
  padding: 12px 10px;
  text-align: left;
  border-top: 1px solid var(--line);
  border-radius: 0;
}
.task-row:hover,
.task-row:focus-visible {
  background: var(--surface);
}
.task-row:focus-visible {
  outline-offset: -3px;
}
.state {
  min-width: 70px;
  gap: 8px;
  font-size: 13px;
  color: var(--lime);
}
.state:before {
  content: '';
  width: 7px;
  height: 7px;
  border-radius: 50%;
  border: 1.5px solid currentColor;
}
.state[data-state='PROCESSING']:before,
.state[data-state='COMPLETED']:before {
  background: currentColor;
}
.state:is([data-state='COMPLETED'], [data-state='ENDED'], [data-state='QUEUED']) {
  color: var(--muted);
}
.state[data-state='FAILED'] {
  color: var(--danger);
}
.identity {
  display: grid;
  grid-template-columns: minmax(120px, 1fr) minmax(150px, 1.6fr);
  gap: 24px;
  align-items: baseline;
  flex: 1;
  min-width: 0;
}
.identity > * {
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
.identity strong {
  font-weight: 550;
  font-size: 14px;
}
.open-task {
  gap: 8px;
  white-space: nowrap;
  font-size: 13px;
}
.task-row:hover .open-task,
.clear button:hover,
.sync-error button {
  color: var(--lime);
}
.sync-error {
  justify-content: space-between;
  gap: 12px;
  padding-block: 4px;
}
.sync-error button,
.clear button {
  min-height: 40px;
  white-space: nowrap;
}
.clear {
  text-align: right;
  border-top: 1px solid var(--line);
}
@media (max-width: 760px) {
  .task-row {
    padding: 10px 2px;
    gap: 9px;
  }
  .identity {
    display: flex;
    flex-direction: column;
    align-items: stretch;
    gap: 2px;
  }
  .open-task {
    gap: 2px;
  }
  .state {
    min-width: 52px;
    gap: 5px;
  }
}
@media (max-width: 440px) {
  .task-row {
    display: grid;
    grid-template-columns: 1fr auto;
    gap: 5px 8px;
  }
  .identity {
    grid-column: 1/-1;
    grid-row: 2;
  }
  .open-task {
    grid-row: 1;
    grid-column: 2;
  }
}
</style>
