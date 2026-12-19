<script setup lang="ts">
import { ElTable, ElTableColumn } from 'element-plus'
import { storeToRefs } from 'pinia'
import ErrorState from '@/components/common/ErrorState.vue'
import { useSnapshotStore } from '@/stores/snapshot'
import { usePolling } from '@/stores/refresh'
import { formatNumber } from '@/utils/format'
import type { RouteSummary } from '@/api/types'

defineOptions({ name: 'RoutesView' })
const store = useSnapshotStore()
const { data: snapshot } = storeToRefs(store)
usePolling(store)

function target(route: Pick<RouteSummary, 'serviceName' | 'models'>) {
  return route.serviceName ?? route.models?.map((model) => model.name).join('、') ?? '静态上游'
}
function enabled(value: boolean) {
  return value ? '已启用' : '未启用'
}
</script>

<template>
  <ErrorState v-if="store.error" :message="store.error" @retry="store.load()" />
  <section v-else-if="snapshot" class="panel">
    <p v-if="!snapshot.routes.length">当前快照没有路由。</p>
    <template v-else>
      <div class="row">
        <h2>
          路由表 <small>{{ snapshot.routeCount }} 条</small>
        </h2>
        <span class="muted">{{ snapshot.source }} · 配置版本 {{ snapshot.configVersion }}</span>
      </div>
      <ElTable :data="snapshot.routes" row-key="routeId" class="routes">
        <ElTableColumn type="expand">
          <template #default="{ row }">
            <div class="detail">
              <div v-if="row.interfaceName">{{ row.interfaceName }}.{{ row.method }}</div>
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
                  <b
                    >基线 {{ row.gray.baselineVersion }}
                    {{ formatNumber((10000 - row.gray.candidateBasisPoints) / 100) }}%</b
                  >
                  <b
                    >候选 {{ row.gray.candidateVersion }}
                    {{ formatNumber(row.gray.candidateBasisPoints / 100) }}%</b
                  >
                </div>
                <div class="track">
                  <div :style="{ width: row.gray.candidateBasisPoints / 100 + '%' }"></div>
                </div>
                <div class="rules">
                  <span>分流依据 {{ row.gray.key }}</span
                  ><span>回退策略 {{ row.gray.fallback }}</span>
                </div>
              </div>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn prop="routeId" label="路由 ID" min-width="155" />
        <ElTableColumn prop="targetKind" label="目标类型" width="110" />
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
    </template>
  </section>
  <p v-else role="status">正在读取路由…</p>
</template>

<style scoped>
.routes {
  margin-top: 16px;
  --el-table-header-bg-color: var(--canvas);
  --el-table-text-color: var(--ink);
  --el-table-header-text-color: var(--muted);
}
.detail {
  padding: 8px 48px;
  overflow-wrap: anywhere;
}
.rules {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 32px;
  color: var(--muted);
}
.rules b {
  color: var(--ink);
}
.split {
  margin-top: 16px;
  max-width: 640px;
  color: var(--teal);
}
.split b:last-child {
  color: #385ba6;
}
.track {
  margin: 6px 0 10px;
  display: flex;
  justify-content: flex-end;
  height: 9px;
  border-radius: 6px;
  overflow: hidden;
  background: var(--teal);
}
.track div {
  background: #5075c4;
}
</style>
