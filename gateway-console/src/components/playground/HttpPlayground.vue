<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import {
  ElButton,
  ElInput,
  ElInputNumber,
  ElOption,
  ElProgress,
  ElSelect,
  ElTag,
} from 'element-plus'
import type { RouteSummary } from '@/api/types'
import { sendGatewayRequest, type GatewayCallResult } from '@/api/playground'
import ResponseCard from './ResponseCard.vue'
import {
  MAX_BURST_CONCURRENCY,
  MAX_BURST_COUNT,
  MAX_BURST_INTERVAL_MS,
  parseHeaders,
  runBurst,
  summarizeBurst,
  validatePath,
  type BurstSample,
  type HeaderRow,
} from '@/utils/playground'

const props = defineProps<{ routes: RouteSummary[]; apiKey: string }>()

const httpRoutes = computed(() =>
  props.routes.filter((r) => r.targetKind === 'STATIC' || r.targetKind === 'SERVICE'),
)

const selectedRouteId = ref('')
const method = ref('GET')
const path = ref('/api/demo/echo')
const headers = ref<HeaderRow[]>([{ key: 'Content-Type', value: 'application/json' }])
const body = ref('')
const validationError = ref('')
const sending = ref(false)
const singleResult = ref<GatewayCallResult | null>(null)

const burstCount = ref(20)
const burstConcurrency = ref(4)
const burstIntervalMs = ref(0)
const burstRunning = ref(false)
const burstDone = ref(0)
const burstTotal = ref(0)
const burstSamples = ref<BurstSample[]>([])

let activeController: AbortController | null = null

const burstSummary = computed(() => summarizeBurst(burstSamples.value))
const progressPercent = computed(() =>
  burstTotal.value > 0 ? Math.round((burstDone.value / burstTotal.value) * 100) : 0,
)
const ratioSegments = computed(() => {
  const s = burstSummary.value
  if (s.total === 0) return []
  return [
    { label: '2xx', count: s.succeeded, pct: (s.succeeded / s.total) * 100, color: '#16a34a' },
    { label: '429', count: s.rateLimited, pct: (s.rateLimited / s.total) * 100, color: '#d97706' },
    {
      label: '其他错误',
      count: s.clientErrors + s.serverErrors + s.networkErrors,
      pct: ((s.clientErrors + s.serverErrors + s.networkErrors) / s.total) * 100,
      color: '#dc2626',
    },
  ].filter((item) => item.count > 0)
})

function pickRoute(routeId: string) {
  selectedRouteId.value = routeId
  const route = httpRoutes.value.find((r) => r.routeId === routeId)
  if (route && !path.value.trim()) {
    path.value = '/'
  }
}

function addHeader() {
  headers.value.push({ key: '', value: '' })
}

function removeHeader(index: number) {
  headers.value.splice(index, 1)
}

function prepareRequest() {
  const pathErr = validatePath(path.value)
  if (pathErr) {
    validationError.value = pathErr
    return null
  }
  let parsedHeaders: Record<string, string>
  try {
    parsedHeaders = parseHeaders(headers.value)
  } catch (failure) {
    validationError.value = failure instanceof Error ? failure.message : 'Header 格式无效'
    return null
  }
  validationError.value = ''
  return {
    method: method.value,
    path: path.value.trim(),
    headers: parsedHeaders,
    body: ['GET', 'HEAD'].includes(method.value) ? undefined : body.value,
    apiKey: props.apiKey,
  }
}

async function sendOnce() {
  const req = prepareRequest()
  if (!req) return
  activeController?.abort()
  const controller = new AbortController()
  activeController = controller
  sending.value = true
  try {
    singleResult.value = await sendGatewayRequest(req, controller.signal)
  } finally {
    if (activeController === controller) activeController = null
    sending.value = false
  }
}

async function startBurst() {
  const req = prepareRequest()
  if (!req) return
  activeController?.abort()
  const controller = new AbortController()
  activeController = controller
  burstRunning.value = true
  burstSamples.value = []
  burstDone.value = 0
  burstTotal.value = burstCount.value
  try {
    const collected = await runBurst(
      {
        count: burstCount.value,
        concurrency: burstConcurrency.value,
        intervalMs: burstIntervalMs.value,
      },
      async (index, signal) => {
        const res = await sendGatewayRequest(req, signal)
        return { index, status: res.status, elapsedMs: res.elapsedMs, traceId: res.traceId }
      },
      (done, total, sample) => {
        burstDone.value = done
        burstTotal.value = total
        burstSamples.value = [...burstSamples.value, sample]
      },
      controller.signal,
    )
    burstSamples.value = collected
  } finally {
    if (activeController === controller) activeController = null
    burstRunning.value = false
  }
}

function stopActive() {
  activeController?.abort()
}

onBeforeUnmount(stopActive)
</script>

