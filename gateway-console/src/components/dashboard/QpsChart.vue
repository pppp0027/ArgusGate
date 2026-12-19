<script setup lang="ts">
import { onBeforeUnmount, onMounted, useTemplateRef, watch } from 'vue'
import { init, use, type ECharts } from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { Metrics } from '@/api/types'
import { formatNumber } from '@/utils/format'

use([LineChart, GridComponent, TooltipComponent, CanvasRenderer])
const props = defineProps<{ points: Metrics['qps'] }>()
const container = useTemplateRef('container')
let chart: ECharts | undefined
let observer: globalThis.ResizeObserver | undefined

function draw() {
  chart?.setOption({
    animation: false,
    grid: { top: 16, right: 24, bottom: 30, left: 48 },
    tooltip: { trigger: 'axis', valueFormatter: formatNumber },
    xAxis: {
      type: 'category',
      data: props.points.map(({ timestamp }) =>
        new Date(timestamp).toLocaleTimeString('zh-CN', { hour12: false }),
      ),
      boundaryGap: false,
      axisTick: { show: false },
      axisLine: { lineStyle: { color: '#dce5eb' } },
      axisLabel: { color: '#576c7e', hideOverlap: true },
    },
    yAxis: {
      type: 'value',
      min: 0,
      splitNumber: 4,
      splitLine: { lineStyle: { type: 'dashed', color: '#dce5eb' } },
    },
    series: [
      {
        type: 'line',
        name: 'QPS',
        color: '#087f75',
        lineStyle: { width: 2.5 },
        areaStyle: { color: '#def5ef' },
        showSymbol: props.points.length < 12,
        data: props.points.map(({ qps }) => qps),
      },
    ],
  })
}

onMounted(() => {
  chart = init(container.value!)
  observer = new globalThis.ResizeObserver(() => chart?.resize())
  observer.observe(container.value!)
  draw()
})
watch(() => props.points, draw)
onBeforeUnmount(() => {
  observer?.disconnect()
  chart?.dispose()
})
</script>

<template>
  <div ref="container" class="chart" role="img" aria-label="每秒请求数随时间变化的折线图"></div>
</template>

<style scoped>
.chart {
  height: 218px;
  margin: 8px -6px 0;
}
</style>
