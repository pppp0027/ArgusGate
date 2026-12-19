<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Refresh } from '@element-plus/icons-vue'

import ErrorState from '@/components/common/ErrorState.vue'
import { center, centerError, type Audit, type Page, type Version } from '@/api/center'
import { formatTime } from '@/utils/format'

const props = defineProps<{
  reloadKey: number
  seed: { versionId: string; seq: number } | null
}>()

const actionLabels: Record<string, string> = {
  CREATE_DRAFT: '创建草稿',
  VALIDATE: '校验配置',
  PUBLISH_REQUESTED: '请求发布',
  PUBLISH_SUCCEEDED: '发布成功',
  PUBLISH_FAILED: '发布失败',
  PUBLISH_SUPERSEDED: '发布被替代',
  ROLLBACK_REQUESTED: '请求回滚',
  IMPORT_CURRENT: '导入当前配置',
  LOGIN: '登录',
  LOGOUT: '退出登录',
  SECURITY_REJECTED: '鉴权拒绝',
}
const resultLabels: Record<string, string> = {
  SUCCEEDED: '成功',
  REJECTED: '拒绝',
  FAILED: '失败',
  CONFLICT: '冲突',
}

const action = ref('')
const versionId = ref(props.seed?.versionId ?? '')
const page = ref(0)
const pageSize = 15
const data = ref<Page<Audit> | null>(null)
const loading = ref(false)
const error = ref('')
const versions = ref<Version[]>([])
let auditController: AbortController | undefined
let versionController: AbortController | undefined

const totalPages = computed(() => Math.max(1, Math.ceil((data.value?.total ?? 0) / pageSize)))
const versionMap = computed(() => new Map(versions.value.map((item) => [item.versionId, item])))
const unknownVersion = computed(
  () => versionId.value !== '' && !versionMap.value.has(versionId.value),
)

function resultLabel(result: string) {
  return resultLabels[result] ?? result
}

function versionName(id?: string | null) {
  if (!id) return '—'
  const version = versionMap.value.get(id)
  return version ? `v${version.versionNumber}` : id.slice(0, 8)
}

async function loadVersions() {
  versionController?.abort()
  const controller = new AbortController()
  versionController = controller
  try {
    const result = await center.versions(0, controller.signal, 100)
    if (!controller.signal.aborted) versions.value = result.items
  } catch {
    // The filter still accepts the current selection when the option list degrades.
  }
}

async function load(clear = false) {
  auditController?.abort()
  const controller = new AbortController()
  auditController = controller
  loading.value = true
  if (clear) data.value = null
  try {
    const result = await center.audit(page.value, action.value, versionId.value, controller.signal)
    if (controller.signal.aborted) return
    data.value = result
    error.value = ''
  } catch (failure) {
    if (controller.signal.aborted) return
    error.value = centerError(failure)
  } finally {
    if (auditController === controller) loading.value = false
  }
}

function applyFilter() {
  page.value = 0
  void load(true)
}

function changePage(next: number) {
  if (next < 0 || next >= totalPages.value || next === page.value) return
  page.value = next
  void load(true)
}

watch(
  () => props.reloadKey,
  () => {
    void load(false)
    void loadVersions()
  },
)

watch(
  () => props.seed?.seq,
  () => {
    versionId.value = props.seed?.versionId ?? ''
    page.value = 0
    void load(true)
  },
)

onMounted(() => {
  void loadVersions()
  void load()
})

onBeforeUnmount(() => {
  auditController?.abort()
  versionController?.abort()
})
</script>

