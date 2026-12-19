<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Refresh, View } from '@element-plus/icons-vue'

import ErrorState from '@/components/common/ErrorState.vue'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'
import DiffView from '@/components/center/DiffView.vue'
import {
  center,
  centerError,
  errorCode,
  errorStatus,
  newIdempotencyKey,
  type Page,
  type Publication,
  type Version,
} from '@/api/center'
import { useCenterStore } from '@/stores/center'
import {
  changeSummary,
  diffConfiguration,
  emptyConfiguration,
  type Change,
  type Configuration,
  type Preview,
} from '@/utils/configDiff'
import { formatTime } from '@/utils/format'

const props = defineProps<{ publication: Publication | null; reloadKey: number }>()
const emit = defineEmits<{
  edit: [versionId: string]
  audit: [versionId: string]
  changed: [message: string]
  refresh: []
  'open-publication': []
}>()

const store = useCenterStore()
const page = ref(0)
const pageSize = 10
const pageData = ref<Page<Version> | null>(null)
const loading = ref(false)
const error = ref('')
let versionController: AbortController | undefined
let detailController: AbortController | undefined

const selected = ref<Version | null>(null)
const selectedPreview = ref<Preview | null>(null)
const confirmedConfiguration = ref<Configuration | null>(null)
const detailLoading = ref(false)
const detailError = ref('')

const rollbackOpen = ref(false)
const rollbackTarget = ref<Version | null>(null)
const rollbackDesired = ref<Version | null>(null)
const rollbackConfirmed = ref<Version | null>(null)
const rollbackBlockingReason = ref<string | null>(null)
const rollbackRevision = ref<number | null>(null)
const rollbackReason = ref('')
const rollbackError = ref('')
const rollbackStale = ref(false)
const rollbackBusy = ref(false)
const rollbackKey = ref('')
const rollbackDiff = ref<Change[]>([])
const rollbackImpactLoading = ref(false)
const rollbackImpactError = ref('')
const resultMessage = ref('')
let rollbackImpactSequence = 0

const compareTo = computed(() => props.publication?.confirmedVersion?.versionId)
const totalPages = computed(() => Math.max(1, Math.ceil((pageData.value?.total ?? 0) / pageSize)))
const detailChanges = computed(() => {
  if (!selectedPreview.value || !confirmedConfiguration.value) return []
  return diffConfiguration(confirmedConfiguration.value, selectedPreview.value)
})
const rollbackSummary = computed(() => changeSummary(rollbackDiff.value))

function isDesired(version: Version) {
  return props.publication?.desiredVersion?.versionId === version.versionId
}

function isConfirmed(version: Version) {
  return props.publication?.confirmedVersion?.versionId === version.versionId
}

async function loadVersions(clear = false) {
  versionController?.abort()
  const controller = new AbortController()
  versionController = controller
  loading.value = true
  if (clear) pageData.value = null
  try {
    const result = await center.versions(page.value, controller.signal, pageSize)
    if (controller.signal.aborted) return
    pageData.value = result
    error.value = ''
  } catch (failure) {
    if (controller.signal.aborted) return
    error.value = centerError(failure)
  } finally {
    if (versionController === controller) loading.value = false
  }
}

async function loadDetail(version: Version) {
  detailController?.abort()
  const controller = new AbortController()
  detailController = controller
  detailLoading.value = true
  detailError.value = ''
  try {
    const confirmedId = compareTo.value
    const [current, confirmed] = await Promise.all([
      center.preview(version.versionId, confirmedId),
      confirmedId
        ? center.preview(confirmedId)
        : Promise.resolve({
            configuration: emptyConfiguration(),
            changedKeyIds: [],
          } satisfies Preview),
    ])
    if (controller.signal.aborted) return
    selectedPreview.value = current
    confirmedConfiguration.value = confirmed.configuration
  } catch (failure) {
    if (controller.signal.aborted) return
    selectedPreview.value = null
    confirmedConfiguration.value = null
    detailError.value = centerError(failure)
  } finally {
    if (detailController === controller) detailLoading.value = false
  }
}

function select(version: Version) {
  if (!selected.value || selected.value.versionId !== version.versionId) {
    selected.value = version
    selectedPreview.value = null
    confirmedConfiguration.value = null
    void loadDetail(version)
  } else {
    void loadDetail(version)
  }
}

function changePage(next: number) {
  if (next < 0 || next >= totalPages.value || next === page.value) return
  page.value = next
}

