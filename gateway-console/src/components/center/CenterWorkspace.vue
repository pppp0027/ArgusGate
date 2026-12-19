<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { SwitchButton, Warning } from '@element-plus/icons-vue'

import VersionPanel from '@/components/center/VersionPanel.vue'
import EditorPanel from '@/components/center/EditorPanel.vue'
import PublicationPanel from '@/components/center/PublicationPanel.vue'
import AuditPanel from '@/components/center/AuditPanel.vue'
import { useCenterStore } from '@/stores/center'
import { useRefreshStore } from '@/stores/refresh'

type Tab = 'versions' | 'editor' | 'publication' | 'audit'

const store = useCenterStore()
const refresh = useRefreshStore()
const activeTab = ref<Tab>('versions')
const reloadKey = ref(0)
const editorSeed = ref<{ versionId: string; seq: number } | null>(null)
const auditSeed = ref<{ versionId: string; seq: number } | null>(null)
const flash = ref<{ kind: 'success' | 'info'; message: string } | null>(null)
let seedSeq = 0
let auditSeq = 0

const tabs: { id: Tab; label: string }[] = [
  { id: 'versions', label: '版本列表与 Diff' },
  { id: 'editor', label: '草稿编辑' },
  { id: 'publication', label: '发布状态' },
  { id: 'audit', label: '审计记录' },
]

const countdown = computed(() => {
  const seconds = Math.max(0, store.remaining)
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`
})

function refreshAll() {
  reloadKey.value++
  void store.loadPublication()
}

watch(() => refresh.tick, refreshAll, { immediate: true })

function handleChanged(message: string) {
  store.invalidate()
  reloadKey.value++
  if (message) flash.value = { kind: 'success', message }
}

function handleRefreshRequest() {
  store.loadPublication()
  reloadKey.value++
  flash.value = {
    kind: 'info',
    message: '已刷新发布状态和列表。请重新核对最新修订号与差异后再确认。',
  }
}

function editVersion(versionId: string) {
  editorSeed.value = { versionId, seq: ++seedSeq }
  activeTab.value = 'editor'
}

function auditVersion(versionId: string) {
  auditSeed.value = { versionId, seq: ++auditSeq }
  activeTab.value = 'audit'
}
</script>

<template>
  <section class="center-workspace">
    <div class="session-bar panel">
      <div>
        <strong>配置管理会话</strong>
        <span class="muted">
          操作者 {{ store.session?.actor }} · 剩余 {{ countdown }} · 修订
          {{ store.publication?.stateRevision ?? '—' }}
        </span>
      </div>
      <button type="button" @click="store.logout()">
        <el-icon><SwitchButton /></el-icon>退出登录
      </button>
    </div>

    <div v-if="flash" class="notice" :class="{ danger: flash.kind === 'info' }" role="status">
      <el-icon><Warning /></el-icon>
      {{ flash.message }}
      <button type="button" @click="flash = null">关闭</button>
    </div>

    <div class="center-tabs" role="tablist" aria-label="配置中心功能">
      <button
        v-for="tab in tabs"
        :key="tab.id"
        type="button"
        role="tab"
        :aria-selected="activeTab === tab.id"
        :class="{ active: activeTab === tab.id }"
        @click="activeTab = tab.id"
      >
        {{ tab.label }}
      </button>
    </div>

    <VersionPanel
      v-show="activeTab === 'versions'"
      :publication="store.publication"
      :reload-key="reloadKey"
      @edit="editVersion"
      @audit="auditVersion"
      @changed="handleChanged"
      @refresh="handleRefreshRequest"
      @open-publication="activeTab = 'publication'"
    />
    <EditorPanel
      v-show="activeTab === 'editor'"
      :publication="store.publication"
      :reload-key="reloadKey"
      :seed="editorSeed"
      @changed="handleChanged"
      @refresh="handleRefreshRequest"
      @open-publication="activeTab = 'publication'"
    />
    <PublicationPanel v-show="activeTab === 'publication'" :publication="store.publication" />
    <AuditPanel v-show="activeTab === 'audit'" :reload-key="reloadKey" :seed="auditSeed" />
  </section>
</template>

<style scoped>
.center-workspace {
  display: grid;
  gap: 14px;
}
.session-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 16px;
}
.session-bar > div {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}
.session-bar button {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.center-tabs {
  display: inline-flex;
  width: fit-content;
  gap: 3px;
  padding: 3px;
  background: #e6edf2;
  border-radius: 8px;
  flex-wrap: wrap;
}
.center-tabs button {
  border: 0;
  background: transparent;
  color: var(--muted);
  font-size: 13px;
  padding: 6px 14px;
}
.center-tabs button.active {
  background: white;
  color: var(--teal);
  font-weight: 700;
  box-shadow: 0 1px 3px #11273920;
}
@media (max-width: 700px) {
  .session-bar {
    align-items: flex-start;
    flex-direction: column;
  }
  .center-tabs {
    width: 100%;
  }
  .center-tabs button {
    flex: 1;
  }
}
</style>
