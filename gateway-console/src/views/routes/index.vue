<script setup lang="ts">
import { Guide } from '@element-plus/icons-vue'
import EmptyState from '@/components/common/EmptyState.vue'

defineOptions({ name: 'RoutesView' })
</script>

<template>
  <EmptyState
    :icon="Guide"
    title="尚未接入路由数据"
    description="加载配置快照后，可在此查看路由目标、鉴权、限流和灰度策略。"
  />
</template>
