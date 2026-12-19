<script setup lang="ts">
import type { Dependency } from '@/api/types'
import { formatTime } from '@/utils/format'
import StatusIndicator from '@/components/common/StatusIndicator.vue'
defineProps<{ dependencies: Dependency[] }>()
const names = { nacos_config: 'Nacos 配置', nacos_discovery: 'Nacos 服务发现', redis: 'Redis' }
</script>

<template>
  <section class="band dependencies" aria-label="依赖状态">
    <div v-for="item in dependencies" :key="item.dependency">
      <b>{{ names[item.dependency] }}</b>
      <StatusIndicator :state="item.state" />
      <small v-if="item.state !== 'disabled'">最近成功 {{ formatTime(item.lastSuccess) }}</small>
    </div>
  </section>
</template>

<style scoped>
.dependencies > div {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 14px;
}
small {
  width: 100%;
  color: var(--muted);
  font-size: 12px;
}
</style>
