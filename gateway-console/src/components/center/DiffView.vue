<script setup lang="ts">
import { computed } from 'vue'
import { changeSummary, type Change } from '@/utils/configDiff'

const props = withDefaults(defineProps<{ changes: Change[]; emptyText?: string }>(), {
  emptyText: '与基准版本一致',
})

const summary = computed(() => changeSummary(props.changes))
</script>

<template>
  <section class="diff-view">
    <div class="diff-summary" aria-label="变更摘要">
      <span
        >路由变化 <strong>{{ summary.routes }}</strong></span
      >
      <span
        >Key 变化 <strong>{{ summary.keys }}</strong></span
      >
      <span
        >总变化 <strong>{{ summary.total }}</strong></span
      >
    </div>
    <p v-if="!changes.length" class="muted empty">{{ emptyText }}</p>
    <div v-else class="change-list">
      <article v-for="change in changes" :key="change.group + change.id" class="change-item">
        <header>
          <span class="kind" :class="change.kind">{{ change.kind }}</span>
          <strong>{{ change.group }}</strong>
          <code>{{ change.id }}</code>
        </header>
        <dl v-if="change.fields.length">
          <div v-for="field in change.fields" :key="field.name" class="field-change">
            <dt>
              <code>{{ field.name }}</code>
            </dt>
            <dd>
              <span class="before">{{ field.before }}</span>
              <span class="arrow" aria-hidden="true">→</span>
              <span class="after">{{ field.after }}</span>
            </dd>
          </div>
        </dl>
      </article>
    </div>
  </section>
</template>

<style scoped>
.diff-view {
  display: grid;
  gap: 12px;
}
.diff-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.diff-summary span {
  padding: 4px 10px;
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--line);
  font-size: 12.5px;
  color: var(--muted);
}
.diff-summary strong {
  color: var(--ink);
  font-weight: 600;
}
.empty {
  margin: 0;
  padding: 14px;
  border: 1px dashed var(--line-strong);
  border-radius: var(--radius-sm);
}
.change-list {
  display: grid;
  gap: 8px;
}
.change-item {
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  overflow: hidden;
  background: var(--surface);
}
.change-item header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  background: var(--surface-subtle);
  border-bottom: 1px solid var(--line);
  font-size: 13px;
}
.kind {
  font-size: 11.5px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 4px;
}
.kind.新增 {
  background: var(--ok-bg);
  color: var(--ok);
  border: 1px solid var(--ok-border);
}
.kind.删除 {
  background: var(--danger-bg);
  color: var(--danger);
  border: 1px solid var(--danger-border);
}
.kind.修改 {
  background: var(--warn-bg);
  color: var(--warn);
  border: 1px solid var(--warn-border);
}
dl {
  margin: 0;
  padding: 10px 12px;
  display: grid;
  gap: 6px;
}
.field-change {
  display: grid;
  grid-template-columns: minmax(120px, 0.28fr) minmax(0, 1fr);
  gap: 10px;
  align-items: baseline;
}
dt,
dd {
  margin: 0;
  font-size: 12.5px;
  font-weight: 400;
  letter-spacing: 0;
  overflow-wrap: anywhere;
}
code {
  font-family: var(--font-mono);
  font-size: 12px;
}
.before {
  color: var(--danger);
  text-decoration: line-through;
  text-decoration-color: var(--danger-border);
}
.after {
  color: var(--ok);
  font-weight: 500;
}
.arrow {
  margin: 0 7px;
  color: var(--subtle);
}
@media (max-width: 720px) {
  .field-change {
    grid-template-columns: 1fr;
    gap: 2px;
  }
}
</style>
