<script setup lang="ts">
import { storeToRefs } from 'pinia'
import ErrorState from '@/components/common/ErrorState.vue'
import StatusIndicator from '@/components/common/StatusIndicator.vue'
import { useInstancesStore } from '@/stores/instances'
import { usePolling } from '@/stores/refresh'
import { formatTime } from '@/utils/format'

defineOptions({ name: 'InstancesView' })
const store = useInstancesStore()
const { data: directory } = storeToRefs(store)
usePolling(store)
const reasons = { failure_threshold: '连续失败达阈值', probe_failed: '恢复探测失败' }
const probes = { NONE: '—', WAITING: '等待探测', ELIGIBLE: '等待请求触发', IN_FLIGHT: '探测中' }
</script>

<template>
  <ErrorState v-if="store.error" :message="store.error" @retry="store.load()" />
  <template v-else-if="directory">
    <div v-if="directory.degraded" class="notice" role="alert">
      服务发现降级，当前显示缓存目录。最近同步 {{ formatTime(directory.lastSuccessfulSync) }}
    </div>
    <section v-if="!directory.discoveryEnabled" class="panel">
      未启用服务发现，静态上游没有实例目录。
    </section>
    <section v-else-if="!directory.services.length" class="panel">
      当前配置没有引用发现服务的路由。
    </section>
    <section v-for="service in directory.services" :key="service.serviceName" class="panel">
      <div class="row">
        <h2>
          {{ service.serviceName }} <small>{{ service.instanceCount }} 个实例</small>
        </h2>
        <span class="muted">最近同步 {{ formatTime(service.lastSuccessfulSync) }}</span>
      </div>
      <p v-if="!service.instances.length" class="muted">
        {{ service.lastSuccessfulSync ? '目录中暂无实例' : '等待首次同步' }}
      </p>
      <div v-else class="scroll">
        <table>
          <thead>
            <tr>
              <th
                v-for="label in [
                  '实例标识',
                  '地址',
                  '版本',
                  '权重',
                  '协议',
                  '健康状态',
                  '摘除原因',
                  '恢复探测',
                ]"
                :key="label"
              >
                {{ label }}
              </th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="instance in service.instances" :key="instance.instanceId">
              <td>
                <code>{{ instance.instanceId }}</code>
              </td>
              <td>{{ instance.address }}</td>
              <td>{{ instance.version ?? '—' }}</td>
              <td>{{ instance.weight }}</td>
              <td>{{ instance.protocol.toUpperCase() }}</td>
              <td><StatusIndicator :state="instance.state.toLowerCase()" /></td>
              <td>{{ instance.ejectionReason ? reasons[instance.ejectionReason] : '—' }}</td>
              <td>
                {{ probes[instance.probeState] }}
                <small v-if="instance.nextProbeAt" class="muted">{{
                  formatTime(instance.nextProbeAt)
                }}</small>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
    <div v-if="directory.total > directory.size" class="row">
      <button
        type="button"
        :disabled="directory.page === 1"
        @click="store.select(directory.page - 1)"
      >
        上一页
      </button>
      第 {{ directory.page }} / {{ Math.ceil(directory.total / directory.size) }} 页
      <button
        type="button"
        :disabled="directory.page * directory.size >= directory.total"
        @click="store.select(directory.page + 1)"
      >
        下一页
      </button>
    </div>
  </template>
  <p v-else role="status">正在读取实例目录…</p>
</template>

<style scoped>
.scroll {
  overflow-x: auto;
}
table {
  width: 100%;
  white-space: nowrap;
  border-collapse: collapse;
  margin-top: 16px;
}
th,
td {
  text-align: left;
  padding: 12px;
  border-bottom: 1px solid var(--line);
}
th {
  background: var(--canvas);
  font-size: 13px;
  color: var(--muted);
}
td small {
  display: block;
}
</style>
