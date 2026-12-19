<script setup lang="ts">
import { defineAsyncComponent } from 'vue'
import { useMetricsStore } from '@/stores/metrics'
import { useHealthStore } from '@/stores/health'
import { usePolling } from '@/stores/refresh'
import { formatNumber } from '@/utils/format'
import ErrorState from '@/components/common/ErrorState.vue'
import DependencyStatus from '@/components/dashboard/DependencyStatus.vue'
import StatusDistribution from '@/components/dashboard/StatusDistribution.vue'
import LlmSummary from '@/components/dashboard/LlmSummary.vue'

defineOptions({ name: 'DashboardView' })
const QpsChart = defineAsyncComponent(() => import('@/components/dashboard/QpsChart.vue'))
const health = useHealthStore()
const metrics = useMetricsStore()
usePolling(metrics)
const windows = { '5m': '5 分钟', '15m': '15 分钟', '1h': '1 小时' } as const
</script>

<template>
  <div class="toolbar" role="group" aria-label="指标窗口">
    <button
      v-for="(name, key) in windows"
      :key="key"
      type="button"
      :aria-pressed="metrics.window === key"
      @click="metrics.select(key)"
    >
      {{ name }}
    </button>
  </div>
  <DependencyStatus
    v-if="health.details?.components?.length"
    :dependencies="health.details.components"
  />
  <ErrorState v-if="metrics.error" :message="metrics.error" @retry="metrics.load()" />
  <template v-else-if="metrics.data">
    <div v-if="metrics.data.requestCount" class="grid">
      <section class="panel">
        <div class="row">
          <h2>QPS 趋势</h2>
          <span class="muted">{{ metrics.data.bucketSeconds }} 秒 / 桶</span>
        </div>
        <div class="traffic">
          <strong>{{ formatNumber(metrics.data.qps.at(-1)?.qps ?? 0) }}</strong> 最新 QPS
          <span
            >窗口请求数 <b>{{ formatNumber(metrics.data.requestCount) }}</b></span
          >
        </div>
        <QpsChart :points="metrics.data.qps" />
      </section>
      <StatusDistribution :metrics="metrics.data" />
    </div>
    <section v-else class="panel no-requests">
      <h2>窗口内暂无请求</h2>
      <p>网关收到业务请求后，下一次采样会更新趋势和状态码分布。</p>
    </section>
    <div class="grid">
      <section class="panel">
        <h2>请求延迟 <small>ms</small></h2>
        <dl class="stats">
          <div v-for="(value, key) in metrics.data.latencyMs" :key="key">
            <dt>{{ key.toUpperCase() }}</dt>
            <dd>{{ metrics.data.requestCount ? formatNumber(value) : '—' }}</dd>
          </div>
        </dl>
      </section>
      <section class="panel">
        <h2>治理事件</h2>
        <dl class="stats">
          <div>
            <dt>限流拒绝</dt>
            <dd>{{ formatNumber(metrics.data.rateLimitRejected) }}</dd>
          </div>
          <div>
            <dt>熔断打开</dt>
            <dd>{{ formatNumber(metrics.data.circuitOpened) }}</dd>
          </div>
        </dl>
      </section>
    </div>
    <LlmSummary :llm="metrics.data.llm" />
  </template>
  <p v-else role="status">正在读取网关指标…</p>
</template>

<style scoped>
.grid {
  display: grid;
  grid-template-columns: minmax(0, 1.6fr) minmax(368px, 1fr);
  gap: 16px;
}
.traffic {
  display: flex;
  align-items: baseline;
  gap: 8px;
  color: var(--muted);
  margin-top: 6px;
}
.traffic strong {
  font-size: 30px;
  color: var(--teal);
  line-height: 1.3;
}
.traffic span {
  margin-left: auto;
}
.no-requests {
  text-align: center;
  padding: 62px 20px;
}
.no-requests p {
  color: var(--muted);
  margin-bottom: 0;
}
@media (max-width: 1100px) {
  .grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
