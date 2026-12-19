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
    grid: { top: 14, right: 16, bottom: 26, left: 44 },
    tooltip: {
      trigger: 'axis',
      backgroundColor: '#18181b',
      borderColor: '#18181b',
      textStyle: { color: '#ffffff', fontSize: 12 },
      valueFormatter: formatNumber,
    },
    xAxis: {
      type: 'category',
      data: props.points.map(({ timestamp }) =>
        new Date(timestamp).toLocaleTimeString('zh-CN', { hour12: false }),
      ),
      boundaryGap: false,
      axisTick: { show: false },
      axisLine: { lineStyle: { color: '#e5e7eb' } },
      axisLabel: { color: '#6b7280', fontSize: 11, hideOverlap: true },
    },
    yAxis: {
      type: 'value',
      min: 0,
      splitNumber: 4,
      axisLabel: { color: '#6b7280', fontSize: 11 },
      splitLine: { lineStyle: { type: 'dashed', color: '#eceff3' } },
    },
    series: [
      {
        type: 'line',
        name: 'QPS',
        color: '#18181b',
        smooth: 0.15,
        lineStyle: { width: 2 },
        areaStyle: {
          color: {
            type: 'linear',
            x: 0,
            y: 0,
            x2: 0,
            y2: 1,
            colorStops: [
              { offset: 0, color: 'rgba(24, 24, 27, 0.10)' },
              { offset: 1, color: 'rgba(24, 24, 27, 0.00)' },
            ],
          },
        },
        showSymbol: props.points.length < 12,
        symbolSize: 5,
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
  height: 212px;
  margin: 8px -4px 0;
}
</style>
