import { findNodeAtLocation, parse, parseTree, printParseErrorCode } from 'jsonc-parser'
import type { JSONPath, Node, ParseError } from 'jsonc-parser'

import type { Configuration, Entry } from '@/utils/configDiff'

export interface ParsedDraft {
  configuration: Configuration | null
  error: string
  offset?: number
}

export interface FieldRange {
  offset: number
  length: number
}

const STRICT: { disallowComments: true; allowTrailingComma: false; allowEmptyContent: false } = {
  disallowComments: true,
  allowTrailingComma: false,
  allowEmptyContent: false,
}

export function lineColumn(text: string, offset: number) {
  const before = text.slice(0, Math.max(0, offset))
  const lines = before.split('\n')
  return { line: lines.length, column: lines[lines.length - 1].length + 1 }
}

export function fieldToPath(field: string): JSONPath | undefined {
  if (field === '$') return []
  if (!field.startsWith('$')) return undefined
  const path: JSONPath = []
  const pattern = /\.([A-Za-z0-9_-]+)|\[(\d+)\]/g
  let cursor = 1
  for (const match of field.matchAll(pattern)) {
    if (match.index !== cursor) return undefined
    path.push(match[1] !== undefined ? match[1] : Number(match[2]))
    cursor = match.index + match[0].length
  }
  return cursor === field.length ? path : undefined
}

export function locateField(text: string, field: string): FieldRange | undefined {
  const path = fieldToPath(field)
  if (!path) return undefined
  const root = parseTree(text)
  if (!root) return undefined
  let node: Node | undefined = findNodeAtLocation(root, path)
  for (let length = path.length; !node && length > 0; length--) {
    node = findNodeAtLocation(root, path.slice(0, length))
  }
  node ??= root
  return { offset: node.offset, length: Math.max(1, node.length) }
}

export function parseDraft(text: string): ParsedDraft {
  const errors: ParseError[] = []
  const value = parse(text, errors, STRICT)
  if (errors.length) {
    const first = errors[0]
    const position = lineColumn(text, first.offset)
    return {
      configuration: null,
      error: `JSON 语法错误（${printParseErrorCode(first.error)}），第 ${position.line} 行第 ${position.column} 列`,
      offset: first.offset,
    }
  }
  if (!value || typeof value !== 'object' || Array.isArray(value)) {
    return { configuration: null, error: '配置顶层必须是 JSON 对象', offset: 0 }
  }
  return { configuration: value as Configuration, error: '' }
}

export function configEntries(
  configuration: Configuration | null,
  list: 'routes' | 'api-keys',
): Entry[] {
  const value = configuration?.[list]
  return Array.isArray(value) ? (value as Entry[]) : []
}

export function hasInlineKeyHash(configuration: Configuration | null) {
  return configEntries(configuration, 'api-keys').some((entry) => Object.hasOwn(entry, 'key-hash'))
}
