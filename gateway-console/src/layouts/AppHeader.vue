<script setup lang="ts">
import { Expand, Fold } from '@element-plus/icons-vue'
import { useLayoutStore } from '@/stores/layout'

const layout = useLayoutStore()
</script>

<template>
  <header class="app-header">
    <button
      type="button"
      :aria-label="layout.collapsed ? '展开导航' : '收起导航'"
      :aria-expanded="!layout.collapsed"
      @click="layout.collapsed = !layout.collapsed"
    >
      <el-icon><component :is="layout.collapsed ? Expand : Fold" /></el-icon>
    </button>
    <strong>网关控制台</strong>
    <span class="health">健康状态未知</span>
    <span>配置版本 —</span>
  </header>
</template>
