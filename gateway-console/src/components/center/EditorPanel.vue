<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Check, Lock, Refresh, Upload } from '@element-plus/icons-vue'

import ErrorState from '@/components/common/ErrorState.vue'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'
import DiffView from '@/components/center/DiffView.vue'
import MonacoEditor from '@/components/center/MonacoEditor.vue'
import {
  center,
  centerError,
  errorCode,
  errorField,
  errorStatus,
  newIdempotencyKey,
  type Draft,
  type Publication,
  type ValidationDraft,
  type Version,
} from '@/api/center'
import { useCenterStore } from '@/stores/center'
import {
  changeSummary,
  diffConfiguration,
  editorText,
  emptyConfiguration,
  parsedKeyIds,
  type Change,
  type Configuration,
  type Entry,
  type Preview,
} from '@/utils/configDiff'
import { configEntries, hasInlineKeyHash, parseDraft, fieldToPath } from '@/utils/jsonField'

const props = defineProps<{
  publication: Publication | null
  reloadKey: number
  seed: { versionId: string; seq: number } | null
}>()
const emit = defineEmits<{
  changed: [message: string]
  refresh: []
  'open-publication': []
}>()

const store = useCenterStore()
const editorRef = ref<InstanceType<typeof MonacoEditor> | null>(null)
const reasonInput = ref<HTMLInputElement | null>(null)

const versionOptions = ref<Version[]>([])
let optionsController: AbortController | undefined
let baseSequence = 0

const initializing = ref(true)
const initialError = ref('')
const baseline = ref<Configuration | null>(null)
const baseId = ref('')
const selectedBase = ref('')
const text = ref('')
const loadedText = ref('')
const reason = ref('')
const loadedReason = ref('')
const loadingBase = ref(false)
const baseError = ref('')
const working = ref<'validate' | 'save' | 'publish-prep' | ''>('')
const actionError = ref('')
const actionMessage = ref('')
const fieldError = ref('')
const hashInputs = ref<Record<string, string>>({})
const hashErrors = ref<Record<number, string>>({})

const validationResult = ref<Preview | null>(null)
const validationDiff = ref<Change[]>([])
const confirmedConfig = ref<Configuration | null>(null)

const savedVersion = ref<Version | null>(null)
const savedEditorText = ref('')
const savedReason = ref('')

const discardOpen = ref(false)
const pendingBaseId = ref('')

const publishOpen = ref(false)
const publishTarget = ref<Version | null>(null)
const publishConfirmed = ref<Version | null>(null)
const publishRevision = ref<number | null>(null)
const publishReason = ref('')
const publishDiff = ref<Change[]>([])
const publishKey = ref('')
const publishError = ref('')
const publishReasonError = ref('')
const publishStale = ref(false)
const publishing = ref(false)

const saveKeys = new Map<string, string>()

const parsed = computed(() => parseDraft(text.value))

const keyRows = computed(() => {
  if (!parsed.value.configuration) return []
  const existing = new Set(parsedKeyIds(baseline.value))
  return configEntries(parsed.value.configuration, 'api-keys').map((entry, index) => {
    const keyId = typeof entry['key-id'] === 'string' ? entry['key-id'] : ''
    return {
      index,
      keyId,
      existing: keyId !== '' && existing.has(keyId),
      hash: keyId ? (hashInputs.value[keyId] ?? '') : '',
    }
  })
})

const hasUnsaved = computed(() => {
  if (!baseline.value) return false
  return (
    text.value !== loadedText.value ||
    reason.value !== loadedReason.value ||
    Object.values(hashInputs.value).some((value) => value.trim() !== '')
  )
})

const savedDirty = computed(() => {
  if (!savedVersion.value) return false
  return (
    text.value !== savedEditorText.value ||
    reason.value !== savedReason.value ||
    Object.values(hashInputs.value).some((value) => value.trim() !== '')
  )
})

const publishSummary = computed(() => changeSummary(publishDiff.value))

function versionLabel(version: Version) {
  return `v${version.versionNumber} · ${version.changeReason}`
}

function mergeVersionOption(version: Version) {
  const without = versionOptions.value.filter((item) => item.versionId !== version.versionId)
  versionOptions.value = [...without, version].sort((a, b) => b.versionNumber - a.versionNumber)
}

