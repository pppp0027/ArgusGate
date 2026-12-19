<script setup lang="ts">
import type { Component } from 'vue'

defineProps<{ icon: Component; title: string; description: string }>()
</script>

<template>
  <section class="empty">
    <el-icon aria-hidden="true"><component :is="icon" /></el-icon>
    <h2>{{ title }}</h2>
    <p>{{ description }}</p>
  </section>
</template>
