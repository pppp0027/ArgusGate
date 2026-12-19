<script setup lang="ts">
import { Document } from '@element-plus/icons-vue'
import EmptyState from '@/components/common/EmptyState.vue'

defineOptions({ name: 'SnapshotView' })
</script>

<template>
  <EmptyState
    :icon="Document"
    title="尚未接入配置快照"
    description="接入快照接口后，可在此查看网关实际加载的配置版本、来源和脱敏内容。"
  />
</template>