async function fetchVersionOptions() {
  optionsController?.abort()
  const controller = new AbortController()
  optionsController = controller
  const page = await center.versions(0, controller.signal, 50)
  if (controller.signal.aborted) return
  const merged = [...page.items]
  for (const extra of [
    store.publication?.confirmedVersion,
    store.publication?.desiredVersion,
    savedVersion.value,
  ]) {
    if (extra && !merged.some((item) => item.versionId === extra.versionId)) merged.push(extra)
  }
  versionOptions.value = merged.sort((a, b) => b.versionNumber - a.versionNumber)
}

async function refreshVersionOptions() {
  try {
    await fetchVersionOptions()
  } catch {
    // Keep the existing base selector when a background refresh fails.
  }
}

async function loadBase(versionId: string) {
  const sequence = ++baseSequence
  loadingBase.value = true
  baseError.value = ''
  try {
    const preview: Preview = versionId
      ? await center.preview(versionId)
      : { configuration: emptyConfiguration(), changedKeyIds: [] }
    if (sequence !== baseSequence) return
    baseline.value = preview.configuration
    baseId.value = versionId
    selectedBase.value = versionId
    const nextText = editorText(preview.configuration)
    text.value = nextText
    loadedText.value = nextText
    reason.value = ''
    loadedReason.value = ''
    hashInputs.value = {}
    hashErrors.value = {}
    fieldError.value = ''
    validationResult.value = null
    validationDiff.value = []
    confirmedConfig.value = null
    savedVersion.value = null
    savedEditorText.value = ''
    savedReason.value = ''
    actionError.value = ''
    actionMessage.value = ''
    saveKeys.clear()
    await nextTick()
    editorRef.value?.clearMarkers()
  } catch (failure) {
    if (sequence !== baseSequence) return
    baseError.value = centerError(failure)
    throw failure
  } finally {
    if (sequence === baseSequence) loadingBase.value = false
  }
}

async function initialize() {
  initializing.value = true
  initialError.value = ''
  try {
    if (!store.publication) await store.loadPublication()
    await fetchVersionOptions()
    const preferred =
      store.publication?.confirmedVersion?.versionId ?? versionOptions.value[0]?.versionId ?? ''
    await loadBase(preferred)
  } catch (failure) {
    initialError.value = centerError(failure)
  } finally {
    initializing.value = false
  }
}

function requestBaseChange(versionId: string) {
  if (versionId === baseId.value && !hasUnsaved.value) {
    selectedBase.value = baseId.value
    return
  }
  if (hasUnsaved.value) {
    pendingBaseId.value = versionId
    selectedBase.value = baseId.value
    discardOpen.value = true
    return
  }
  void loadBase(versionId).catch(() => undefined)
}

function onBaseSelect(event: Event) {
  const target = event.target as HTMLSelectElement
  requestBaseChange(target.value)
}

function confirmDiscard() {
  discardOpen.value = false
  selectedBase.value = pendingBaseId.value
  void loadBase(pendingBaseId.value).catch(() => undefined)
}

function setHash(keyId: string, value: string) {
  hashInputs.value = { ...hashInputs.value, [keyId]: value }
}

function clearHash(keyId: string) {
  hashInputs.value = { ...hashInputs.value, [keyId]: '' }
}

function applyFieldError(field: string, message: string) {
  fieldError.value = message
  const path = fieldToPath(field)
  if (path && path[0] === 'api-keys' && typeof path[1] === 'number' && path[2] === 'key-hash') {
    const index = path[1]
    hashErrors.value = { ...hashErrors.value, [index]: message }
    nextTick(() => {
      editorRef.value?.markField(`$.api-keys[${index}]`, message)
      const input = document.getElementById(`key-hash-${index}`) as HTMLInputElement | null
      input?.focus()
    })
    return
  }
  nextTick(() => editorRef.value?.markField(field, message))
}

function applyFailure(failure: unknown) {
  const field = errorField(failure)
  const message = centerError(failure)
  actionError.value = message
  if (field) applyFieldError(field, message)
}

