<script setup lang="ts">
import type { Metrics } from '@/api/types'
import { formatCost, formatNumber } from '@/utils/format'
defineProps<{ llm: NonNullable<Metrics['llm']> }>()
</script>

<template>
  <section class="panel">
    <h2>LLM 用量</h2>
    <dl class="stats">
      <div>
        <dt>请求数</dt>
        <dd>{{ formatNumber(llm.requests) }}</dd>
      </div>
      <div>
        <dt>Token 总数</dt>
        <dd>{{ formatNumber(llm.totalTokens) }}</dd>
      </div>
      <div>
        <dt>已计量成本</dt>
        <dd>{{ formatCost(llm.costMicrounits) }}</dd>
      </div>
      <div>
        <dt>当前活跃流</dt>
        <dd>{{ formatNumber(llm.activeStreams) }}</dd>
      </div>
    </dl>
  </section>
</template>
