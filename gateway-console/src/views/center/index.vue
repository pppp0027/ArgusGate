<script setup lang="ts">
import { onBeforeUnmount, onMounted } from 'vue'

import CenterLogin from '@/components/center/CenterLogin.vue'
import CenterWorkspace from '@/components/center/CenterWorkspace.vue'
import { useCenterStore } from '@/stores/center'

defineOptions({ name: 'CenterView' })

const store = useCenterStore()

onMounted(() => void store.restore())
onBeforeUnmount(() => store.teardown())
</script>

<template>
  <p v-if="store.checking" role="status">正在确认配置中心会话…</p>
  <CenterLogin v-else-if="!store.authenticated" />
  <CenterWorkspace v-else />
</template>