function buildPayload(requireReason = true): Draft | null {
  actionError.value = ''
  fieldError.value = ''
  hashErrors.value = {}
  editorRef.value?.clearMarkers()
  const current = parsed.value
  if (current.error || !current.configuration) {
    actionError.value = current.error || '配置必须是 JSON 对象'
    editorRef.value?.markOffset(current.offset ?? 0, 1, actionError.value)
    return null
  }
  if (hasInlineKeyHash(current.configuration)) {
    const message = '请从 JSON 中移除 key-hash，在右侧 Key 哈希输入框粘贴新哈希'
    actionError.value = message
    applyFieldError('$.api-keys', message)
    return null
  }
  const configuration = structuredClone(current.configuration)
  const entries = configEntries(configuration, 'api-keys')
  for (let index = 0; index < entries.length; index++) {
    const entry = entries[index]
    const keyId = typeof entry['key-id'] === 'string' ? entry['key-id'] : ''
    const pasted = keyId ? (hashInputs.value[keyId] ?? '').trim() : ''
    if (!pasted) continue
    if (!/^[0-9a-f]{64}$/.test(pasted)) {
      const message = '请粘贴 64 位小写十六进制的新哈希'
      hashErrors.value = { ...hashErrors.value, [index]: message }
      actionError.value = `Key #${index + 1} 的哈希格式无效`
      fieldError.value = `$.api-keys[${index}].key-hash`
      nextTick(() => {
        editorRef.value?.markField(`$.api-keys[${index}]`, message)
        const input = document.getElementById(`key-hash-${index}`) as HTMLInputElement | null
        input?.focus()
      })
      return null
    }
    entry['key-hash'] = pasted
  }
  const changeReason = reason.value.trim()
  if (
    requireReason &&
    (!changeReason || changeReason.length > 200 || /\p{Cc}/u.test(changeReason))
  ) {
    actionError.value = '请填写 1 到 200 个字符的变更说明，且不含控制字符'
    fieldError.value = '$.changeReason'
    reasonInput.value?.focus()
    return null
  }
  return { configuration, changeReason }
}

async function confirmedBaseline(compareId?: string) {
  if (!compareId) return emptyConfiguration()
  const preview = await center.preview(compareId)
  return preview.configuration
}

async function validateDraft() {
  const draft = buildPayload(false)
  if (!draft) return
  const submittedText = text.value
  const submittedReason = reason.value
  const submittedHashes = JSON.stringify(hashInputs.value)
  working.value = 'validate'
  actionMessage.value = ''
  try {
    const compareId = store.publication?.confirmedVersion?.versionId
    const result = await center.validateDraft(
      draft as ValidationDraft,
      baseId.value || undefined,
      compareId,
    )
    const before = await confirmedBaseline(compareId)
    if (
      text.value !== submittedText ||
      reason.value !== submittedReason ||
      JSON.stringify(hashInputs.value) !== submittedHashes
    ) {
      return
    }
    confirmedConfig.value = before
    validationResult.value = result
    validationDiff.value = diffConfiguration(before, result)
    const summary = changeSummary(validationDiff.value)
    actionMessage.value = `校验通过：路由变化 ${summary.routes}，Key 变化 ${summary.keys}。可以保存草稿。`
  } catch (failure) {
    validationResult.value = null
    validationDiff.value = []
    applyFailure(failure)
  } finally {
    working.value = ''
  }
}

function sanitized(configuration: Configuration) {
  const copy = structuredClone(configuration)
  for (const entry of configEntries(copy, 'api-keys')) {
    delete (entry as Entry)['key-hash']
  }
  return copy
}

async function saveDraft() {
  const draft = buildPayload(true)
  if (!draft) return
  const submittedText = text.value
  const submittedReason = reason.value
  working.value = 'save'
  actionMessage.value = ''
  const signature = JSON.stringify({ base: baseId.value, draft })
  let key = saveKeys.get(signature)
  if (!key) {
    key = newIdempotencyKey()
    saveKeys.set(signature, key)
  }
  try {
    const version = await center.save(draft, key, baseId.value || undefined)
    saveKeys.delete(signature)
    savedVersion.value = version
    savedEditorText.value = submittedText
    savedReason.value = submittedReason
    hashInputs.value = {}
    hashErrors.value = {}
    baseline.value = sanitized(draft.configuration)
    baseId.value = version.versionId
    selectedBase.value = version.versionId
    loadedText.value = submittedText
    loadedReason.value = submittedReason
    mergeVersionOption(version)
    actionMessage.value = `草稿已保存为 v${version.versionNumber}，可继续编辑或发布。`
    fieldError.value = ''
    emit('changed', actionMessage.value)
  } catch (failure) {
    applyFailure(failure)
    if (errorCode(failure) === 'IDEMPOTENCY_CONFLICT') saveKeys.delete(signature)
  } finally {
    working.value = ''
  }
}

