<script setup lang="ts">
import { Lock, SetUp, Unlock } from '@element-plus/icons-vue'
import { pages } from '@/router/routes'
import { useLayoutStore } from '@/stores/layout'

const layout = useLayoutStore()
</script>

<template>
  <aside :class="{ collapsed: layout.collapsed }">
    <RouterLink class="brand" to="/" aria-label="ArgusGate 总览">
      <span class="brand-mark" aria-hidden="true">
        <el-icon><SetUp /></el-icon>
      </span>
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
    <div class="mode" :title="$route.name === 'center' ? '配置管理会话' : '只读观测'">
      <el-icon><component :is="$route.name === 'center' ? Unlock : Lock" /></el-icon>
      <span v-if="!layout.collapsed">{{ $route.name === 'center' ? '配置管理' : '只读模式' }}</span>
    </div>
  </aside>
</template>
