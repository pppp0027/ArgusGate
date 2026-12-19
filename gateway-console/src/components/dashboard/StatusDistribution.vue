<script setup lang="ts">
import { computed } from 'vue'
import type { Metrics } from '@/api/types'
import { formatNumber } from '@/utils/format'

const props = defineProps<{ metrics: Metrics }>()
const colors: Record<string, string[]> = {
  '2': ['#16a34a', '#22c55e', '#15803d'],
  '3': ['#2563eb', '#3b82f6', '#1d4ed8'],
  '4': ['#d97706', '#f59e0b', '#b45309'],
  '5': ['#dc2626', '#ef4444', '#b91c1c'],
}
const entries = computed(() => {
  let start = 0
  const used: Record<string, number> = {}
  return Object.entries(props.metrics.statusDistribution).map(([code, count]) => {
    const group = code.charAt(0)
    const palette = colors[group] ?? ['#9ca3af']
    const index = used[group] ?? 0
    const color = palette[index % palette.length]
    used[group] = index + 1
    const percent = (count / props.metrics.requestCount) * 100
    const slice = color + ' ' + start + '% ' + (start + percent) + '%'
    start += percent
    return { code, count, color, percent, slice }
  })
})
const ring = computed(() => 'conic-gradient(' + entries.value.map((e) => e.slice).join(',') + ')')
const outcomes: Record<string, string> = {
  success: '成功',
  failure: '失败',
  cancelled: '取消',
  shutdown_cancelled: '关停取消',
  client_disconnected: '客户端断开',
}
</script>

<template>
  <section class="panel status-panel">
    <h2>状态码分布</h2>
    <div class="distribution">
      <div class="ring" :style="{ background: ring }" aria-hidden="true"></div>
      <div class="legend">
        <div v-for="entry in entries" :key="entry.code" class="legend-row">
          <span class="legend-code"
            ><i :style="{ background: entry.color }"></i
            >{{ entry.code === '-' ? '取消' : entry.code }}</span
          >
          <b>{{ formatNumber(entry.count) }}</b>
          <span class="legend-pct">{{ formatNumber(entry.percent) }}%</span>
        </div>
      </div>
    </div>
    <div class="outcomes">
      <span v-for="(count, key) in metrics.outcomeDistribution" :key="key">
        {{ outcomes[key] ?? key }} <b>{{ formatNumber(count) }}</b>
      </span>
    </div>
  </section>
</template>

<style scoped>
.status-panel {
  display: flex;
  flex-direction: column;
}
.distribution {
  display: flex;
  align-items: center;
  gap: 20px;
  min-height: 176px;
  margin-top: 8px;
}
.ring {
  width: 124px;
  height: 124px;
  flex-shrink: 0;
  border-radius: 50%;
  display: grid;
  place-items: center;
}
.ring::before {
  content: '';
  width: 72%;
  aspect-ratio: 1;
  border-radius: 50%;
  background: var(--surface);
}
.legend {
  flex: 1;
  min-width: 0;
  max-height: 172px;
  overflow: auto;
}
.legend-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 5px 0;
  font-size: 13px;
}
.legend-code {
  display: inline-flex;
  align-items: center;
  color: var(--ink-secondary);
}
.legend-row b {
  margin-left: auto;
  font-weight: 600;
  color: var(--ink);
}
.legend-pct {
  color: var(--muted);
  min-width: 52px;
  text-align: right;
  font-size: 12.5px;
}
i {
  display: inline-block;
  margin-right: 8px;
  width: 8px;
  height: 8px;
  border-radius: 2px;
  flex-shrink: 0;
}
.outcomes {
  margin-top: auto;
  border-top: 1px solid var(--line);
  padding-top: 12px;
  display: flex;
  gap: 8px 18px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--muted);
}
.outcomes b {
  color: var(--ink);
  font-weight: 600;
}
</style>
