<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ElInput, ElTabPane, ElTabs } from 'element-plus'
import { storeToRefs } from 'pinia'
import CenterLogin from '@/components/center/CenterLogin.vue'
import ErrorState from '@/components/common/ErrorState.vue'
import HttpPlayground from '@/components/playground/HttpPlayground.vue'
import DubboPlayground from '@/components/playground/DubboPlayground.vue'
import LlmPlayground from '@/components/playground/LlmPlayground.vue'
import { useCenterStore } from '@/stores/center'
import { useSnapshotStore } from '@/stores/snapshot'

defineOptions({ name: 'PlaygroundView' })

const centerStore = useCenterStore()
const snapshotStore = useSnapshotStore()
const { data: snapshot } = storeToRefs(snapshotStore)

// Strictly in-memory: never written to localStorage, sessionStorage or logs.
const testApiKey = ref('')
const activeTab = ref<'http' | 'dubbo' | 'llm'>('http')

onMounted(() => {
  void centerStore.restore()
  void snapshotStore.load()
})
onBeforeUnmount(() => {
  testApiKey.value = ''
  centerStore.teardown()
})
</script>

<template>
  <p v-if="centerStore.checking" class="muted" role="status">正在确认登录会话…</p>
  <CenterLogin v-else-if="!centerStore.authenticated" />
  <div v-else class="playground">
    <ErrorState
      v-if="snapshotStore.error"
      :message="snapshotStore.error"
      @retry="snapshotStore.load()"
    />

    <section class="panel key-bar">
      <label class="key-field">
        <span>测试 API Key</span>
        <ElInput
          v-model="testApiKey"
          type="password"
          show-password
          autocomplete="off"
          placeholder="仅存浏览器内存，请求经网关业务面真实链路发送"
        />
      </label>
      <span class="muted key-note">不落盘 · 不进日志 · 离开页面即清空</span>
    </section>

    <ElTabs v-model="activeTab" class="tabs">
      <ElTabPane label="HTTP 试验台" name="http">
        <HttpPlayground :routes="snapshot?.routes ?? []" :api-key="testApiKey" />
      </ElTabPane>
      <ElTabPane label="Dubbo 试验台" name="dubbo">
        <DubboPlayground :routes="snapshot?.routes ?? []" :api-key="testApiKey" />
      </ElTabPane>
      <ElTabPane label="LLM 流式试验台" name="llm">
        <LlmPlayground :routes="snapshot?.routes ?? []" :api-key="testApiKey" />
      </ElTabPane>
    </ElTabs>
  </div>
</template>

<style scoped>
.playground {
  display: grid;
  gap: 16px;
}
.key-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px 18px;
  padding: 14px 18px;
}
.key-field {
  flex: 1;
  min-width: 280px;
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 13px;
  font-weight: 500;
  color: var(--ink-secondary);
}
.key-field span {
  white-space: nowrap;
}
.key-note {
  white-space: nowrap;
}
.tabs :deep(.el-tabs__header) {
  margin-bottom: 16px;
}
</style>