<template>
  <section class="audit-panel">
    <div class="panel filters">
      <div>
        <h2>审计记录</h2>
        <p class="muted">按动作和版本筛选，共 {{ data?.total ?? 0 }} 条记录。</p>
      </div>
      <div class="filter-controls">
        <label>
          <span>动作</span>
          <select v-model="action" :disabled="loading" @change="applyFilter">
            <option value="">全部动作</option>
            <option v-for="(label, code) in actionLabels" :key="code" :value="code">
              {{ label }}（{{ code }}）
            </option>
          </select>
        </label>
        <label>
          <span>版本</span>
          <select v-model="versionId" :disabled="loading" @change="applyFilter">
            <option value="">全部版本</option>
            <option v-if="unknownVersion" :value="versionId">
              版本 {{ versionId.slice(0, 8) }}
            </option>
            <option v-for="version in versions" :key="version.versionId" :value="version.versionId">
              v{{ version.versionNumber }} · {{ version.changeReason }}
            </option>
          </select>
        </label>
        <button type="button" :disabled="loading" @click="load(false)">
          <el-icon><Refresh /></el-icon>{{ loading ? '读取中…' : '刷新' }}
        </button>
      </div>
    </div>

    <ErrorState v-if="error && !data" :message="error" @retry="load(true)" />
    <template v-else>
      <div v-if="error" class="notice danger" role="alert">
        {{ error }}（当前显示上次读取的记录）
        <button type="button" @click="load(true)">重试</button>
      </div>
      <div class="panel">
        <p v-if="!data && loading" role="status">正在读取审计记录…</p>
        <div v-else-if="data" class="scroll">
          <table>
            <thead>
              <tr>
                <th>时间</th>
                <th>动作</th>
                <th>结果</th>
                <th>版本</th>
                <th>来源版本</th>
                <th>操作者</th>
                <th>详情码</th>
                <th>请求 ID</th>
              </tr>
            </thead>
            <tbody>
              <tr v-if="!data.items.length">
                <td colspan="8" class="empty-cell">当前筛选条件下没有审计记录。</td>
              </tr>
              <tr v-for="event in data.items" :key="event.eventId">
                <td>{{ formatTime(event.occurredAt) }}</td>
                <td>
                  <strong>{{ actionLabels[event.action] ?? event.action }}</strong>
                  <small class="code-note">{{ event.action }}</small>
                </td>
                <td>
                  <span class="result" :class="event.result">
                    {{ resultLabel(event.result) }}
                  </span>
                </td>
                <td>{{ versionName(event.versionId) }}</td>
                <td>{{ versionName(event.sourceVersionId) }}</td>
                <td>{{ event.actor }}</td>
                <td>{{ event.detailCode ?? '—' }}</td>
                <td>
                  <code :title="event.requestId">{{ event.requestId.slice(0, 12) }}</code>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="data && data.total > pageSize" class="row pagination">
          <button type="button" :disabled="page === 0 || loading" @click="changePage(page - 1)">
            上一页
          </button>
          <span class="muted">第 {{ page + 1 }} / {{ totalPages }} 页</span>
          <button
            type="button"
            :disabled="page + 1 >= totalPages || loading"
            @click="changePage(page + 1)"
          >
            下一页
          </button>
        </div>
      </div>
    </template>
  </section>
</template>

<style scoped>
.audit-panel {
  display: grid;
  gap: 16px;
}
.filters {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}
.filters p {
  margin: 4px 0 0;
}
.filter-controls {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  flex-wrap: wrap;
}
.filter-controls label {
  display: grid;
  gap: 5px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-secondary);
}
.filter-controls select {
  max-width: 280px;
}
.scroll {
  overflow-x: auto;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
}
table {
  width: 100%;
  border-collapse: collapse;
  white-space: nowrap;
  font-size: 13px;
}
th,
td {
  text-align: left;
  padding: 10px 14px;
  border-bottom: 1px solid var(--line);
  vertical-align: top;
}
tbody tr:last-child td {
  border-bottom: 0;
}
th {
  background: var(--surface-subtle);
  font-size: 12px;
  font-weight: 600;
  color: var(--muted);
}
tbody tr:hover {
  background: var(--surface-subtle);
}
.code-note {
  display: block;
  color: var(--muted);
  font-size: 11px;
  font-family: var(--font-mono);
}
.empty-cell {
  text-align: center;
  color: var(--muted);
  padding: 28px 12px;
}
.result {
  display: inline-block;
  padding: 1px 7px;
  border-radius: 4px;
  font-size: 11.5px;
  font-weight: 600;
}
.result.SUCCEEDED {
  background: var(--ok-bg);
  color: var(--ok);
  border: 1px solid var(--ok-border);
}
.result.REJECTED {
  background: var(--warn-bg);
  color: var(--warn);
  border: 1px solid var(--warn-border);
}
.result.FAILED,
.result.CONFLICT {
  background: var(--danger-bg);
  color: var(--danger);
  border: 1px solid var(--danger-border);
}
.pagination {
  margin-top: 14px;
  justify-content: flex-end;
}
</style>
