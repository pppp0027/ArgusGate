<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import {
  ElButton,
  ElInput,
  ElInputNumber,
  ElOption,
  ElSelect,
  ElSwitch,
  ElTag,
} from 'element-plus'
import { useRouter } from 'vue-router'
import { getLlmQuota } from '@/api/console'
import { buildGatewayUrl } from '@/api/playground'
import type { LlmQuotaSnapshot, RouteSummary } from '@/api/types'
import {
  createSseParser,
  formatMicrounits,
  parseChatChunk,
  sha256Hex,
  type ChatMessage,
} from '@/utils/sse'

const props = defineProps<{ routes: RouteSummary[]; apiKey: string }>()
const router = useRouter()

const llmRoutes = computed(() =>
  props.routes.filter(
    (r) =>
      r.targetKind === 'LLM' &&
      (!r.models?.length || r.models.some((m) => !m.modelType || m.modelType === 'CHAT')),
  ),
)
const selectedRouteId = ref('')
const selectedModel = ref('')
const stream = ref(true)
const reasoningEffort = ref<'' | 'none' | 'low' | 'medium' | 'high'>('')
const maxTokens = ref<number | undefined>(undefined)
const messages = ref<ChatMessage[]>([{ role: 'user', content: '请用一句话介绍 API 网关。' }])

const running = ref(false)
const statusText = ref('')
const httpStatus = ref<number | null>(null)
const traceId = ref('')
const ttftMs = ref<number | null>(null)
const elapsedMs = ref<number | null>(null)
const reasoningOutput = ref('')
const output = ref('')
const errorMessage = ref('')
const usage = ref<{
  promptTokens: number
  completionTokens: number
  totalTokens: number
  reasoningTokens?: number
} | null>(null)
const streamState = ref<'idle' | 'streaming' | 'done' | 'cancelled' | 'error'>('idle')
const quota = ref<LlmQuotaSnapshot | null>(null)
const quotaError = ref('')
const quotaLoading = ref(false)

let activeController: AbortController | null = null

const availableModels = computed(() => {
  const route = llmRoutes.value.find((r) => r.routeId === selectedRouteId.value)
  return route?.models ?? []
})

watch(
  llmRoutes,
  (list) => {
    if (!selectedRouteId.value && list.length > 0) {
      selectedRouteId.value = list[0]!.routeId
    }
  },
  { immediate: true },
)

watch(
  availableModels,
  (models) => {
    if (models.length > 0 && !models.some((m) => m.name === selectedModel.value)) {
      selectedModel.value = models[0]!.name
    }
  },
  { immediate: true },
)

function addMessage() {
  messages.value.push({ role: 'user', content: '' })
}

function removeMessage(index: number) {
  if (messages.value.length <= 1) return
  messages.value.splice(index, 1)
}

async function refreshQuota() {
  const routeId = selectedRouteId.value
  const model = selectedModel.value
  const key = props.apiKey.trim()
  if (!routeId || !model || !key) {
    quota.value = null
    quotaError.value = ''
    return
  }
  quotaLoading.value = true
  quotaError.value = ''
  try {
    const keyHash = await sha256Hex(key)
    quota.value = await getLlmQuota(routeId, model, keyHash)
  } catch (failure) {
    quota.value = null
    const status = (failure as { response?: { status?: number } })?.response?.status
    quotaError.value =
      status === 404
        ? '未找到匹配的配额记录（请确认路由、模型与 API Key）'
        : status === 503
          ? 'LLM 配额服务不可用或未启用'
          : '配额查询失败'
  } finally {
    quotaLoading.value = false
  }
}

function resetResult() {
  reasoningOutput.value = ''
  output.value = ''
  errorMessage.value = ''
  statusText.value = ''
  httpStatus.value = null
  traceId.value = ''
  ttftMs.value = null
  elapsedMs.value = null
  usage.value = null
}

