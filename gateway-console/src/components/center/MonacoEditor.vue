<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as monaco from 'monaco-editor/esm/vs/editor/editor.api'
import 'monaco-editor/esm/vs/language/json/monaco.contribution'
import editorWorker from 'monaco-editor/esm/vs/editor/editor.worker?worker'
import jsonWorker from 'monaco-editor/esm/vs/language/json/json.worker?worker'

import { locateField } from '@/utils/jsonField'

const props = withDefaults(defineProps<{ modelValue: string; readOnly?: boolean }>(), {
  readOnly: false,
})
const emit = defineEmits<{ 'update:modelValue': [value: string]; change: [value: string] }>()

self.MonacoEnvironment = {
  getWorker(_moduleId: string, label: string) {
    if (label === 'json') return new jsonWorker()
    return new editorWorker()
  },
}

const host = ref<HTMLDivElement>()
let editor: monaco.editor.IStandaloneCodeEditor | undefined
let applyingExternalValue = false

function clearMarkers() {
  if (editor) monaco.editor.setModelMarkers(editor.getModel()!, 'argusgate', [])
}

function markRange(offset: number, length: number, message: string) {
  if (!editor) return false
  const model = editor.getModel()
  if (!model) return false
  const start = model.getPositionAt(Math.max(0, offset))
  const end = model.getPositionAt(Math.max(offset + 1, offset + length))
  monaco.editor.setModelMarkers(model, 'argusgate', [
    {
      severity: monaco.MarkerSeverity.Error,
      message,
      startLineNumber: start.lineNumber,
      startColumn: start.column,
      endLineNumber: end.lineNumber,
      endColumn: end.column,
    },
  ])
  editor.setSelection({
    startLineNumber: start.lineNumber,
    startColumn: start.column,
    endLineNumber: end.lineNumber,
    endColumn: end.column,
  })
  editor.revealPositionInCenterIfOutsideViewport(start)
  editor.focus()
  return true
}

function markField(field: string, message: string) {
  if (!editor) return false
  const range = locateField(editor.getValue(), field)
  if (!range) return markRange(0, 1, message)
  return markRange(range.offset, range.length, message)
}

function markOffset(offset: number, length: number, message: string) {
  return markRange(offset, length, message)
}

defineExpose({ markField, markOffset, clearMarkers, focus: () => editor?.focus() })

onMounted(() => {
  if (!host.value) return
  editor = monaco.editor.create(host.value, {
    value: props.modelValue,
    language: 'json',
    theme: 'vs',
    readOnly: props.readOnly,
    automaticLayout: true,
    ariaLabel: '配置 JSON 编辑器',
    minimap: { enabled: false },
    scrollBeyondLastLine: false,
    fontSize: 13,
    lineHeight: 21,
    tabSize: 2,
    wordWrap: 'on',
    renderLineHighlight: 'line',
    fixedOverflowWidgets: true,
    padding: { top: 12, bottom: 12 },
  })
  editor.onDidChangeModelContent(() => {
    clearMarkers()
    const value = editor!.getValue()
    if (applyingExternalValue) return
    emit('update:modelValue', value)
    emit('change', value)
  })
})

watch(
  () => props.modelValue,
  (value) => {
    if (!editor || editor.getValue() === value) return
    applyingExternalValue = true
    editor.setValue(value)
    applyingExternalValue = false
    clearMarkers()
  },
)

watch(
  () => props.readOnly,
  (readOnly) => editor?.updateOptions({ readOnly }),
)

onBeforeUnmount(() => {
  editor?.dispose()
  editor = undefined
})
</script>

<template>
  <div ref="host" class="editor-host" />
</template>

<style scoped>
.editor-host {
  width: 100%;
  height: 430px;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  overflow: hidden;
  background: var(--surface);
}
</style>