async function openRollback(version: Version) {
  if (!store.publication) await store.loadPublication()
  const publication = store.publication
  rollbackTarget.value = version
  rollbackDesired.value = publication?.desiredVersion ?? null
  rollbackConfirmed.value = publication?.confirmedVersion ?? null
  rollbackBlockingReason.value = publication?.blockingReason ?? null
  rollbackRevision.value = publication?.stateRevision ?? null
  rollbackReason.value = `回滚到 v${version.versionNumber}`
  rollbackError.value = publication
    ? ''
    : store.publicationError || '无法读取当前发布修订号，请先刷新发布状态'
  rollbackStale.value = false
  rollbackKey.value = newIdempotencyKey()
  rollbackDiff.value = []
  rollbackImpactError.value = ''
  rollbackImpactSequence++
  rollbackOpen.value = true
  if (rollbackRevision.value === null) {
    rollbackImpactLoading.value = false
    return
  }
  void loadRollbackImpact(version, rollbackConfirmed.value?.versionId)
}

async function loadRollbackImpact(target: Version, confirmedId?: string) {
  const sequence = ++rollbackImpactSequence
  rollbackImpactLoading.value = true
  rollbackImpactError.value = ''
  try {
    const [targetPreview, confirmedPreview] = await Promise.all([
      center.preview(target.versionId, confirmedId),
      confirmedId
        ? center.preview(confirmedId)
        : Promise.resolve({
            configuration: emptyConfiguration(),
            changedKeyIds: [],
          } satisfies Preview),
    ])
    if (sequence !== rollbackImpactSequence) return
    rollbackDiff.value = diffConfiguration(confirmedPreview.configuration, targetPreview)
  } catch (failure) {
    if (sequence !== rollbackImpactSequence) return
    rollbackDiff.value = []
    rollbackImpactError.value = centerError(failure)
  } finally {
    if (sequence === rollbackImpactSequence) rollbackImpactLoading.value = false
  }
}

async function confirmRollback() {
  const target = rollbackTarget.value
  if (!target || rollbackRevision.value === null) {
    rollbackError.value = '尚无可用的发布修订号，请先刷新发布状态'
    return
  }
  if (rollbackImpactLoading.value || rollbackImpactError.value) {
    rollbackError.value = '请先重新读取并核对回滚影响范围'
    return
  }
  const reason = rollbackReason.value.trim()
  if (!reason || reason.length > 200 || /\p{Cc}/u.test(reason)) {
    rollbackError.value = '请填写 1 到 200 个字符的回滚说明，且不含控制字符'
    return
  }
  rollbackBusy.value = true
  rollbackError.value = ''
  try {
    const accepted = await center.release(
      'rollback',
      target.versionId,
      rollbackRevision.value,
      reason,
      rollbackKey.value,
    )
    rollbackOpen.value = false
    rollbackStale.value = false
    resultMessage.value = `已接受回滚：已基于 v${target.versionNumber} 创建新版本 v${accepted.versionNumber}，发布修订号为 ${accepted.stateRevision}。`
    emit('changed', resultMessage.value)
  } catch (failure) {
    rollbackError.value = centerError(failure)
    rollbackStale.value = errorStatus(failure) === 409
    if (errorCode(failure) === 'IDEMPOTENCY_CONFLICT') rollbackKey.value = newIdempotencyKey()
  } finally {
    rollbackBusy.value = false
  }
}

function refreshAfterConflict() {
  rollbackOpen.value = false
  rollbackStale.value = false
  rollbackError.value = ''
  rollbackImpactSequence++
  rollbackImpactLoading.value = false
  emit('refresh')
}

function retryRollbackImpact() {
  if (rollbackTarget.value) {
    void loadRollbackImpact(rollbackTarget.value, rollbackConfirmed.value?.versionId)
  }
}

watch(
  () => props.reloadKey,
  () => void loadVersions(false),
)
watch(page, () => void loadVersions(true))
watch(compareTo, () => {
  if (selected.value) void loadDetail(selected.value)
})

onMounted(() => void loadVersions())
onBeforeUnmount(() => {
  versionController?.abort()
  detailController?.abort()
})
</script>