async function send() {
  const model = selectedModel.value.trim()
  if (!model) {
    errorMessage.value = '请先选择或输入模型名'
    return
  }
  const cleanMessages = messages.value
    .map((m) => ({ role: m.role, content: m.content.trim() }))
    .filter((m) => m.content.length > 0)
  if (cleanMessages.length === 0) {
    errorMessage.value = '请至少填写一条非空消息'
    return
  }
  activeController?.abort()
  const controller = new AbortController()
  activeController = controller
  resetResult()
  running.value = true
  streamState.value = stream.value ? 'streaming' : 'idle'

  const payload: Record<string, unknown> = {
    model,
    messages: cleanMessages,
    stream: stream.value,
  }
  if (maxTokens.value && maxTokens.value > 0) {
    payload.max_completion_tokens = maxTokens.value
  }
  if (reasoningEffort.value) {
    payload.reasoning_effort = reasoningEffort.value
  }
  const headers: Record<string, string> = { 'Content-Type': 'application/json' }
  const key = props.apiKey.trim()
  if (key) headers['X-API-Key'] = key

  const started = window.performance.now()
  try {
    const response = await window.fetch(buildGatewayUrl('/v1/chat/completions'), {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
      signal: controller.signal,
    })
    httpStatus.value = response.status
    statusText.value = response.statusText
    traceId.value = response.headers.get('x-trace-id') ?? ''

    if (!response.ok) {
      errorMessage.value = (await response.text()) || `HTTP ${response.status}`
      streamState.value = 'error'
      return
    }

    if (!stream.value || !response.body) {
      const text = await response.text()
      ttftMs.value = Math.round(window.performance.now() - started)
      const parsed = parseChatChunk(text)
      if (parsed.error) {
        errorMessage.value = parsed.error
        streamState.value = 'error'
      } else {
        if (parsed.reasoning) reasoningOutput.value = parsed.reasoning
        output.value = parsed.text || text
        if (parsed.usage) usage.value = parsed.usage
        streamState.value = 'done'
      }
      return
    }

    const reader = response.body.getReader()
    const decoder = new window.TextDecoder()
    const parser = createSseParser()
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      const chunk = decoder.decode(value, { stream: true })
      const events = parser.push(chunk)
      for (const evt of events) {
        if (ttftMs.value === null) {
          ttftMs.value = Math.round(window.performance.now() - started)
        }
        if (evt.done) {
          streamState.value = 'done'
          continue
        }
        const parsed = parseChatChunk(evt.data)
        if (parsed.error) {
          errorMessage.value = parsed.error
          streamState.value = 'error'
        } else {
          if (parsed.reasoning) reasoningOutput.value += parsed.reasoning
          if (parsed.text) output.value += parsed.text
          if (parsed.usage) usage.value = parsed.usage
        }
      }
    }
    for (const evt of parser.flush()) {
      if (!evt.done) {
        const parsed = parseChatChunk(evt.data)
        if (parsed.reasoning) reasoningOutput.value += parsed.reasoning
        if (parsed.text) output.value += parsed.text
        if (parsed.usage) usage.value = parsed.usage
      }
    }
    if (streamState.value === 'streaming') streamState.value = 'done'
  } catch (failure) {
    if (failure instanceof window.DOMException && failure.name === 'AbortError') {
      streamState.value = 'cancelled'
    } else {
      streamState.value = 'error'
      errorMessage.value = failure instanceof Error ? failure.message : '请求失败'
    }
  } finally {
    elapsedMs.value = Math.round(window.performance.now() - started)
    if (activeController === controller) activeController = null
    running.value = false
    if (key && selectedRouteId.value && selectedModel.value) {
      void refreshQuota()
    }
  }
}

function cancel() {
  activeController?.abort()
}

function openLogs() {
  if (!traceId.value) return
  void router.push({ path: '/logs', query: { traceId: traceId.value } })
}

onBeforeUnmount(cancel)
</script>

