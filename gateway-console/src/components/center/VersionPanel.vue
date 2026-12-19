<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Refresh, View } from '@element-plus/icons-vue'

import ErrorState from '@/components/common/ErrorState.vue'
import DiffView from '@/components/center/DiffView.vue'
import { center, centerError, type Page, type Publication, type Version } from '@/api/center'
import {
  diffConfiguration,
  emptyConfiguration,
  type Configuration,
  type Preview,
} from '@/utils/configDiff'
import { formatTime } from '@/utils/format'

const props = defineProps<{ publication: Publication | null; reloadKey: number }>()
const emit = defineEmits<{
  edit: [versionId: string]
  audit: [versionId: string]
}>()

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

const compareTo = computed(() => props.publication?.confirmedVersion?.versionId)
const totalPages = computed(() => Math.max(1, Math.ceil((pageData.value?.total ?? 0) / pageSize)))
const detailChanges = computed(() => {
  if (!selectedPreview.value || !confirmedConfiguration.value) return []
  return diffConfiguration(confirmedConfiguration.value, selectedPreview.value)
})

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
}
table {
  width: 100%;
  border-collapse: collapse;
  white-space: nowrap;
}
th,
td {
  text-align: left;
  padding: 11px 10px;
  border-bottom: 1px solid var(--line);
  vertical-align: middle;
}
th {
  background: var(--canvas);
  font-size: 13px;
  color: var(--muted);
}
tbody tr:hover {
  background: #f8fbfc;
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
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 4px 9px;
  font-size: 13px;
}
.tag {
  display: inline-block;
  margin-left: 6px;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 600;
}
.tag.desired {
  background: #fff1d6;
  color: #8b5706;
}
.tag.confirmed {
  background: #dcf5ec;
  color: #07695f;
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
  padding: 10px 12px;
  background: var(--canvas);
  border-radius: 7px;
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
  font-size: 15px;
}
@media (max-width: 650px) {
  .panel-head {
    flex-wrap: wrap;
  }
}
</style>