async function openPublishDialog() {
  if (!savedVersion.value) {
    actionError.value = '请先保存草稿，再打开发布确认'
    return
  }
  if (savedDirty.value) {
    actionError.value = '保存后草稿又有修改，请先重新保存草稿'
    return
  }
  actionError.value = ''
  actionMessage.value = ''
  working.value = 'publish-prep'
  try {
    if (!store.publication) await store.loadPublication()
    const snapshot = store.publication
    const revision = snapshot?.stateRevision
    if (revision === undefined) {
      actionError.value = '无法读取当前发布修订号，请先刷新发布状态'
      return
    }
    const confirmedVersion = snapshot?.confirmedVersion ?? null
    const confirmedId = confirmedVersion?.versionId
    const [targetPreview, confirmedPreview] = await Promise.all([
      center.preview(savedVersion.value.versionId, confirmedId),
      confirmedId
        ? center.preview(confirmedId)
        : Promise.resolve({
            configuration: emptyConfiguration(),
            changedKeyIds: [],
          } satisfies Preview),
    ])
    publishTarget.value = savedVersion.value
    publishConfirmed.value = confirmedVersion
    publishRevision.value = revision
    publishReason.value = reason.value.trim() || savedVersion.value.changeReason
    publishDiff.value = diffConfiguration(confirmedPreview.configuration, targetPreview)
    publishKey.value = newIdempotencyKey()
    publishError.value = ''
    publishReasonError.value = ''
    publishStale.value = false
    publishOpen.value = true
  } catch (failure) {
    actionError.value = centerError(failure)
  } finally {
    working.value = ''
  }
}

async function confirmPublish() {
  const target = publishTarget.value
  if (!target || publishRevision.value === null) return
  const changeReason = publishReason.value.trim()
  if (!changeReason || changeReason.length > 200 || /\p{Cc}/u.test(changeReason)) {
    publishReasonError.value = '请填写 1 到 200 个字符的发布说明，且不含控制字符'
    return
  }
  publishReasonError.value = ''
  publishError.value = ''
  publishing.value = true
  try {
    const accepted = await center.release(
      'publish',
      target.versionId,
      publishRevision.value,
      changeReason,
      publishKey.value,
    )
    publishOpen.value = false
    publishStale.value = false
    actionMessage.value = accepted.unchanged
      ? `v${target.versionNumber} 已与确认版本一致，未重复写入 Nacos。`
      : `已接受发布 v${target.versionNumber}，状态修订号 ${accepted.stateRevision}。请在发布状态查看进度。`
    emit('changed', actionMessage.value)
  } catch (failure) {
    publishError.value = centerError(failure)
    publishStale.value = errorStatus(failure) === 409
    if (publishStale.value && errorCode(failure) === 'REVISION_CONFLICT') {
      publishError.value =
        '期望修订已过期（409）。请刷新发布状态和版本列表，重新核对差异后再确认发布。'
    } else if (publishStale.value) {
      publishError.value += ' 请刷新状态后重新核对。'
    }
    if (errorCode(failure) === 'IDEMPOTENCY_CONFLICT') publishKey.value = newIdempotencyKey()
  } finally {
    publishing.value = false
  }
}

function refreshAfterStale() {
  publishOpen.value = false
  publishStale.value = false
  publishError.value = ''
  publishKey.value = newIdempotencyKey()
  emit('refresh')
}

watch(
  [text, reason, () => keyRows.value.map((row) => `${row.keyId}:${row.hash}`).join('|')],
  () => {
    if (working.value) return
    actionError.value = ''
    fieldError.value = ''
    hashErrors.value = {}
    validationResult.value = null
    validationDiff.value = []
    confirmedConfig.value = null
  },
)

