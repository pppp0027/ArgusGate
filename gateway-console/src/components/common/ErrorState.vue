<script setup lang="ts">
import { Warning } from '@element-plus/icons-vue'
defineProps<{ message: string }>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <div class="notice danger" role="alert">
    <el-icon><Warning /></el-icon>
    {{ message }}
    <button type="button" @click="$emit('retry')">重试</button>
  </div>
</template>