<template>
  <div class="llm-playground">
    <section class="panel">
      <div class="form-grid">
        <div class="top-controls">
          <label class="field">
            <span>LLM 路由</span>
            <ElSelect v-model="selectedRouteId" placeholder="选择 LLM 路由" clearable>
              <ElOption
                v-for="route in llmRoutes"
                :key="route.routeId"
                :label="route.routeId"
                :value="route.routeId"
              />
            </ElSelect>
          </label>
          <label class="field">
            <span>模型</span>
            <ElSelect
              v-if="availableModels.length > 0"
              v-model="selectedModel"
              placeholder="选择模型"
            >
              <ElOption
                v-for="m in availableModels"
                :key="m.name"
                :label="m.name"
                :value="m.name"
              />
            </ElSelect>
            <ElInput v-else v-model="selectedModel" placeholder="输入模型名称" />
          </label>
          <label class="field">
            <span>思考强度</span>
            <ElSelect v-model="reasoningEffort" placeholder="默认不传">
              <ElOption label="默认不传" value="" />
              <ElOption label="none" value="none" />
              <ElOption label="low" value="low" />
              <ElOption label="medium" value="medium" />
              <ElOption label="high" value="high" />
            </ElSelect>
          </label>
          <label class="field">
            <span>最大输出 Token</span>
            <ElInputNumber v-model="maxTokens" :min="1" :max="32768" placeholder="默认" />
          </label>
          <div class="switch-field">
            <span>流式 (SSE)</span>
            <ElSwitch v-model="stream" />
          </div>
        </div>

        <div class="messages">
          <div class="row">
            <span class="field-label">消息列表</span>
            <ElButton link type="primary" @click="addMessage">添加消息</ElButton>
          </div>
          <div v-for="(msg, index) in messages" :key="index" class="message-row">
            <ElSelect v-model="msg.role" class="role-select" aria-label="消息角色">
              <ElOption value="system" label="system" />
              <ElOption value="user" label="user" />
              <ElOption value="assistant" label="assistant" />
            </ElSelect>
            <ElInput v-model="msg.content" type="textarea" :rows="2" placeholder="输入消息内容" />
            <ElButton
              link
              type="danger"
              :disabled="messages.length <= 1"
              @click="removeMessage(index)"
            >
              移除
            </ElButton>
          </div>
        </div>

        <div class="actions">
          <ElButton type="primary" :loading="running" @click="send">发送对话</ElButton>
          <ElButton v-if="running" type="warning" @click="cancel">取消流</ElButton>
          <ElButton :loading="quotaLoading" :disabled="!apiKey.trim()" @click="refreshQuota">
            刷新配额
          </ElButton>
        </div>
      </div>
    </section>

    <section class="panel result">
      <div class="summary">
        <ElTag v-if="httpStatus !== null" :type="httpStatus < 300 ? 'success' : 'danger'" size="small">
          {{ httpStatus }} {{ statusText }}
        </ElTag>
        <ElTag v-if="streamState === 'streaming'" type="info" size="small">流式输出中…</ElTag>
        <ElTag v-else-if="streamState === 'cancelled'" type="warning" size="small">已取消</ElTag>
        <ElTag v-else-if="streamState === 'done'" type="success" size="small">已完成</ElTag>
        <span v-if="ttftMs !== null" class="meta"
          >首事件延迟 <b>{{ ttftMs }} ms</b></span
        >
        <span v-if="elapsedMs !== null" class="meta"
          >总耗时 <b>{{ elapsedMs }} ms</b></span
        >
        <span v-if="traceId" class="meta">
          traceId <code>{{ traceId }}</code>
        </span>
        <ElButton v-if="traceId" link type="primary" @click="openLogs">查日志</ElButton>
      </div>

      <p v-if="errorMessage" class="error-text" role="alert">{{ errorMessage }}</p>
      <details v-if="reasoningOutput" class="reasoning-box" open>
        <summary>思考过程 (reasoning_content)</summary>
        <pre class="reasoning-output"><code>{{ reasoningOutput }}</code></pre>
      </details>
      <pre class="output"><code>{{ output || (running ? '等待首事件…' : '尚无输出') }}</code></pre>

      <div v-if="usage" class="usage">
        <span
          >Prompt <b>{{ usage.promptTokens }}</b></span
        >
        <span
          >Completion <b>{{ usage.completionTokens }}</b></span
        >
        <span v-if="usage.reasoningTokens !== undefined"
          >Reasoning <b>{{ usage.reasoningTokens }}</b></span
        >
        <span
          >Total <b>{{ usage.totalTokens }}</b></span
        >
      </div>
    </section>

    <section class="panel quota">
      <div class="row">
        <h2>当日配额与成本回显</h2>
        <span class="muted">浏览器本地计算 Key SHA-256，不向管理面传输明文 Key</span>
      </div>
      <p v-if="quotaError" class="error-text" role="alert">{{ quotaError }}</p>
      <div v-else-if="quota" class="quota-grid">
        <div>
          <span>维度</span><b>{{ quota.dimension }}</b>
        </div>
        <div>
          <span>上限 (Tokens)</span><b>{{ quota.limit }}</b>
        </div>
        <div>
          <span>已用 (Tokens)</span><b>{{ quota.used }}</b>
        </div>
        <div>
          <span>预占 (Tokens)</span><b>{{ quota.reserved }}</b>
        </div>
        <div>
          <span>余量 (Tokens)</span><b class="ok">{{ quota.remaining }}</b>
        </div>
        <div>
          <span>累计成本</span><b>{{ formatMicrounits(quota.costMicrounits) }}</b>
        </div>
      </div>
      <p v-else class="muted empty-quota">输入测试 API Key 并发送请求或点击「刷新配额」查看。</p>
    </section>
  </div>
