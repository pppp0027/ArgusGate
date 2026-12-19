<script setup lang="ts">
import { storeToRefs } from 'pinia'
import ErrorState from '@/components/common/ErrorState.vue'
import { useSnapshotStore } from '@/stores/snapshot'
import { usePolling } from '@/stores/refresh'
import { formatTime } from '@/utils/format'

defineOptions({ name: 'SnapshotView' })
const store = useSnapshotStore()
const { data: snapshot } = storeToRefs(store)
usePolling(store)
</script>

<template>
  <ErrorState v-if="store.error" :message="store.error" @retry="store.load()" />
  <template v-else-if="snapshot">
    <section class="panel">
      <dl class="stats">
        <div>
          <dt>配置版本</dt>
          <dd>{{ snapshot.configVersion }}</dd>
        </div>
        <div>
          <dt>配置来源</dt>
          <dd>{{ snapshot.source }}</dd>
        </div>
        <div>
          <dt>路由数量</dt>
          <dd>{{ snapshot.routeCount }}</dd>
        </div>
        <div>
          <dt>API Key 数量</dt>
          <dd>{{ snapshot.apiKeyCount }}</dd>
        </div>
      </dl>
      <div class="metadata muted">
        <span>加载时间 {{ formatTime(snapshot.loadedAt) }}</span>
        <span>来源修订摘要 <code>{{ snapshot.sourceRevision }}</code></span>
      </div>
    </section>
    <section class="panel">
      <div class="row">
        <h2>脱敏快照 JSON</h2>
        <span class="muted">敏感哈希已脱敏</span>
      </div>
      <pre tabindex="0">{{ JSON.stringify(snapshot, null, 2) }}</pre>
    </section>
  </template>
  <p v-else class="muted" role="status">正在读取配置快照…</p>
</template>

<style scoped>
.stats {
  margin-top: 0;
}
.metadata {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 24px;
  border-top: 1px solid var(--line);
  padding-top: 12px;
  margin-top: 16px;
}
.metadata code {
  color: var(--ink-secondary);
}
pre {
  background: var(--surface-subtle);
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  padding: 14px 16px;
  max-height: 62vh;
  overflow: auto;
  font: 12.5px/1.65 var(--font-mono);
  color: var(--ink-secondary);
  margin: 12px 0 0;
}
</style>
