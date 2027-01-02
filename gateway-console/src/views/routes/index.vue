<script setup lang="ts">
import { ElTable, ElTableColumn, ElTag } from 'element-plus'
import { storeToRefs } from 'pinia'
import ErrorState from '@/components/common/ErrorState.vue'
import { useSnapshotStore } from '@/stores/snapshot'
import { usePolling } from '@/stores/refresh'
import { formatNumber } from '@/utils/format'
import type { LlmModelSummary, RouteSummary } from '@/api/types'

defineOptions({ name: 'RoutesView' })
const store = useSnapshotStore()
const { data: snapshot } = storeToRefs(store)
usePolling(store)

function target(route: Partial<Pick<RouteSummary, 'targetKind' | 'serviceName' | 'models'>>) {
  if (route.targetKind === 'LLM_CATALOG') return '模型目录 (/v1/models)'
  return (
    route.serviceName ??
    route.models?.map((model) => model.displayName || model.name).join('、') ??
    '静态上游'
  )
}
function modelBadges(model: LlmModelSummary): string[] {
  const badges: string[] = []
  if (model.modelType) badges.push(model.modelType.toLowerCase())
  if (model.capabilities?.inputModalities?.includes('image')) badges.push('image')
  if (model.capabilities?.toolCalling) badges.push('tools')
  if (model.capabilities?.thinking?.mode && model.capabilities.thinking.mode !== 'NONE') {
    badges.push(`thinking:${model.capabilities.thinking.mode.toLowerCase()}`)
  }
  return badges
}
function enabled(value: boolean) {
  return value ? '已启用' : '未启用'
}
</script>

<template>
  <ErrorState v-if="store.error" :message="store.error" @retry="store.load()" />
  <section v-else-if="snapshot" class="panel">
    <p v-if="!snapshot.routes.length" class="muted empty">当前快照没有路由。</p>
    <template v-else>
      <div class="row">
        <h2>
          路由表 <small>{{ snapshot.routeCount }} 条</small>
        </h2>
        <span class="muted">{{ snapshot.source }} · 配置版本 {{ snapshot.configVersion }}</span>
      </div>
      <div class="table-wrap">
        <ElTable :data="snapshot.routes" row-key="routeId" class="routes">
          <ElTableColumn type="expand">
            <template #default="{ row }">
              <div class="detail">
                <div v-if="row.interfaceName" class="iface">
                  <code>{{ row.interfaceName }}.{{ row.method }}</code>
                </div>
                <div v-if="row.models?.length" class="models-list">
                  <div v-for="model in row.models" :key="model.name" class="model-item">
                    <code>{{ model.name }}</code>
                    <ElTag
                      v-for="badge in modelBadges(model)"
                      :key="badge"
                      size="small"
                      type="info"
                    >
                      {{ badge }}
                    </ElTag>
                  </div>
                </div>
                <div class="rules">
                  <span
                    >鉴权策略 <b>{{ row.authPolicy }}</b></span
                  >
                  <span
                    >限流 <b>{{ enabled(row.rateLimitEnabled) }}</b></span
                  >
                  <span
                    >容错 <b>{{ enabled(row.resilienceEnabled) }}</b></span
                  >
                  <span
                    >灰度 <b>{{ enabled(!!row.gray) }}</b></span
                  >
                </div>
                <div v-if="row.gray" class="split">
                  <div class="row">
                    <span class="split-base"
                      >基线 {{ row.gray.baselineVersion }}
                      <b>{{ formatNumber((10000 - row.gray.candidateBasisPoints) / 100) }}%</b></span
                    >
                    <span class="split-cand"
                      >候选 {{ row.gray.candidateVersion }}
                      <b>{{ formatNumber(row.gray.candidateBasisPoints / 100) }}%</b></span
                    >
                  </div>
                  <div class="track">
                    <div :style="{ width: row.gray.candidateBasisPoints / 100 + '%' }"></div>
                  </div>
                  <div class="rules">
                    <span>分流依据 <b>{{ row.gray.key }}</b></span
                    ><span>回退策略 <b>{{ row.gray.fallback }}</b></span>
                  </div>
                </div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn prop="routeId" label="路由 ID" min-width="155" />
          <ElTableColumn prop="targetKind" label="目标类型" width="130">
            <template #default="{ row }">
              <ElTag
                v-if="row.targetKind === 'LLM_CATALOG'"
                size="small"
                type="success"
              >
                LLM_CATALOG
              </ElTag>
              <span v-else>{{ row.targetKind }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn label="上游服务 / 模型" min-width="175">
            <template #default="{ row }">{{ target(row) }}</template>
          </ElTableColumn>
          <ElTableColumn prop="authPolicy" label="鉴权" width="110" />
          <ElTableColumn label="限流" width="90"
            ><template #default="{ row }">{{
              enabled(row.rateLimitEnabled)
            }}</template></ElTableColumn
          >
          <ElTableColumn label="容错" width="90"
            ><template #default="{ row }">{{
              enabled(row.resilienceEnabled)
            }}</template></ElTableColumn
          >
          <ElTableColumn label="灰度" width="90">
            <template #default="{ row }">{{
              row.gray ? formatNumber(row.gray.candidateBasisPoints / 100) + '%' : '—'
            }}</template>
          </ElTableColumn>
        </ElTable>
      </div>
    </template>
  </section>
  <p v-else class="muted" role="status">正在读取路由…</p>
</template>

<style scoped>
.empty {
  margin: 0;
  padding: 24px 0;
  text-align: center;
}
.table-wrap {
  margin-top: 14px;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  overflow: hidden;
}
.routes {
  width: 100%;
}
.detail {
  padding: 12px 48px 14px;
  background: var(--surface-subtle);
  overflow-wrap: anywhere;
}
.iface {
  margin-bottom: 10px;
  font-size: 12.5px;
  color: var(--ink);
}
.models-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-bottom: 10px;
}
.model-item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
}
.rules {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 28px;
  font-size: 12.5px;
  color: var(--muted);
}
.rules b {
  color: var(--ink);
  font-weight: 600;
}
.split {
  margin-top: 14px;
  max-width: 560px;
  font-size: 12.5px;
  color: var(--muted);
}
.split-base b,
.split-cand b {
  color: var(--ink);
}
.track {
  margin: 6px 0 10px;
  display: flex;
  justify-content: flex-end;
  height: 7px;
  border-radius: 999px;
  overflow: hidden;
  background: #d4d4d8;
}
.track div {
  background: var(--ink);
}
</style>
