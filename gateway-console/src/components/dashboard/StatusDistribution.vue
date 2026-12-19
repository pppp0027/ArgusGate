<script setup lang="ts">
import { computed } from 'vue'
import type { Metrics } from '@/api/types'
import { formatNumber } from '@/utils/format'

const props = defineProps<{ metrics: Metrics }>()
const colors: Record<string, string[]> = {
  '2': ['#118879', '#4daf96', '#216664'],
  '3': ['#5085d1', '#5659aa', '#7aa3d1'],
  '4': ['#ce7b16', '#e7ac45', '#b35a22'],
  '5': ['#cc4759', '#943756', '#e67778'],
}
const entries = computed(() => {
  let start = 0
  const used: Record<string, number> = {}
  return Object.entries(props.metrics.statusDistribution).map(([code, count]) => {
    const group = code.charAt(0)
    const palette = colors[group] ?? ['#8295a6']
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
  <section class="panel">
    <h2>状态码分布</h2>
    <div class="distribution">
      <div class="ring" :style="{ background: ring }" aria-hidden="true"></div>
      <div class="legend">
        <div v-for="entry in entries" :key="entry.code" class="legend-row">
          <span
            ><i :style="{ background: entry.color }"></i
            >{{ entry.code === '-' ? '取消' : entry.code }}</span
          >
          <b>{{ formatNumber(entry.count) }}</b>
          <span>{{ formatNumber(entry.percent) }}%</span>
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
.distribution {
  display: flex;
  align-items: center;
  gap: 20px;
  min-height: 175px;
}
.ring {
  width: 34%;
  max-width: 134px;
  aspect-ratio: 1;
  border-radius: 50%;
  display: grid;
  place-items: center;
}
.ring::before {
  content: '';
  width: 70%;
  aspect-ratio: 1;
  border-radius: 50%;
  background: white;
}
.legend {
  flex: 1;
  max-height: 180px;
  overflow: auto;
}
.legend-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 0;
  font-size: 13px;
}
.legend-row b {
  margin-left: auto;
}
.legend-row span:last-child {
  color: var(--muted);
  min-width: 56px;
  text-align: right;
}
i {
  display: inline-block;
  margin-right: 6px;
  width: 9px;
  height: 9px;
  border-radius: 2px;
}
.outcomes {
  border-top: 1px solid var(--line);
  padding-top: 12px;
  display: flex;
  gap: 8px 20px;
  flex-wrap: wrap;
  color: var(--muted);
}
</style>
