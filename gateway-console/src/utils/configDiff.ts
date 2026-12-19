export type Entry = Record<string, unknown>
export interface Configuration {
  schemaVersion: number
  routes: Entry[]
  'api-keys': Entry[]
}
export interface Preview {
  configuration: Configuration
  changedKeyIds: string[]
}

export function emptyConfiguration(): Configuration {
  return { schemaVersion: 1, routes: [], 'api-keys': [] }
}

export function redact(text: string) {
  return text.replace(/[0-9a-f]{64}/gi, '••••••')
}

function safeEntry(entry: Entry) {
  const copy = { ...entry }
  delete copy['key-hash']
  return copy
}

export function editorText(config: Configuration) {
  return redact(
    JSON.stringify({ ...config, 'api-keys': config['api-keys'].map(safeEntry) }, null, 2),
  )
}

export interface Change {
  group: '路由' | 'Key'
  id: string
  kind: '新增' | '删除' | '修改'
  fields: { name: string; before: string; after: string }[]
}

function display(value: unknown) {
  return value === undefined ? '—' : redact(JSON.stringify(value))
}

// Both inputs use the center's canonical field order. Compare entries by ID, never by array index.
export function diffConfiguration(before: Configuration, preview: Preview) {
  const changes: Change[] = []
  const rotated = new Set(preview.changedKeyIds)
  for (const [list, field, group] of [
    ['routes', 'route-id', '路由'],
    ['api-keys', 'key-id', 'Key'],
  ] as const) {
    const oldEntries = new Map((before[list] ?? []).map((item) => [String(item[field]), item]))
    const newEntries = new Map(
      (preview.configuration[list] ?? []).map((item) => [String(item[field]), item]),
    )
    for (const id of new Set([...oldEntries.keys(), ...newEntries.keys()])) {
      const source = oldEntries.get(id)
      const target = newEntries.get(id)
      const names = new Set([...Object.keys(source ?? {}), ...Object.keys(target ?? {})])
      names.delete('key-hash')
      names.delete(field)
      const fields = [...names]
        .filter((name) => JSON.stringify(source?.[name]) !== JSON.stringify(target?.[name]))
        .map((name) => ({ name, before: display(source?.[name]), after: display(target?.[name]) }))
      if (
        group === 'Key' &&
        source &&
        target &&
        (rotated.has(id) || source['key-hash'] !== target['key-hash'])
      ) {
        fields.push({ name: 'key-hash', before: '已隐藏', after: '已替换' })
      }
      if (!target || !source || fields.length) {
        changes.push({
          group,
          id: redact(id),
          kind: !target ? '删除' : !source ? '新增' : '修改',
          fields,
        })
      }
    }
  }
  return changes
}

export function changeSummary(changes: Change[]) {
  return {
    routes: changes.filter((change) => change.group === '路由').length,
    keys: changes.filter((change) => change.group === 'Key').length,
    total: changes.length,
  }
}

export function parsedKeyIds(configuration: Configuration | null) {
  if (!configuration || !Array.isArray(configuration['api-keys'])) return []
  return configuration['api-keys']
    .map((entry) => (entry as Entry)['key-id'])
    .filter((id): id is string => typeof id === 'string' && id.length > 0)
}
