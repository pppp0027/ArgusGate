<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { ElButton, ElInput, ElOption, ElSelect } from 'element-plus'
import type { RouteSummary } from '@/api/types'
import { sendGatewayRequest, type GatewayCallResult } from '@/api/playground'
import ResponseCard from './ResponseCard.vue'
import { validateDubboArgs, validatePath } from '@/utils/playground'

const props = defineProps<{ routes: RouteSummary[]; apiKey: string }>()

const dubboRoutes = computed(() => props.routes.filter((r) => r.targetKind === 'DUBBO'))
const selectedRouteId = ref('')
const path = ref('/api/dubbo/echo')
const argsJson = ref('["hello"]')
const sending = ref(false)
const submitError = ref('')
const result = ref<GatewayCallResult | null>(null)

let activeController: AbortController | null = null

const selectedRoute = computed(() =>
  dubboRoutes.value.find((r) => r.routeId === selectedRouteId.value),
)
const argsCheck = computed(() => validateDubboArgs(argsJson.value))

async function invoke() {
  const pathErr = validatePath(path.value)
  if (pathErr) {
    submitError.value = pathErr
    return
  }
  if (!argsCheck.value.valid) {
    submitError.value = argsCheck.value.error
    return
  }
  submitError.value = ''
  activeController?.abort()
  const controller = new AbortController()
  activeController = controller
  sending.value = true
  try {
    result.value = await sendGatewayRequest(
      {
        method: 'POST',
        path: path.value.trim(),
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(argsCheck.value.value ?? []),
        apiKey: props.apiKey,
      },
      controller.signal,
    )
  } finally {
    if (activeController === controller) activeController = null
    sending.value = false
  }
}

function stop() {
  activeController?.abort()
}

onBeforeUnmount(stop)
</script>

<template>
  <div class="dubbo-playground">
    <section class="panel">
      <div class="form-grid">
        <label class="field">
          <span>Dubbo 路由</span>
          <ElSelect v-model="selectedRouteId" placeholder="选择 Dubbo 路由（可选）" clearable>
            <ElOption
              v-for="route in dubboRoutes"
              :key="route.routeId"
              :label="`${route.routeId} · ${route.interfaceName ?? route.serviceName}.${route.method ?? ''}`"
              :value="route.routeId"
            />
          </ElSelect>
        </label>

        <p v-if="selectedRoute" class="hint">
          目标服务 <b>{{ selectedRoute.serviceName }}</b> · 方法
          <code>{{ selectedRoute.interfaceName }}.{{ selectedRoute.method }}</code>
        </p>

        <div class="request-line">
          <ElInput v-model="path" placeholder="/api/dubbo/echo" aria-label="Dubbo 路由路径" />
          <ElButton
            type="primary"
            :loading="sending"
            :disabled="!argsCheck.valid"
            @click="invoke"
          >
            调用 Dubbo
          </ElButton>
          <ElButton v-if="sending" @click="stop">取消</ElButton>
        </div>

        <label class="field">
          <span>JSON 参数数组（对应方法入参顺序）</span>
          <ElInput
            v-model="argsJson"
            type="textarea"
            :rows="6"
            placeholder='["arg0", 123]'
            class="mono"
          />
        </label>

        <p v-if="!argsCheck.valid" class="error-text" role="alert">{{ argsCheck.error }}</p>
        <p v-else-if="submitError" class="error-text" role="alert">{{ submitError }}</p>
      </div>
    </section>

    <ResponseCard v-if="result" :result="result" />
  </div>
</template>

<style scoped>
.dubbo-playground {
  display: grid;
  gap: 16px;
}
.form-grid {
  display: grid;
  gap: 14px;
}
.field {
  display: grid;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-secondary);
}
.request-line {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto auto;
  gap: 8px;
  align-items: center;
}
.hint {
  margin: 0;
  padding: 8px 12px;
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--line);
  font-size: 12.5px;
  color: var(--muted);
}
.hint b,
.hint code {
  color: var(--ink);
}
.mono :deep(textarea) {
  font-family: var(--font-mono);
  font-size: 12.5px;
}
.error-text {
  margin: 0;
  color: var(--danger);
  font-size: 13px;
}
</style>
