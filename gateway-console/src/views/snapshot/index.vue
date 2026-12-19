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
        <span>来源修订摘要 {{ snapshot.sourceRevision }}</span>
      </div>
    </section>
    <section class="panel">
      <h2>脱敏快照 JSON</h2>
      <pre tabindex="0">{{ JSON.stringify(snapshot, null, 2) }}</pre>
    </section>
  </template>
  <p v-else role="status">正在读取配置快照…</p>
</template>

<style scoped>
.stats {
  margin-top: 0;
}
.metadata {
  display: flex;
  gap: 28px;
  border-top: 1px solid var(--line);
  padding-top: 14px;
  margin-top: 16px;
}
pre {
  background: #f4f8fa;
  border-left: 3px solid var(--teal);
  padding: 16px 20px;
  max-height: 60vh;
  overflow: auto;
  font:
    14px/1.7 'IBM Plex Mono',
    monospace;
  margin-bottom: 0;
}
</style>
