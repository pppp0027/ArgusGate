<script setup lang="ts">
import { ArrowRight, TrendCharts } from '@element-plus/icons-vue'
import EmptyState from '@/components/common/EmptyState.vue'
import { pages } from '@/router/routes'

defineOptions({ name: 'DashboardView' })

const shortcuts = pages.filter((page) => page.name !== 'dashboard')
</script>

<template>
  <EmptyState
    :icon="TrendCharts"
    title="尚未接入网关指标"
    description="接入指标接口后，可在此查看请求趋势、状态码分布和响应延迟。"
  />
  <div class="shortcuts">
    <RouterLink v-for="page in shortcuts" :key="page.name" :to="page.path">
      <el-icon><component :is="page.meta.icon" /></el-icon>
      {{ page.meta.title }}
      <el-icon><ArrowRight /></el-icon>
    </RouterLink>
  </div>
</template>