watch(
  () => props.seed?.seq,
  () => {
    if (props.seed?.versionId) requestBaseChange(props.seed.versionId)
  },
)

watch(
  () => props.reloadKey,
  () => void refreshVersionOptions(),
)

onMounted(() => void initialize())
onBeforeUnmount(() => optionsController?.abort())
</script>

<template>
  <section class="editor-panel">
    <ErrorState v-if="initialError" :message="initialError" @retry="initialize" />
    <p v-else-if="initializing" role="status">正在读取基准配置…</p>
    <template v-else>
      <div v-if="baseError" class="notice danger" role="alert">
        {{ baseError }}
        <button type="button" @click="loadBase(baseId).catch(() => undefined)">重试</button>
      </div>
      <div class="panel toolbar-panel">
        <div class="toolbar-row">
          <div class="base-control">
            <label for="draft-base">基准版本</label>
            <select
              id="draft-base"
              :value="selectedBase"
              :disabled="loadingBase || working !== ''"
              @change="onBaseSelect"
            >
              <option value="">空白配置</option>
              <option
                v-if="baseId && !versionOptions.some((item) => item.versionId === baseId)"
                :value="baseId"
              >
                版本 {{ baseId.slice(0, 8) }}
              </option>
              <option
                v-for="version in versionOptions"
                :key="version.versionId"
                :value="version.versionId"
              >
                {{ versionLabel(version) }}
              </option>
            </select>
            <span v-if="hasUnsaved" class="dirty-note">有未保存修改</span>
          </div>
          <div class="publish-control">
            <span v-if="savedVersion" class="saved-badge">
              已保存 v{{ savedVersion.versionNumber }}
              <template v-if="savedDirty"> · 内容有修改</template>
            </span>
            <button
              type="button"
              class="primary"
              :disabled="!savedVersion || savedDirty || working !== ''"
              :title="
                !savedVersion
                  ? '保存草稿后可发布'
                  : savedDirty
                    ? '请先重新保存草稿'
                    : '打开发布确认'
              "
              @click="openPublishDialog"
            >
              <el-icon><Upload /></el-icon>
              {{ working === 'publish-prep' ? '准备确认…' : '发布' }}
            </button>
          </div>
        </div>
        <p class="muted explanation">
          编辑器不显示 key-hash。已有 Key 留空会继承基准版本哈希；新增 Key
          或轮换密钥时，在右侧密码框粘贴新哈希。
        </p>
      </div>

      <div v-if="actionError" class="notice danger" role="alert">
        {{ actionError }}
        <code v-if="fieldError && !actionError.includes(fieldError)">{{ fieldError }}</code>
      </div>
      <div v-if="actionMessage" class="notice success" role="status">
        {{ actionMessage }}
        <button v-if="savedVersion" type="button" @click="$emit('open-publication')">
          查看发布状态
        </button>
      </div>

      <div class="editor-grid">
        <div class="panel editor-card">
          <div class="card-heading">
            <h2>配置 JSON</h2>
            <span class="muted">严格 JSON，字段错误会在编辑器中定位</span>
          </div>
          <MonacoEditor ref="editorRef" v-model="text" :read-only="working !== ''" />
          <div class="reason-row">
            <label for="change-reason">变更说明</label>
            <input
              id="change-reason"
              ref="reasonInput"
              v-model="reason"
              type="text"
              maxlength="200"
              :disabled="working !== ''"
              placeholder="说明这次配置变更的目的"
            />
          </div>
          <div class="button-row">
            <button type="button" :disabled="working !== ''" @click="validateDraft">
              <el-icon><Check /></el-icon>
              {{ working === 'validate' ? '校验中…' : '校验配置' }}
            </button>
            <button type="button" :disabled="working !== ''" @click="saveDraft">
              <el-icon><Refresh /></el-icon>
              {{ working === 'save' ? '保存中…' : '保存草稿' }}
            </button>
          </div>
        </div>

        <aside class="panel hash-card">
          <div class="card-heading">
            <h2>
              <el-icon><Lock /></el-icon> Key 哈希
            </h2>
            <span class="muted">密码输入，不回显完整值</span>
          </div>
          <p class="muted hash-help">
            只有粘贴新哈希才会改变或补全 Key。保存成功后输入框会清空，原哈希由中心按 Key ID 保留。
          </p>
          <p v-if="!keyRows.length" class="muted empty-keys">
            当前 JSON 中没有 api-keys。新增 Key 后，这里会出现对应的哈希输入框。
          </p>
          <div v-else class="hash-list">
            <div v-for="row in keyRows" :key="row.index" class="hash-row">
              <div class="hash-row-head">
                <strong>{{ row.keyId || `Key #${row.index + 1}（缺少 key-id）` }}</strong>
                <span v-if="row.hash" class="hash-state replace">已粘贴新哈希</span>
                <span v-else-if="row.existing" class="hash-state keep">沿用基准哈希</span>
                <span v-else class="hash-state require">需要粘贴新哈希</span>
              </div>
              <input
                :id="`key-hash-${row.index}`"
                type="password"
                autocomplete="off"
                spellcheck="false"
                :value="row.hash"
                :disabled="!row.keyId || working !== ''"
                :placeholder="
                  row.existing ? '留空保留原哈希，或粘贴新哈希' : '粘贴 64 位小写 SHA-256 哈希'
                "
                :aria-label="`${row.keyId || `Key #${row.index + 1}`} 新哈希`"
                @input="setHash(row.keyId, ($event.target as HTMLInputElement).value)"
              />
              <p v-if="hashErrors[row.index]" class="field-error" role="alert">
                {{ hashErrors[row.index] }}
              </p>
              <div v-if="row.hash" class="hash-meta">
                <span class="muted">已填写，明文不显示</span>
                <button type="button" :disabled="working !== ''" @click="clearHash(row.keyId)">
                  清除
                </button>
              </div>
            </div>
          </div>
        </aside>
      </div>

      <section v-if="validationResult && confirmedConfig" class="panel validation-card">
        <div class="card-heading">
          <h2>校验通过的变更预览</h2>
          <span v-if="validationResult.changedKeyIds.length" class="muted">
            检测到 {{ validationResult.changedKeyIds.length }} 个 Key 哈希变化
          </span>
        </div>
        <DiffView :changes="validationDiff" empty-text="与当前确认版本一致" />
      </section>

      <ConfirmDialog
        v-model="discardOpen"
        title="丢弃未保存修改？"
        confirm-text="丢弃并载入"
        danger
        @confirm="confirmDiscard"
      >
        <p>当前草稿包含未保存修改或已粘贴的新哈希。载入其他基准会覆盖编辑器内容和这些输入。</p>
      </ConfirmDialog>

      <ConfirmDialog
        v-model="publishOpen"
        :title="`确认发布 v${publishTarget?.versionNumber ?? ''}`"
        :confirm-text="publishStale ? '刷新状态' : '确认发布'"
        :busy="publishing"
        danger
        :confirm-disabled="publishRevision === null"
        @confirm="publishStale ? refreshAfterStale() : confirmPublish()"
      >
        <template v-if="publishTarget">
          <div v-if="publishError" class="notice danger" role="alert">
            {{ publishError }}
          </div>
          <dl class="confirm-grid">
            <div>
              <dt>目标版本</dt>
              <dd>v{{ publishTarget.versionNumber }} · {{ publishTarget.changeReason }}</dd>
            </div>
            <div>
              <dt>期望修订</dt>
              <dd>{{ publishRevision ?? '不可用' }}</dd>
            </div>
            <div>
              <dt>当前 confirmed</dt>
              <dd>
                {{ publishConfirmed ? `v${publishConfirmed.versionNumber}` : '暂无' }}
              </dd>
            </div>
            <div>
              <dt>影响范围</dt>
              <dd>路由变化 {{ publishSummary.routes }} · Key 变化 {{ publishSummary.keys }}</dd>
            </div>
          </dl>
          <div v-if="publication?.blockingReason" class="notice">
            当前存在前置任务阻塞：{{
              publication.blockingReason
            }}。发布会被接受，但需等待阻塞解除后才会写入。
          </div>
          <DiffView
            :changes="publishDiff"
            empty-text="与当前确认版本一致，发布会按 unchanged 处理"
          />
          <label class="field">
            <span>发布说明</span>
            <input
              v-model="publishReason"
              type="text"
              maxlength="200"
              :disabled="publishing || publishStale"
              placeholder="说明本次发布"
            />
          </label>
          <p v-if="publishReasonError" class="field-error" role="alert">{{ publishReasonError }}</p>
          <p v-if="publishStale" class="muted">
            关闭弹窗并刷新后，请重新核对当前确认版本、目标版本和最新修订号，再重新打开确认。
          </p>
        </template>
      </ConfirmDialog>
    </template>
  </section>
