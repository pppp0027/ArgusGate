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
          <button type="button" aria-label="关闭弹窗" :disabled="busy" @click="close">×</button>
        </header>
        <div class="dialog-body">
          <slot />
        </div>
        <footer>
          <slot name="actions">
            <button type="button" :disabled="busy" @click="close">取消</button>
            <button
              type="button"
              :class="{ danger }"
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
  background: #0b1e2d99;
}
.dialog-panel {
  width: min(760px, 100%);
  max-height: min(88vh, 860px);
  display: flex;
  flex-direction: column;
  background: white;
  border: 1px solid var(--line);
  border-radius: 10px;
  box-shadow: 0 18px 60px #081b2d40;
  outline: none;
}
header,
footer {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 16px 22px;
}
header {
  justify-content: space-between;
  border-bottom: 1px solid var(--line);
}
header button {
  border: 0;
  font-size: 22px;
  line-height: 1;
  padding: 3px 8px;
}
.dialog-body {
  padding: 18px 22px;
  overflow: auto;
  display: grid;
  gap: 14px;
}
footer {
  justify-content: flex-end;
  border-top: 1px solid var(--line);
  background: var(--canvas);
  border-radius: 0 0 10px 10px;
}
footer button {
  min-width: 88px;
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