<template>
  <section class="center-panel">
    <div v-if="resultMessage" class="notice success" role="status">
      {{ resultMessage }}
      <button type="button" @click="$emit('open-publication')">查看发布状态</button>
    </div>
    <ErrorState v-if="error && !pageData" :message="error" @retry="loadVersions(true)" />
    <template v-else>
      <div v-if="error" class="notice danger" role="alert">
        {{ error }}（当前显示上次读取的列表）
        <button type="button" @click="loadVersions(true)">重试</button>
      </div>
      <div class="panel">
        <div class="row panel-head">
          <div>
            <h2>配置版本</h2>
            <p class="muted">
              共 {{ pageData?.total ?? 0 }} 个不可变版本。desired 是期望版本，confirmed 是 Nacos
              已确认版本。
            </p>
          </div>
          <button type="button" :disabled="loading" @click="loadVersions(false)">
            <el-icon><Refresh /></el-icon>{{ loading ? '读取中…' : '刷新列表' }}
          </button>
        </div>
        <p v-if="!pageData && loading" role="status">正在读取版本列表…</p>
        <div v-else-if="pageData" class="scroll">
          <table>
            <thead>
              <tr>
                <th>版本</th>
                <th>哈希前缀</th>
                <th>路由 / Key</th>
                <th>变更说明</th>
                <th>创建者</th>
                <th>创建时间</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-if="!pageData.items.length">
                <td colspan="8" class="empty-cell">
                  还没有版本。请先导入当前 Nacos 配置或在草稿编辑中创建。
                </td>
              </tr>
              <tr v-for="version in pageData.items" :key="version.versionId">
                <td>
                  <strong>v{{ version.versionNumber }}</strong>
                </td>
                <td>
                  <code :title="version.versionId">{{ version.contentSha256.slice(0, 10) }}</code>
                </td>
                <td>{{ version.routeCount }} / {{ version.keyCount }}</td>
                <td class="reason-cell">{{ version.changeReason }}</td>
                <td>{{ version.createdBy }}</td>
                <td>{{ formatTime(version.createdAt) }}</td>
                <td>
                  <span v-if="isDesired(version)" class="tag desired">desired 期望</span>
                  <span v-if="isConfirmed(version)" class="tag confirmed">confirmed 已确认</span>
                  <span v-if="!isDesired(version) && !isConfirmed(version)" class="muted">—</span>
                </td>
                <td class="actions">
                  <button type="button" @click="select(version)">
                    <el-icon><View /></el-icon>详情
                  </button>
                  <button
                    type="button"
                    :disabled="isConfirmed(version)"
                    :title="isConfirmed(version) ? '当前已确认版本无需回滚' : '回滚到此版本'"
                    @click="openRollback(version)"
                  >
                    回滚
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="pageData && pageData.total > pageSize" class="row pagination">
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

      <article v-if="selected" class="panel detail-panel">
        <div class="row panel-head">
          <div>
            <h2>
              版本详情 v{{ selected.versionNumber }}
              <span v-if="isDesired(selected)" class="tag desired">desired 期望</span>
              <span v-if="isConfirmed(selected)" class="tag confirmed">confirmed 已确认</span>
            </h2>
            <p class="muted">
              哈希 {{ selected.contentSha256.slice(0, 10) }} · {{ selected.routeCount }} 条路由 ·
              {{ selected.keyCount }} 个 Key · {{ selected.createdBy }} ·
              {{ formatTime(selected.createdAt) }}
            </p>
          </div>
          <div class="detail-actions">
            <button type="button" @click="$emit('edit', selected.versionId)">
              基于此版本建草稿
            </button>
            <button type="button" @click="$emit('audit', selected.versionId)">在审计中筛选</button>
          </div>
        </div>
        <p class="reason-line">
          <strong>变更说明</strong>
          {{ selected.changeReason }}
          <span v-if="selected.sourceVersionId" class="muted">
            · 来源版本 <code>{{ selected.sourceVersionId.slice(0, 8) }}</code>
          </span>
        </p>
        <div class="diff-heading">
          <h3>
            {{
              compareTo
                ? isConfirmed(selected)
                  ? '与当前确认版本的结构化 Diff'
                  : '与确认版本的结构化 Diff'
                : '尚无确认版本，与空配置对比'
            }}
          </h3>
          <span v-if="compareTo && publication?.confirmedVersion" class="muted">
            基准 v{{ publication.confirmedVersion.versionNumber }}
          </span>
        </div>
        <p v-if="detailLoading" role="status">正在计算结构化 Diff…</p>
        <div v-else-if="detailError" class="notice danger" role="alert">
          {{ detailError }}
          <button type="button" @click="loadDetail(selected)">重试</button>
        </div>
        <DiffView
          v-else-if="selectedPreview && confirmedConfiguration"
          :changes="detailChanges"
          :empty-text="isConfirmed(selected) ? '当前确认版本，没有差异' : '与确认版本一致'"
        />
      </article>
    </template>

    <ConfirmDialog
      v-model="rollbackOpen"
      :title="`确认回滚到 v${rollbackTarget?.versionNumber ?? ''}`"
      :confirm-text="rollbackStale ? '刷新状态' : '确认回滚'"
      :busy="rollbackBusy"
      :danger="!rollbackStale"
      :confirm-disabled="
        rollbackRevision === null ||
        (!rollbackStale && (rollbackImpactLoading || Boolean(rollbackImpactError)))
      "
      @confirm="rollbackStale ? refreshAfterConflict() : confirmRollback()"
    >
      <template v-if="rollbackTarget">
        <div v-if="rollbackError" class="notice danger" role="alert">
          {{ rollbackError }}
        </div>
        <dl class="confirm-grid">
          <div>
            <dt>目标版本</dt>
            <dd>v{{ rollbackTarget.versionNumber }} · {{ rollbackTarget.changeReason }}</dd>
          </div>
          <div>
            <dt>期望修订</dt>
            <dd>{{ rollbackRevision ?? '不可用' }}</dd>
          </div>
          <div>
            <dt>当前 desired</dt>
            <dd>
              {{ rollbackDesired ? `v${rollbackDesired.versionNumber}` : '暂无' }}
            </dd>
          </div>
          <div>
            <dt>当前 confirmed</dt>
            <dd>
              {{ rollbackConfirmed ? `v${rollbackConfirmed.versionNumber}` : '暂无' }}
            </dd>
          </div>
          <div>
            <dt>影响范围</dt>
            <dd>
              <template v-if="rollbackRevision === null">不可用</template>
              <template v-else-if="rollbackImpactLoading">正在计算…</template>
              <template v-else-if="rollbackImpactError">暂不可用</template>
              <template v-else>
                路由变化 {{ rollbackSummary.routes }} · Key 变化 {{ rollbackSummary.keys }}
              </template>
            </dd>
          </div>
        </dl>
        <p class="muted">
          回滚会复制目标版本内容并创建新的不可变版本，再经过完整发布流水线写入 Nacos。
        </p>
        <div v-if="rollbackBlockingReason" class="notice">
          当前存在前置任务阻塞：{{
            rollbackBlockingReason
          }}。回滚会被接受，但需等待阻塞解除后才会写入。
        </div>
        <div v-if="rollbackImpactError" class="notice danger" role="alert">
          {{ rollbackImpactError }}
          <button type="button" :disabled="rollbackImpactLoading" @click="retryRollbackImpact">
            重新读取影响范围
          </button>
        </div>
        <DiffView
          v-else-if="rollbackRevision !== null && !rollbackImpactLoading"
          :changes="rollbackDiff"
          empty-text="目标版本与当前确认版本一致"
        />
        <label class="field">
          <span>回滚说明</span>
          <input
            v-model="rollbackReason"
            type="text"
            maxlength="200"
            :disabled="rollbackBusy || rollbackStale"
            placeholder="说明为什么回滚"
          />
        </label>
        <p v-if="rollbackStale" class="muted">
          请刷新最新发布状态和版本列表，重新核对期望修订后再发起回滚。
        </p>
      </template>
    </ConfirmDialog>
  </section>