<template>
  <div class="http-playground">
    <section class="panel">
      <div class="form-grid">
        <label class="field">
          <span>路由（来自配置快照）</span>
          <ElSelect
            :model-value="selectedRouteId"
            placeholder="选择 HTTP 路由（可选）"
            clearable
            @update:model-value="pickRoute"
          >
            <ElOption
              v-for="route in httpRoutes"
              :key="route.routeId"
              :label="`${route.routeId} (${route.targetKind}${route.serviceName ? ' · ' + route.serviceName : ''})`"
              :value="route.routeId"
            />
          </ElSelect>
        </label>

        <div class="request-line">
          <ElSelect v-model="method" class="method-select" aria-label="HTTP 方法">
            <ElOption v-for="m in ['GET', 'POST', 'PUT', 'PATCH', 'DELETE']" :key="m" :value="m" />
          </ElSelect>
          <ElInput v-model="path" placeholder="/api/demo/echo" aria-label="请求路径" />
          <ElButton type="primary" :loading="sending" :disabled="burstRunning" @click="sendOnce">
            发送
          </ElButton>
          <ElButton v-if="sending" @click="stopActive">取消</ElButton>
        </div>

        <p v-if="validationError" class="error-text" role="alert">{{ validationError }}</p>

        <div class="headers-editor">
          <div class="row">
            <span class="field-label">请求头</span>
            <ElButton link type="primary" @click="addHeader">添加 Header</ElButton>
          </div>
          <div v-for="(row, index) in headers" :key="index" class="header-row">
            <ElInput v-model="row.key" placeholder="Header 名称" />
            <ElInput v-model="row.value" placeholder="Header 值" />
            <ElButton link type="danger" @click="removeHeader(index)">移除</ElButton>
          </div>
        </div>

        <label v-if="!['GET', 'HEAD'].includes(method)" class="field">
          <span>请求体</span>
          <ElInput
            v-model="body"
            type="textarea"
            :rows="5"
            placeholder='{"message":"hello"}'
            class="mono"
          />
        </label>
      </div>
    </section>

    <ResponseCard v-if="singleResult" :result="singleResult" />

    <section class="panel burst">
      <div class="row">
        <h2>连发限流演示</h2>
        <span class="muted">上限 ≤ {{ MAX_BURST_COUNT }} 次 · 并发 ≤ {{ MAX_BURST_CONCURRENCY }}</span>
      </div>
      <div class="burst-controls">
        <label class="burst-field">
          <span>总次数</span>
          <ElInputNumber v-model="burstCount" :min="1" :max="MAX_BURST_COUNT" />
        </label>
        <label class="burst-field">
          <span>并发</span>
          <ElInputNumber v-model="burstConcurrency" :min="1" :max="MAX_BURST_CONCURRENCY" />
        </label>
        <label class="burst-field">
          <span>间隔 (ms)</span>
          <ElInputNumber
            v-model="burstIntervalMs"
            :min="0"
            :max="MAX_BURST_INTERVAL_MS"
            :step="50"
          />
        </label>
        <div class="burst-actions">
          <ElButton
            type="primary"
            :loading="burstRunning"
            :disabled="sending"
            @click="startBurst"
          >
            开始连发
          </ElButton>
          <ElButton v-if="burstRunning" @click="stopActive">停止</ElButton>
        </div>
      </div>

      <ElProgress
        v-if="burstRunning || burstDone > 0"
        :percentage="progressPercent"
        :status="burstSummary.rateLimited > 0 ? 'warning' : undefined"
        class="progress"
      />

      <div v-if="burstSummary.total > 0" class="stats">
        <div class="stat-cards">
          <div>
            <span>已完成</span><b>{{ burstSummary.total }}</b>
          </div>
          <div>
            <span>2xx 成功</span><b class="ok">{{ burstSummary.succeeded }}</b>
          </div>
          <div>
            <span>429 限流</span><b class="warn">{{ burstSummary.rateLimited }}</b>
          </div>
          <div>
            <span>429 占比</span><b class="warn">{{ burstSummary.rateLimitedRatio }}%</b>
          </div>
          <div>
            <span>平均耗时</span><b>{{ burstSummary.avgLatencyMs }} ms</b>
          </div>
          <div>
            <span>P95 耗时</span><b>{{ burstSummary.p95LatencyMs }} ms</b>
          </div>
        </div>

        <div class="ratio-bar" role="img" :aria-label="`429 占比 ${burstSummary.rateLimitedRatio}%`">
          <div
            v-for="seg in ratioSegments"
            :key="seg.label"
            :style="{ width: seg.pct + '%', background: seg.color }"
            :title="`${seg.label}: ${seg.count} (${seg.pct.toFixed(1)}%)`"
          ></div>
        </div>
        <div class="status-tags">
          <ElTag v-for="(count, code) in burstSummary.statusCounts" :key="code" size="small" type="info">
            {{ code }}: {{ count }}
          </ElTag>
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.http-playground {
  display: grid;
  gap: 16px;
}
.form-grid {
  display: grid;
  gap: 14px;
}
.field {
  display: grid;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-secondary);
}
.field-label {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-secondary);
}
.request-line {
  display: grid;
  grid-template-columns: 112px minmax(0, 1fr) auto auto;
  gap: 8px;
  align-items: center;
}
.method-select {
  width: 112px;
}
.headers-editor {
  display: grid;
  gap: 8px;
}
.header-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) auto;
  gap: 8px;
  align-items: center;
}
.error-text {
  margin: 0;
  color: var(--danger);
  font-size: 13px;
}
.mono :deep(textarea) {
  font-family: var(--font-mono);
  font-size: 12.5px;
}
.burst-controls {
  margin-top: 14px;
  display: flex;
  flex-wrap: wrap;
  gap: 12px 16px;
  align-items: flex-end;
}
.burst-field {
  display: grid;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-secondary);
}
.burst-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}
.progress {
  margin-top: 14px;
}
.stats {
  margin-top: 16px;
  display: grid;
  gap: 12px;
}
.stat-cards {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(120px, 1fr));
  gap: 10px;
}
.stat-cards > div {
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--line);
  display: grid;
  gap: 4px;
}
.stat-cards span {
  font-size: 12px;
  color: var(--muted);
}
.stat-cards b {
  font-size: 18px;
  font-weight: 600;
  color: var(--ink);
}
.ok {
  color: var(--ok);
}
.warn {
  color: var(--warn);
}
.ratio-bar {
  height: 10px;
  border-radius: 999px;
  overflow: hidden;
  display: flex;
  background: var(--surface-active);
}
.status-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
</style>
