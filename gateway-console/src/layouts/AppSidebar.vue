<script setup lang="ts">
import { Lock, SetUp } from '@element-plus/icons-vue'
import { pages } from '@/router/routes'
import { useLayoutStore } from '@/stores/layout'

const layout = useLayoutStore()
</script>

<template>
  <aside :class="{ collapsed: layout.collapsed }">
    <RouterLink class="brand" to="/" aria-label="ArgusGate 总览">
      <el-icon><SetUp /></el-icon>
      <span v-if="!layout.collapsed">ArgusGate</span>
    </RouterLink>
    <nav aria-label="控制台">
      <RouterLink
        v-for="page in pages"
        :key="page.name"
        :to="page.path"
        :title="page.meta.title"
        :aria-label="page.meta.title"
      >
        <el-icon><component :is="page.meta.icon" /></el-icon>
        <span v-if="!layout.collapsed">{{ page.meta.title }}</span>
      </RouterLink>
    </nav>
    <div class="mode" title="只读模式">
      <el-icon><Lock /></el-icon>
      <span v-if="!layout.collapsed">只读模式</span>
    </div>
  </aside>
</template>
