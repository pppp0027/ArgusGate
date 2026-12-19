<script setup lang="ts">
import { computed } from 'vue'
import { Refresh } from '@element-plus/icons-vue'

import ErrorState from '@/components/common/ErrorState.vue'
import type { Publication, Task, Version } from '@/api/center'
import { useCenterStore } from '@/stores/center'
import { formatTime } from '@/utils/format'

const props = defineProps<{ publication: Publication | null }>()

const store = useCenterStore()

const statusLabels: Record<string, string> = {
  PENDING: '等待执行',
  PUBLISHING: '写入中',
  PUBLISHED: '已确认',
  FAILED: '失败',
  CONFLICT: '冲突',
  SUPERSEDED: '已被替代',
}

const errorLabels: Record<string, string> = {
  REMOTE_DRIFT: 'Nacos 内容与中心记录不一致（外部漂移）',
  REMOTE_CONFIGURATION_REMOVED: 'Nacos 配置已被外部删除',
  REMOTE_CONFIGURATION_INVALID: 'Nacos 中存在无法解析的外部内容',
  REMOTE_READ_FAILED: '读取 Nacos 失败',
  REMOTE_WRITE_FAILED: '写入 Nacos 失败',
  REMOTE_WRITE_REJECTED: 'Nacos 拒绝了写入',
  REMOTE_CAS_REJECTED: 'Nacos CAS 写入被并发修改拒绝',
  REMOTE_WRITE_NOT_APPLIED: 'Nacos 写入后回读未生效',
  SUPERSEDED: '任务已被更新的发布替代',
}

const blockingLabels: Record<string, string> = {
  PRECEDING_PUBLICATION_IN_PROGRESS: '前置发布任务仍在执行',
  PREDECESSOR_RESULT_UNKNOWN: '前置任务的远端写入结果未知',
}

const conflict = computed(() => {
  const value = props.publication
  return Boolean(
    value &&
    [value.task, value.activeTask, value.blockingTask].some((task) => task?.status === 'CONFLICT'),
  )
})

function statusText(status?: string | null) {
  if (!status) return '—'
  return statusLabels[status] ?? status
}

function errorText(code?: string | null) {
  if (!code) return '—'
  return errorLabels[code] ? `${errorLabels[code]}（${code}）` : code
}

function versionTitle(version: Version | null | undefined) {
  if (!version) return '暂无'
  return `v${version.versionNumber}`
}

function versionMeta(version: Version | null | undefined) {
  if (!version) return '尚未设置'
  return `${version.contentSha256.slice(0, 10)} · ${version.routeCount} 路由 / ${version.keyCount} Key · ${formatTime(version.createdAt)}`
}

function taskStatus(task: Task | null | undefined) {
  return statusText(task?.status)
}

function taskError(task: Task | null | undefined) {
  return errorText(task?.lastErrorCode)
}

function blockingDescription(reason: string) {
  return blockingLabels[reason] ?? reason
}

function guidance(publication: Publication) {
  if (conflict.value) {
    return '外部配置已漂移、移除或失效，中心不会强制覆盖。请先从已确认版本确认完整内容，在 Nacos 控制台恢复该完整内容，再使用最新修订号重新发布或回滚。'
  }
  if (publication.task?.status === 'FAILED') {
    return '发布任务失败。请先核对 Nacos 当前内容与中心审计，确认远端状态后再使用最新修订号重新发布或回滚。'
  }
  if (publication.task?.status === 'PENDING' || publication.task?.status === 'PUBLISHING') {
    return '后台发布工作器正在处理。状态以 confirmed 版本更新为准；网关实际应用情况请查看配置快照。'
  }
  if (publication.task?.status === 'PUBLISHED') {
    return 'Nacos 已回读确认。Nacos 确认不等于网关实例已应用，请在网关配置快照中核对加载版本。'
  }
  if (publication.task?.status === 'SUPERSEDED') {
    return '该任务已被更新的发布目标替代。请核对 desired 版本并查看最新任务。'
  }
  return '当前没有发布任务。创建草稿并发布后，这里会显示期望任务和实际执行任务。'
}
</script>

