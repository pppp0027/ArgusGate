<script setup lang="ts">
import { Connection } from '@element-plus/icons-vue'
import EmptyState from '@/components/common/EmptyState.vue'

defineOptions({ name: 'InstancesView' })
</script>

<template>
  <EmptyState
    :icon="Connection"
    title="尚未接入实例目录"
    description="接入实例目录后，可按服务查看实例版本、权重和健康状态。"
  />
</template>
