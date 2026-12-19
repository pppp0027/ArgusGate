<script setup lang="ts">
import { onBeforeUnmount, watch } from 'vue'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    title: string
    confirmText?: string
    busy?: boolean
    confirmDisabled?: boolean
    danger?: boolean
  }>(),
  { confirmText: '确认', busy: false, confirmDisabled: false, danger: false },
)

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  confirm: []
}>()

function close() {
  if (!props.busy) emit('update:modelValue', false)
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') close()
}

watch(
  () => props.modelValue,
  (open) => {
    if (open) window.addEventListener('keydown', onKeydown)
    else window.removeEventListener('keydown', onKeydown)
  },
  { immediate: true },
)

onBeforeUnmount(() => window.removeEventListener('keydown', onKeydown))
</script>

<template>
  <Teleport to="body">
    <div v-if="modelValue" class="dialog-backdrop" @click.self="close">
      <section
        class="dialog-panel"
        role="dialog"
        aria-modal="true"
        :aria-label="title"
        tabindex="-1"
      >
        <header>
          <h2>{{ title }}</h2>
          <button type="button" class="close-btn" aria-label="关闭弹窗" :disabled="busy" @click="close">
            ×
          </button>
        </header>
        <div class="dialog-body">
          <slot />
        </div>
        <footer>
          <slot name="actions">
            <button type="button" :disabled="busy" @click="close">取消</button>
            <button
              type="button"
              :class="danger ? 'danger' : 'primary'"
              :disabled="busy || confirmDisabled"
              @click="emit('confirm')"
            >
              {{ busy ? '处理中…' : confirmText }}
            </button>
          </slot>
        </footer>
      </section>
    </div>
  </Teleport>
</template>

<style scoped>
.dialog-backdrop {
  position: fixed;
  inset: 0;
  z-index: 1000;
  display: grid;
  place-items: center;
  padding: 24px;
  background: rgba(17, 24, 39, 0.45);
  backdrop-filter: blur(2px);
}
.dialog-panel {
  width: min(720px, 100%);
  max-height: min(88vh, 840px);
  display: flex;
  flex-direction: column;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-pop);
  outline: none;
}
header,
footer {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 14px 20px;
}
header {
  justify-content: space-between;
  border-bottom: 1px solid var(--line);
}
.close-btn {
  width: 28px;
  height: 28px;
  padding: 0;
  border: 1px solid transparent;
  background: transparent;
  box-shadow: none;
  color: var(--muted);
  font-size: 18px;
  line-height: 1;
}
.close-btn:hover:not(:disabled) {
  background: var(--surface-hover);
  border-color: transparent;
  color: var(--ink);
}
.dialog-body {
  padding: 18px 20px;
  overflow: auto;
  display: grid;
  gap: 14px;
}
footer {
  justify-content: flex-end;
  border-top: 1px solid var(--line);
  background: var(--surface-subtle);
  border-radius: 0 0 var(--radius-lg) var(--radius-lg);
}
footer button {
  min-width: 84px;
}
@media (max-width: 640px) {
  .dialog-backdrop {
    padding: 10px;
  }
  .dialog-panel {
    max-height: 94vh;
  }
}
</style>
