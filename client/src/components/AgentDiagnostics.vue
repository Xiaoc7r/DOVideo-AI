<template>
  <div v-if="traceStages.length" class="agent-meta-block">
    <span class="meta-label">{{ title }}</span>
    <div class="stage-list">
      <span v-for="stage in traceStages" :key="stage[0]">{{ stage[0] }} · {{ stage[1] }}</span>
    </div>
  </div>
  <div v-if="evaluation && Object.keys(evaluation).length" class="quality-row">
    <span>结构完整 {{ evaluation.structuredValid ? '通过' : '待完善' }}</span>
    <span
      >引文匹配
      {{ formatPercent(evaluation.citationMatchRate ?? evaluation.evidenceSupportRate) }}</span
    >
    <span
      >Critic
      {{
        evaluation.criticPassed
          ? '通过'
          : evaluation.criticStatus === 'PENDING'
            ? '待校验'
            : '未通过，请核验'
      }}</span
    >

    <span v-if="evaluation.supersededContext" role="status">媒体证据已更新，建议重新分析</span>
    <span v-if="evaluation.coverage"
      >语音 {{ branchLabel(evaluation.coverage.asr) }} · 画面
      {{ branchLabel(evaluation.coverage.ocr) }}</span
    >
    <span v-if="evaluation.factualItemCount">核对 {{ evaluation.factualItemCount }} 条事实</span>
    <span v-if="evaluation.semanticStatus" role="status">{{
      status[evaluation.semanticStatus] || '语义待核验'
    }}</span>
    <span v-if="evaluation.contradictedClaims">矛盾 {{ evaluation.contradictedClaims }} 条</span>
    <span v-if="evaluation.unverifiedClaims">待核验 {{ evaluation.unverifiedClaims }} 条</span>
    <span v-if="evaluation.missingClaims">缺少引文 {{ evaluation.missingClaims }} 条</span>
  </div>
</template>
<script setup>
defineProps({
  title: { type: String, default: '执行轨迹' },
  traceStages: { type: Array, required: true },
  evaluation: Object,
})
const branchLabel = (key) =>
  ({
    COMPLETE: '完成',
    NO_STREAM: '无对应流',
    RETRYABLE: '可重试',
    PARTIAL: '部分缺失',
    REJECTED: '服务拒绝',
  })[key] || '待确认'
const status = {
  MODEL_REVIEWED: '非逐字结论已由模型核对，建议复核',
  DIRECT_QUOTE: '事实条目均匹配原句，语义需复核',
  CONTRADICTED: '结论与引文有冲突',
  MISSING: '结论缺少引文',
  UNVERIFIED: '存在非逐字结论，请核验',
}
const formatPercent = (value) => `${Math.round((Number(value) || 0) * 100)}%`
</script>