</template>

<style scoped>
.editor-panel {
  display: grid;
  gap: 16px;
}
.toolbar-panel {
  display: grid;
  gap: 10px;
  padding: 14px 18px;
}
.toolbar-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.base-control,
.publish-control {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}
.base-control {
  flex: 1 1 380px;
}
.base-control label,
.reason-row label,
.field > span {
  font-weight: 500;
  font-size: 12.5px;
  color: var(--ink-secondary);
  white-space: nowrap;
}
.base-control select {
  min-width: 0;
  flex: 1;
  max-width: 520px;
}
.dirty-note {
  color: var(--warn);
  font-size: 12px;
  font-weight: 500;
  background: var(--warn-bg);
  border: 1px solid var(--warn-border);
  padding: 2px 8px;
  border-radius: 5px;
  white-space: nowrap;
}
.saved-badge {
  color: var(--ok);
  font-size: 12.5px;
  font-weight: 500;
  white-space: nowrap;
}
.explanation {
  margin: 0;
}
.editor-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 316px;
  gap: 16px;
  align-items: start;
}
.editor-card,
.hash-card,
.validation-card {
  display: grid;
  gap: 12px;
}
.card-heading {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}
.card-heading h2 {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.reason-row {
  display: flex;
  align-items: center;
  gap: 10px;
}
.reason-row input,
.field input,
.hash-row input {
  font: inherit;
  font-size: 13px;
  width: 100%;
  height: var(--control-h);
  padding: 0 10px;
  border: 1px solid var(--line-strong);
  border-radius: var(--radius-sm);
  color: var(--ink);
  background: var(--surface);
  transition:
    border-color 140ms ease,
    box-shadow 140ms ease;
}
.reason-row input:focus,
.field input:focus,
.hash-row input:focus {
  outline: none;
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--focus-ring);
}
.reason-row input {
  flex: 1;
}
.button-row {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.hash-card {
  align-content: start;
}
.hash-help {
  margin: 0;
  line-height: 1.55;
}
.empty-keys {
  margin: 0;
  padding: 14px;
  border: 1px dashed var(--line-strong);
  border-radius: var(--radius-sm);
}
.hash-list {
  display: grid;
  gap: 10px;
  max-height: 500px;
  overflow: auto;
  padding-right: 2px;
}
.hash-row {
  display: grid;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
}
.hash-row-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.hash-row-head strong {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink);
  overflow-wrap: anywhere;
}
.hash-state {
  font-size: 11px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 4px;
  white-space: nowrap;
}
.hash-state.keep {
  background: var(--surface-active);
  color: var(--muted);
}
.hash-state.replace {
  background: var(--warn-bg);
  color: var(--warn);
  border: 1px solid var(--warn-border);
}
.hash-state.require {
  background: var(--danger-bg);
  color: var(--danger);
  border: 1px solid var(--danger-border);
}
.hash-row input:disabled {
  background: var(--surface-active);
}
.hash-meta {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
}
.hash-meta button {
  height: 24px;
  padding: 0 8px;
  font-size: 12px;
}
.field-error {
  margin: 0;
  color: var(--danger);
  font-size: 12px;
  font-weight: 500;
}
.field {
  display: grid;
  gap: 6px;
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
.notice code {
  margin-left: auto;
}
@media (max-width: 1050px) {
  .editor-grid {
    grid-template-columns: 1fr;
  }
  .hash-list {
    max-height: none;
  }
}
@media (max-width: 640px) {
  .confirm-grid {
    grid-template-columns: 1fr;
  }
  .reason-row {
    align-items: stretch;
    flex-direction: column;
  }
}
</style>