</template>

<style scoped>
.center-panel {
  display: grid;
  gap: 16px;
}
.panel-head {
  align-items: flex-start;
}
.panel-head p {
  margin: 4px 0 0;
}
.scroll {
  overflow-x: auto;
  margin-top: 14px;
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
  vertical-align: middle;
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
.reason-cell {
  white-space: normal;
  min-width: 160px;
  max-width: 280px;
}
.empty-cell {
  text-align: center;
  color: var(--muted);
  padding: 28px 12px;
}
.actions,
.detail-actions {
  display: flex;
  gap: 6px;
  align-items: center;
}
.actions button,
.detail-actions button {
  height: 28px;
  padding: 0 10px;
  font-size: 12.5px;
}
.tag {
  display: inline-block;
  margin-left: 6px;
  padding: 1px 7px;
  border-radius: 5px;
  font-size: 11.5px;
  font-weight: 600;
}
.tag.desired {
  background: var(--warn-bg);
  color: var(--warn);
  border: 1px solid var(--warn-border);
}
.tag.confirmed {
  background: var(--ok-bg);
  color: var(--ok);
  border: 1px solid var(--ok-border);
}
.pagination {
  margin-top: 14px;
  justify-content: flex-end;
}
.detail-panel {
  display: grid;
  gap: 14px;
}
.detail-panel h2 {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}
.reason-line {
  margin: 0;
  padding: 10px 14px;
  background: var(--surface-subtle);
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  font-size: 13px;
}
.reason-line strong {
  margin-right: 8px;
}
.diff-heading {
  display: flex;
  align-items: baseline;
  gap: 10px;
}
.diff-heading h3 {
  margin: 0;
  font-size: 13.5px;
}
.confirm-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  margin: 0;
}
.confirm-grid div {
  padding: 10px 12px;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
}
.confirm-grid dt {
  margin: 0 0 3px;
}
.confirm-grid dd {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  overflow-wrap: anywhere;
}
.field {
  display: grid;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-secondary);
}
.field input {
  font: inherit;
  font-size: 13px;
  width: 100%;
  height: var(--control-h);
  padding: 0 10px;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius-sm);
  color: var(--ink);
  background: var(--surface);
}
.field input:focus {
  outline: none;
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--focus-ring);
}
@media (max-width: 650px) {
  .confirm-grid {
    grid-template-columns: 1fr;
  }
  .panel-head {
    flex-wrap: wrap;
  }
}
</style>