<template>
  <section class="publication-panel">
    <ErrorState
      v-if="!publication && store.publicationError"
      :message="store.publicationError"
      @retry="store.loadPublication()"
    />
    <p v-else-if="!publication" role="status">正在读取发布状态…</p>
    <template v-else>
      <div v-if="store.publicationError" class="notice danger" role="alert">
        {{ store.publicationError }}（当前显示上次读取状态，可能已过期）
        <button type="button" :disabled="store.publicationLoading" @click="store.loadPublication()">
          重试
        </button>
      </div>

      <section class="panel">
        <div class="row head-row">
          <div>
            <h2>发布坐标</h2>
            <p class="muted">
              状态修订 {{ publication.stateRevision }} · 最近更新
              {{ formatTime(publication.updatedAt) }} · {{ publication.updatedBy }}
            </p>
          </div>
          <button
            type="button"
            :disabled="store.publicationLoading"
            @click="store.loadPublication()"
          >
            <el-icon><Refresh /></el-icon>{{ store.publicationLoading ? '刷新中…' : '刷新状态' }}
          </button>
        </div>
        <div class="version-pair">
          <article class="version-card desired">
            <span class="label">desired 期望版本</span>
            <strong>{{ versionTitle(publication.desiredVersion) }}</strong>
            <p>{{ versionMeta(publication.desiredVersion) }}</p>
          </article>
          <div class="connector" aria-hidden="true">→</div>
          <article class="version-card confirmed">
            <span class="label">confirmed 已确认版本</span>
            <strong>{{ versionTitle(publication.confirmedVersion) }}</strong>
            <p>{{ versionMeta(publication.confirmedVersion) }}</p>
          </article>
        </div>
      </section>

      <div v-if="publication.blockingReason" class="notice" role="alert">
        <strong>发布阻塞：</strong>{{ blockingDescription(publication.blockingReason) }}
        <code>{{ publication.blockingReason }}</code>
      </div>

      <div class="tasks-grid">
        <article class="panel task-card">
          <div class="row">
            <h2>desired 任务</h2>
            <span class="task-status" :class="publication.task?.status ?? 'none'">
              {{ taskStatus(publication.task) }}
            </span>
          </div>
          <dl v-if="publication.task" class="task-grid">
            <div>
              <dt>任务 ID</dt>
              <dd>
                <code>{{ publication.task.taskId.slice(0, 8) }}</code>
              </dd>
            </div>
            <div>
              <dt>状态修订</dt>
              <dd>{{ publication.task.stateRevision }}</dd>
            </div>
            <div>
              <dt>尝试次数</dt>
              <dd>{{ publication.task.attemptCount }}</dd>
            </div>
            <div>
              <dt>错误码</dt>
              <dd>{{ taskError(publication.task) }}</dd>
            </div>
          </dl>
          <p v-else class="muted">尚无期望任务。</p>
        </article>

        <article class="panel task-card">
          <div class="row">
            <h2>active 任务</h2>
            <span class="task-status" :class="publication.activeTask?.status ?? 'none'">
              {{ taskStatus(publication.activeTask) }}
            </span>
          </div>
          <dl v-if="publication.activeTask" class="task-grid">
            <div>
              <dt>任务 ID</dt>
              <dd>
                <code>{{ publication.activeTask.taskId.slice(0, 8) }}</code>
              </dd>
            </div>
            <div>
              <dt>状态修订</dt>
              <dd>{{ publication.activeTask.stateRevision }}</dd>
            </div>
            <div>
              <dt>尝试次数</dt>
              <dd>{{ publication.activeTask.attemptCount }}</dd>
            </div>
            <div>
              <dt>错误码</dt>
              <dd>{{ taskError(publication.activeTask) }}</dd>
            </div>
          </dl>
          <p v-else class="muted">当前没有正在执行的发布任务。</p>
          <p
            v-if="
              publication.activeTask &&
              publication.task &&
              publication.activeTask.taskId === publication.task.taskId
            "
            class="muted same-task"
          >
            与 desired 任务相同。
          </p>
        </article>
      </div>

      <article v-if="publication.blockingTask" class="panel blocking-card">
        <div class="row">
          <h2>阻塞任务</h2>
          <span class="task-status" :class="publication.blockingTask.status">
            {{ taskStatus(publication.blockingTask) }}
          </span>
        </div>
        <dl class="task-grid">
          <div>
            <dt>任务 ID</dt>
            <dd>
              <code>{{ publication.blockingTask.taskId.slice(0, 8) }}</code>
            </dd>
          </div>
          <div>
            <dt>状态修订</dt>
            <dd>{{ publication.blockingTask.stateRevision }}</dd>
          </div>
          <div>
            <dt>尝试次数</dt>
            <dd>{{ publication.blockingTask.attemptCount }}</dd>
          </div>
          <div>
            <dt>错误码</dt>
            <dd>{{ errorText(publication.blockingTask.lastErrorCode) }}</dd>
          </div>
        </dl>
      </article>

      <article class="panel guidance-card" :class="{ conflict }">
        <h2>{{ conflict ? '漂移冲突与处理指引' : '处理指引' }}</h2>
        <p>{{ guidance(publication) }}</p>
        <p v-if="conflict" class="muted">
          恢复 Nacos 完整内容后，先刷新本页确认修订号，再重新发布或回滚。重复发布不会绕过漂移保护。
        </p>
        <RouterLink class="snapshot-link" to="/snapshot">查看网关配置快照</RouterLink>
      </article>
    </template>
  </section>
