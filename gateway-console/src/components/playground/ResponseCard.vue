<script setup lang="ts">
import { computed } from 'vue'
import { ElButton, ElTable, ElTableColumn, ElTag } from 'element-plus'
import { useRouter } from 'vue-router'
import type { GatewayCallResult } from '@/api/playground'
import { formatResponseBody } from '@/utils/playground'

const props = defineProps<{ result: GatewayCallResult }>()
const router = useRouter()

const tagType = computed(() => {
  if (props.result.status === 0) return 'danger'
  if (props.result.status === 429) return 'warning'
  if (props.result.status >= 200 && props.result.status < 300) return 'success'
  if (props.result.status >= 400) return 'danger'
  return 'info'
})

const headerRows = computed(() =>
  Object.entries(props.result.headers).map(([key, value]) => ({ key, value })),
)

const formattedBody = computed(() => formatResponseBody(props.result.body))

function openLogs() {
  if (!props.result.traceId) return
  void router.push({ path: '/logs', query: { traceId: props.result.traceId } })
}
</script>

<template>
  <section class="response panel" aria-label="响应结果">
    <div class="summary">
      <ElTag :type="tagType" size="small">
        {{ result.status === 0 ? result.statusText : `${result.status} ${result.statusText}` }}
      </ElTag>
      <span class="meta"
        >耗时 <b>{{ result.elapsedMs }} ms</b></span
      >
      <span class="meta trace">
        traceId
        <code>{{ result.traceId || '—' }}</code>
      </span>
      <ElButton v-if="result.traceId" link type="primary" class="logs-link" @click="openLogs"
        >查日志</ElButton
      >
    </div>

    <p v-if="result.error" class="error-text" role="alert">{{ result.error }}</p>

    <div v-if="headerRows.length" class="block">
      <h3>响应头</h3>
      <div class="table-wrap">
        <ElTable :data="headerRows" size="small" class="headers">
          <ElTableColumn prop="key" label="Header" width="220" />
          <ElTableColumn prop="value" label="值" />
        </ElTable>
      </div>
    </div>

    <div class="block">
      <h3>响应体</h3>
      <pre class="body"><code>{{ formattedBody || '（空响应体）' }}</code></pre>
    </div>
  </section>
</template>

<style scoped>
.summary {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 16px;
}
.meta {
  color: var(--muted);
  font-size: 12.5px;
}
.meta b,
.meta code {
  color: var(--ink);
}
.trace code {
  font-family: var(--font-mono);
}
.logs-link {
  margin-left: auto;
}
.error-text {
  margin: 10px 0 0;
  color: var(--danger);
  font-size: 13px;
}
.block {
  margin-top: 14px;
}
.block h3 {
  margin: 0 0 8px;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--muted);
}
.table-wrap {
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  overflow: hidden;
}
.headers {
  max-height: 220px;
  overflow: auto;
}
.body {
  margin: 0;
  padding: 12px 14px;
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--line);
  font-family: var(--font-mono);
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--ink-secondary);
  max-height: 360px;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
</style>
