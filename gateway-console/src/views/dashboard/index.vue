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
  <div class="dashboard-bar">
    <label class="row">
      路由
      <select
        aria-label="指标路由"
        :value="metrics.routeId"
        @change="metrics.selectRoute(($event.target as HTMLSelectElement).value)"
      >
        <option value="">全部路由</option>
        <option v-for="id in metrics.data?.routeIds" :key="id" :value="id">{{ id }}</option>
        <option v-if="metrics.routeId && !metrics.data" :value="metrics.routeId">
          {{ metrics.routeId }}
        </option>
      </select>
    </label>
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
          <strong>{{ formatNumber(metrics.data.qps.at(-1)?.qps ?? 0) }}</strong>
          <span class="traffic-unit">最新 QPS</span>
          <span class="traffic-total"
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
    <LlmSummary v-if="metrics.data.llm" :llm="metrics.data.llm" />
  </template>
  <p v-else class="muted" role="status">正在读取网关指标…</p>
</template>

<style scoped>
.dashboard-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: -6px;
}
select {
  max-width: min(60vw, 320px);
}
.grid {
  display: grid;
  grid-template-columns: minmax(0, 1.55fr) minmax(340px, 1fr);
  gap: 16px;
}
.traffic {
  display: flex;
  align-items: baseline;
  gap: 8px;
  color: var(--muted);
  margin-top: 10px;
}
.traffic strong {
  font-size: 26px;
  font-weight: 650;
  letter-spacing: -0.03em;
  color: var(--ink);
  line-height: 1.2;
}
.traffic-unit {
  font-size: 12.5px;
}
.traffic-total {
  margin-left: auto;
  font-size: 12.5px;
}
.traffic-total b {
  color: var(--ink);
  font-weight: 600;
}
.no-requests {
  text-align: center;
  padding: 48px 20px;
}
.no-requests h2 {
  font-size: 15px;
}
.no-requests p {
  color: var(--muted);
  font-size: 13px;
  margin: 6px 0 0;
}
@media (max-width: 1080px) {
  .grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
