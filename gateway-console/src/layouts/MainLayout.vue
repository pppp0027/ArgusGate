<script setup lang="ts">
import AppSidebar from './AppSidebar.vue'
import AppHeader from './AppHeader.vue'
</script>

<template>
  <div class="console">
    <AppSidebar />
    <div class="workspace">
      <AppHeader />
      <main>
        <div class="page-title">
          <h1>{{ $route.meta.title }}</h1>
        </div>
        <RouterView />
      </main>
    </div>
  </div>
</template>