</template>

<style scoped>
.llm-playground {
  display: grid;
  gap: 16px;
}
.form-grid {
  display: grid;
  gap: 14px;
}
.top-controls {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr)) auto;
  gap: 12px 16px;
  align-items: end;
}
.field {
  display: grid;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-secondary);
}
.field :deep(.el-input-number) {
  width: 100%;
}
.field-label {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-secondary);
}
.switch-field {
  display: flex;
  align-items: center;
  gap: 10px;
  height: var(--control-h);
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-secondary);
  white-space: nowrap;
}
.messages {
  display: grid;
  gap: 8px;
}
.message-row {
  display: grid;
  grid-template-columns: 112px minmax(0, 1fr) auto;
  gap: 8px;
  align-items: start;
}
.role-select {
  width: 112px;
}
.actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.summary {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 16px;
  align-items: center;
  min-height: 24px;
}
.meta {
  font-size: 12.5px;
  color: var(--muted);
}
.meta b,
.meta code {
  color: var(--ink);
}
.reasoning-box {
  margin: 12px 0 0;
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  border: 1px dashed var(--line);
  background: var(--surface-subtle);
  font-size: 12.5px;
  color: var(--muted);
}
.reasoning-box summary {
  cursor: pointer;
  font-weight: 500;
}
.reasoning-output {
  margin: 8px 0 0;
  max-height: 200px;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  color: var(--ink-secondary);
}
.output {
  margin: 12px 0 0;
  padding: 12px 14px;
  min-height: 112px;
  max-height: 360px;
  overflow: auto;
  border-radius: var(--radius-sm);
  border: 1px solid var(--line);
  background: var(--surface-subtle);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-size: 13px;
  line-height: 1.65;
  color: var(--ink);
}
.usage {
  margin-top: 12px;
  display: flex;
  gap: 20px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--muted);
}
.usage b {
  color: var(--ink);
  font-weight: 600;
}
.quota-grid {
  margin-top: 12px;
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(130px, 1fr));
  gap: 10px;
}
.quota-grid > div {
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--line);
  display: grid;
  gap: 4px;
}
.quota-grid span {
  font-size: 12px;
  color: var(--muted);
}
.quota-grid b {
  font-size: 16px;
  font-weight: 600;
  color: var(--ink);
}
.ok {
  color: var(--ok);
}
.empty-quota {
  margin: 12px 0 0;
}
.error-text {
  margin: 10px 0 0;
  color: var(--danger);
  font-size: 13px;
}
@media (max-width: 900px) {
  .top-controls {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 600px) {
  .top-controls {
    grid-template-columns: 1fr;
  }
}
</style>
