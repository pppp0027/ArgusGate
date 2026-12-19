<script setup lang="ts">
import { computed } from 'vue'
import { Expand, Fold, Refresh } from '@element-plus/icons-vue'
import { useLayoutStore } from '@/stores/layout'
import { useHealthStore } from '@/stores/health'
import { usePolling, useAutoRefresh } from '@/stores/refresh'
import StatusIndicator from '@/components/common/StatusIndicator.vue'
import ErrorState from '@/components/common/ErrorState.vue'

const layout = useLayoutStore()
const health = useHealthStore()
const refresh = useAutoRefresh()
usePolling(health)
const state = computed(() => health.data?.status.toLowerCase() ?? 'unknown')
</script>

<template>
  <header class="app-header">
    <button
      type="button"
      class="header-toggle"
      :aria-label="layout.collapsed ? '展开导航' : '收起导航'"
      :aria-expanded="!layout.collapsed"
      @click="layout.collapsed = !layout.collapsed"
    >
      <el-icon><component :is="layout.collapsed ? Expand : Fold" /></el-icon>
    </button>
    <strong>网关控制台</strong>
    <div class="header-meta">
      <span class="health">网关 <StatusIndicator :state="state" /></span>
      <span class="version-pill">配置版本 {{ health.details?.configVersion ?? '—' }}</span>
      <select v-model.number="refresh.seconds" aria-label="自动刷新间隔">
        <option v-for="seconds in [5, 15, 30]" :key="seconds" :value="seconds">
          每 {{ seconds }} 秒
        </option>
        <option :value="0">暂停刷新</option>
      </select>
      <button type="button" class="header-refresh" aria-label="立即刷新" @click="refresh.refresh">
        <el-icon><Refresh /></el-icon>刷新
      </button>
    </div>
  </header>
  <div v-if="health.error || (health.data && state !== 'up')" class="header-error">
    <ErrorState
      :message="
        health.error || '网关尚未就绪（503） ' + (health.details?.reason ?? health.data?.status)
      "
      @retry="refresh.refresh"
    />
  </div>
</template>
