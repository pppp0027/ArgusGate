<script setup lang="ts">
import type { Dependency } from '@/api/types'
import { formatTime } from '@/utils/format'
import StatusIndicator from '@/components/common/StatusIndicator.vue'
defineProps<{ dependencies: Dependency[] }>()
const names = { nacos_config: 'Nacos 配置', nacos_discovery: 'Nacos 服务发现', redis: 'Redis' }
</script>

<template>
  <section class="band dependencies" aria-label="依赖状态">
    <div v-for="item in dependencies" :key="item.dependency" class="dep-item">
      <div class="dep-head">
        <b>{{ names[item.dependency] }}</b>
        <StatusIndicator :state="item.state" />
      </div>
      <small v-if="item.state !== 'disabled'">最近成功 {{ formatTime(item.lastSuccess) }}</small>
    </div>
  </section>
</template>

<style scoped>
.dep-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.dep-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.dep-head b {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--ink);
}
small {
  color: var(--muted);
  font-size: 12px;
}
</style>
