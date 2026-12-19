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
      <ElTag :type="tagType" effect="dark">
        {{ result.status === 0 ? result.statusText : `${result.status} ${result.statusText}` }}
      </ElTag>
      <span class="meta"
        >耗时 <b>{{ result.elapsedMs }} ms</b></span
      >
      <span class="meta trace">
        traceId
        <code>{{ result.traceId || '—' }}</code>
      </span>
      <ElButton v-if="result.traceId" link type="primary" @click="openLogs">查日志</ElButton>
    </div>

    <p v-if="result.error" class="error-text" role="alert">{{ result.error }}</p>

    <div v-if="headerRows.length" class="block">
      <h3>响应头</h3>
      <ElTable :data="headerRows" size="small" border class="headers">
        <ElTableColumn prop="key" label="Header" width="220" />
        <ElTableColumn prop="value" label="值" />
      </ElTable>
    </div>

    <div class="block">
      <h3>响应体</h3>
      <pre class="body"><code>{{ formattedBody || '（空响应体）' }}</code></pre>
    </div>
  </section>
</template>

<style scoped>
.response {
  margin-top: 16px;
}
.summary {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px 20px;
}
.meta {
  color: var(--muted);
  font-size: 13px;
}
.meta b,
.meta code {
  color: var(--ink);
}
.trace code {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.error-text {
  margin: 12px 0 0;
  color: #cc4759;
  font-size: 13px;
}
.block {
  margin-top: 16px;
}
.block h3 {
  margin: 0 0 8px;
  font-size: 13px;
  color: var(--muted);
}
.headers {
  max-height: 220px;
  overflow: auto;
}
.body {
  margin: 0;
  padding: 12px;
  border-radius: 6px;
  background: var(--canvas);
  border: 1px solid var(--line);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  line-height: 1.5;
  max-height: 360px;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
</style>
