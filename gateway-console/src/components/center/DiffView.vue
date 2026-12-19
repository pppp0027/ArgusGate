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
  border-radius: 999px;
  background: var(--canvas);
  border: 1px solid var(--line);
  font-size: 13px;
  color: var(--muted);
}
.diff-summary strong {
  color: var(--ink);
}
.empty {
  margin: 0;
  padding: 14px;
  border: 1px dashed var(--line);
  border-radius: 8px;
}
.change-list {
  display: grid;
  gap: 8px;
}
.change-item {
  border: 1px solid var(--line);
  border-radius: 8px;
  overflow: hidden;
}
.change-item header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  background: var(--canvas);
}
.kind {
  font-size: 12px;
  font-weight: 700;
  padding: 1px 7px;
  border-radius: 4px;
}
.kind.新增 {
  background: #dcf5ec;
  color: #07695f;
}
.kind.删除 {
  background: #fde8eb;
  color: #a52a40;
}
.kind.修改 {
  background: #fff1d6;
  color: #8b5706;
}
dl {
  margin: 0;
  padding: 8px 12px;
  display: grid;
  gap: 6px;
}
.field-change {
  display: grid;
  grid-template-columns: minmax(120px, 0.26fr) minmax(0, 1fr);
  gap: 10px;
  align-items: baseline;
}
dt,
dd {
  margin: 0;
  font-size: 13px;
  overflow-wrap: anywhere;
}
code {
  font-family: 'SFMono-Regular', Consolas, monospace;
  font-size: 12px;
}
.before {
  color: #a52a40;
  text-decoration: line-through;
  text-decoration-color: #dca0aa;
}
.after {
  color: #07695f;
}
.arrow {
  margin: 0 7px;
  color: var(--muted);
}
@media (max-width: 720px) {
  .field-change {
    grid-template-columns: 1fr;
    gap: 2px;
  }
}
</style>