</template>

<style scoped>
.publication-panel {
  display: grid;
  gap: 16px;
}
.head-row {
  align-items: flex-start;
}
.head-row p {
  margin: 4px 0 0;
}
.version-pair {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr);
  align-items: center;
  gap: 12px;
  margin-top: 14px;
}
.version-card {
  display: grid;
  gap: 4px;
  padding: 14px 16px;
  border: 1px solid var(--line);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
}
.version-card.desired .label {
  color: var(--warn);
}
.version-card.confirmed .label {
  color: var(--ok);
}
.version-card .label {
  font-size: 12px;
  font-weight: 600;
}
.version-card strong {
  font-size: 20px;
  font-weight: 650;
  line-height: 1.3;
  color: var(--ink);
}
.version-card p {
  margin: 0;
  color: var(--muted);
  font-size: 12.5px;
  overflow-wrap: anywhere;
}
.connector {
  color: var(--subtle);
  font-size: 18px;
}
.tasks-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
}
.task-card,
.blocking-card,
.guidance-card {
  display: grid;
  gap: 12px;
}
.task-status {
  font-size: 12px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 5px;
  background: var(--surface-active);
  color: var(--muted);
}
.task-status.PUBLISHED {
  background: var(--ok-bg);
  color: var(--ok);
  border: 1px solid var(--ok-border);
}
.task-status.PUBLISHING,
.task-status.PENDING {
  background: var(--warn-bg);
  color: var(--warn);
  border: 1px solid var(--warn-border);
}
.task-status.FAILED,
.task-status.CONFLICT {
  background: var(--danger-bg);
  color: var(--danger);
  border: 1px solid var(--danger-border);
}
.task-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  margin: 0;
}
.task-grid div {
  padding: 8px 10px;
  background: var(--surface-subtle);
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
}
.task-grid dt {
  margin: 0 0 2px;
}
.task-grid dd {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  overflow-wrap: anywhere;
}
.same-task {
  margin: 0;
}
.guidance-card.conflict {
  border-color: var(--danger-border);
  background: var(--danger-bg);
}
.guidance-card p {
  margin: 0;
  max-width: 82ch;
  font-size: 13.5px;
  color: var(--ink-secondary);
}
.snapshot-link {
  width: fit-content;
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
  text-decoration: underline;
  text-underline-offset: 3px;
  text-decoration-color: var(--line-strong);
}
.snapshot-link:hover {
  text-decoration-color: var(--ink);
}
@media (max-width: 860px) {
  .version-pair {
    grid-template-columns: 1fr;
  }
  .connector {
    display: none;
  }
  .tasks-grid {
    grid-template-columns: 1fr;
  }
}
</style>
