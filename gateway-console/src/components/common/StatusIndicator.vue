<script setup lang="ts">
defineProps<{ state: string }>()
const labels: Record<string, string> = {
  up: '正常',
  down: '不可用',
  degraded: '降级',
  disabled: '未启用',
  available: '可用',
  ejected: '已摘除',
  unknown: '未知',
}
</script>

<template>
  <span class="indicator" :class="state">{{ labels[state] ?? state }}</span>
</template>
