<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  ElButton,
  ElDatePicker,
  ElDescriptions,
  ElDescriptionsItem,
  ElDrawer,
  ElInput,
  ElPagination,
  ElTable,
  ElTableColumn,
  ElTag,
} from 'element-plus'
import { useRoute, useRouter } from 'vue-router'
import { getAccessLogs } from '@/api/console'
import type { AccessLogEntry, AccessLogPage } from '@/api/types'
import ErrorState from '@/components/common/ErrorState.vue'
import { formatMicrounits } from '@/utils/sse'

defineOptions({ name: 'LogsView' })

const route = useRoute()
const router = useRouter()

const traceId = ref('')
const routeId = ref('')
const status = ref('')
const timeRange = ref<[Date, Date] | null>(null)
const page = ref(1)
const size = ref(20)

const loading = ref(false)
const error = ref('')
const result = ref<AccessLogPage | null>(null)
const selected = ref<AccessLogEntry | null>(null)
const drawerOpen = computed({
  get: () => selected.value !== null,
  set: (value: boolean) => {
    if (!value) selected.value = null
  },
})

function statusTagType(value: string) {
  if (value === '429') return 'warning'
  if (value.startsWith('2')) return 'success'
  if (value.startsWith('4') || value.startsWith('5')) return 'danger'
  return 'info'
}

function formatTime(value: string) {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
}

async function fetchLogs() {
  loading.value = true
  error.value = ''
  try {
    result.value = await getAccessLogs({
      traceId: traceId.value,
      routeId: routeId.value,
      status: status.value,
      from: timeRange.value?.[0]?.toISOString(),
      to: timeRange.value?.[1]?.toISOString(),
      page: page.value,
      size: size.value,
    })
  } catch (failure) {
    error.value = failure instanceof Error ? failure.message : '访问日志查询失败'
  } finally {
    loading.value = false
  }
}

function search() {
  page.value = 1
  const query: Record<string, string> = {}
  if (traceId.value.trim()) query.traceId = traceId.value.trim()
  if (routeId.value.trim()) query.routeId = routeId.value.trim()
  if (status.value.trim()) query.status = status.value.trim()
  void router.replace({ path: '/logs', query })
  void fetchLogs()
}

function reset() {
  traceId.value = ''
  routeId.value = ''
  status.value = ''
  timeRange.value = null
  page.value = 1
  void router.replace({ path: '/logs' })
  void fetchLogs()
}

function onPageChange(next: number) {
  page.value = next
  void fetchLogs()
}

function onSizeChange(next: number) {
  size.value = next
  page.value = 1
  void fetchLogs()
}

function applyRouteQuery() {
  const qTrace = typeof route.query.traceId === 'string' ? route.query.traceId : ''
  const qRoute = typeof route.query.routeId === 'string' ? route.query.routeId : ''
  const qStatus = typeof route.query.status === 'string' ? route.query.status : ''
  traceId.value = qTrace
  routeId.value = qRoute
  status.value = qStatus
  page.value = 1
}

watch(
  () => route.query,
  () => {
    const incomingTrace = typeof route.query.traceId === 'string' ? route.query.traceId : ''
    if (incomingTrace !== traceId.value) {
      applyRouteQuery()
      void fetchLogs()
    }
  },
)

onMounted(() => {
  applyRouteQuery()
  void fetchLogs()
})
</script>

<template>
  <div class="logs-view">
    <section class="panel filter-panel">
      <div class="filters">
        <ElInput
          v-model="traceId"
          class="filter-input"
          placeholder="traceId 精确匹配"
          clearable
          @keyup.enter="search"
        />
        <ElInput
          v-model="routeId"
          class="filter-input"
          placeholder="routeId 精确匹配"
          clearable
          @keyup.enter="search"
        />
        <ElInput
          v-model="status"
          class="filter-status"
          placeholder="状态码（如 200 / 429）"
          clearable
          @keyup.enter="search"
        />
        <ElDatePicker
          v-model="timeRange"
          class="filter-date"
          type="datetimerange"
          range-separator="至"
          start-placeholder="开始时间"
          end-placeholder="结束时间"
        />
        <div class="filter-actions">
          <ElButton type="primary" :loading="loading" @click="search">查询</ElButton>
          <ElButton @click="reset">重置</ElButton>
        </div>
      </div>
      <p v-if="result" class="meta-bar">
        内存环形缓冲：容量 <b>{{ result.capacity }}</b> 条 · 保留
        <b>{{ Math.round(result.retentionSeconds / 60) }}</b> 分钟 · 命中
        <b>{{ result.total }}</b> 条（已脱敏，不含原始 owner / IP / Key）
      </p>
    </section>

    <ErrorState v-if="error" :message="error" @retry="fetchLogs" />

    <section v-else class="panel">
      <div class="table-wrap">
        <ElTable
          v-loading="loading"
          :data="result?.items ?? []"
          row-key="traceId"
          empty-text="暂无匹配日志"
          class="logs-table"
        >
          <ElTableColumn label="时间" width="180">
            <template #default="{ row }">{{ formatTime(row.timestamp) }}</template>
          </ElTableColumn>
          <ElTableColumn label="traceId" min-width="200">
            <template #default="{ row }">
              <ElButton link type="primary" @click="selected = row as AccessLogEntry">
                <code>{{ row.traceId }}</code>
              </ElButton>
            </template>
          </ElTableColumn>
          <ElTableColumn prop="method" label="方法" width="76" />
          <ElTableColumn prop="path" label="路径" min-width="180" show-overflow-tooltip />
          <ElTableColumn prop="routeId" label="路由" width="130" />
          <ElTableColumn label="状态" width="84">
            <template #default="{ row }">
              <ElTag :type="statusTagType(row.status)" size="small">{{ row.status }}</ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn label="耗时" width="90">
            <template #default="{ row }">{{ row.durationMs }} ms</template>
          </ElTableColumn>
          <ElTableColumn prop="rateLimitOutcome" label="限流" width="100" />
          <ElTableColumn prop="outcome" label="结果" width="110" />
          <ElTableColumn label="操作" width="76" fixed="right">
            <template #default="{ row }">
              <ElButton link type="primary" @click="selected = row as AccessLogEntry"
                >详情</ElButton
              >
            </template>
          </ElTableColumn>
        </ElTable>
      </div>

      <div v-if="result && result.total > 0" class="pager">
        <ElPagination
          background
          layout="total, sizes, prev, pager, next"
          :current-page="result.page"
          :page-size="result.size"
          :page-sizes="[10, 20, 50, 100]"
          :total="result.total"
          @current-change="onPageChange"
          @size-change="onSizeChange"
        />
      </div>
    </section>

    <ElDrawer v-model="drawerOpen" title="访问日志详情" size="520px">
      <template v-if="selected">
        <ElDescriptions :column="1" border size="small">
          <ElDescriptionsItem label="时间">{{ formatTime(selected.timestamp) }}</ElDescriptionsItem>
          <ElDescriptionsItem label="traceId">
            <code>{{ selected.traceId }}</code>
          </ElDescriptionsItem>
          <ElDescriptionsItem label="配置版本">{{ selected.configVersion }}</ElDescriptionsItem>
          <ElDescriptionsItem label="请求">
            {{ selected.method }} {{ selected.path }}
          </ElDescriptionsItem>
          <ElDescriptionsItem label="路由 ID">{{ selected.routeId }}</ElDescriptionsItem>
          <ElDescriptionsItem label="状态 / 耗时">
            <ElTag :type="statusTagType(selected.status)" size="small">{{ selected.status }}</ElTag>
            · {{ selected.durationMs }} ms
          </ElDescriptionsItem>
          <ElDescriptionsItem label="结果">{{ selected.outcome }}</ElDescriptionsItem>
          <ElDescriptionsItem label="错误码">{{ selected.errorCode }}</ElDescriptionsItem>
          <ElDescriptionsItem label="鉴权失败原因">{{ selected.authFailure }}</ElDescriptionsItem>
          <ElDescriptionsItem label="Key 脱敏标识">
            <code>{{ selected.keyRef }}</code>
          </ElDescriptionsItem>
          <ElDescriptionsItem label="上游服务">{{ selected.upstreamService }}</ElDescriptionsItem>
          <ElDescriptionsItem label="上游实例">{{ selected.upstreamInstance }}</ElDescriptionsItem>
          <ElDescriptionsItem label="尝试次数">{{ selected.upstreamAttempts }}</ElDescriptionsItem>
          <ElDescriptionsItem label="熔断">
            {{ selected.circuitState }} / {{ selected.circuitOutcome }}
          </ElDescriptionsItem>
          <ElDescriptionsItem label="限流">
            {{ selected.rateLimitOutcome }} · 维度 {{ selected.rateLimitDimension }} · 剩余
            {{ selected.rateLimitRemaining }}
          </ElDescriptionsItem>
          <ElDescriptionsItem label="灰度">
            {{ selected.grayCohort }} · 版本 {{ selected.grayVersion }} · 回退
            {{ selected.grayFallback ? '是' : '否' }}
          </ElDescriptionsItem>
        </ElDescriptions>

        <template v-if="selected.llm">
          <h3 class="drawer-section">LLM 结算摘要</h3>
          <ElDescriptions :column="1" border size="small">
            <ElDescriptionsItem label="模型 / 部署">
              {{ selected.llm.model }} / {{ selected.llm.deployment }}
            </ElDescriptionsItem>
            <ElDescriptionsItem label="流式 / 流结果">
              {{ selected.llm.stream ? '是' : '否' }} / {{ selected.llm.streamResult }}
            </ElDescriptionsItem>
            <ElDescriptionsItem label="Token 用量">
              Prompt {{ selected.llm.promptTokens }} · Completion
              {{ selected.llm.completionTokens }} · Total {{ selected.llm.totalTokens }}
            </ElDescriptionsItem>
            <ElDescriptionsItem label="成本">
              {{ formatMicrounits(selected.llm.costMicrounits) }} (microunits:
              {{ selected.llm.costMicrounits }})
            </ElDescriptionsItem>
            <ElDescriptionsItem label="配额结算">{{ selected.llm.quotaResult }}</ElDescriptionsItem>
            <ElDescriptionsItem label="故障转移">
              {{ selected.llm.failover ? '是' : '否' }}
            </ElDescriptionsItem>
            <ElDescriptionsItem label="上游状态类别">
              {{ selected.llm.providerStatus }}
            </ElDescriptionsItem>
          </ElDescriptions>
        </template>
      </template>
    </ElDrawer>
  </div>
</template>

<style scoped>
.logs-view {
  display: grid;
  gap: 16px;
}
.filter-panel {
  padding: 16px 18px;
}
.filters {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
}
.filter-input {
  flex: 1 1 170px;
  min-width: 160px;
}
.filter-status {
  flex: 0 1 190px;
  min-width: 185px;
}
.filter-date {
  flex: 1.4 1 320px;
  max-width: 380px;
}
.filter-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-left: auto;
}
.meta-bar {
  margin: 12px 0 0;
  padding-top: 10px;
  border-top: 1px solid var(--line);
  font-size: 12.5px;
  color: var(--muted);
}
.meta-bar b {
  color: var(--ink);
  font-weight: 600;
}
.table-wrap {
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  overflow: hidden;
}
.logs-table {
  width: 100%;
}
.pager {
  margin-top: 14px;
  display: flex;
  justify-content: flex-end;
}
.drawer-section {
  margin: 18px 0 10px;
  font-size: 13px;
  color: var(--muted);
}
</style>
