import { describe, expect, it } from 'vitest'

import {
  configEntries,
  fieldToPath,
  hasInlineKeyHash,
  lineColumn,
  locateField,
  parseDraft,
} from '@/utils/jsonField'

describe('草稿 JSON 字段定位', () => {
  it('严格解析 JSON 并报告行列位置', () => {
    const duplicate = parseDraft('{"routes": [],}')
    expect(duplicate.configuration).toBeNull()
    expect(duplicate.error).toContain('第 1 行')
    expect(duplicate.offset).toBeGreaterThan(0)

    expect(parseDraft('[]').error).toBe('配置顶层必须是 JSON 对象')
    expect(parseDraft('{"routes": [], "api-keys": []}').configuration).toEqual({
      routes: [],
      'api-keys': [],
    })
    expect(lineColumn('a\nbc', 3)).toEqual({ line: 2, column: 2 })
  })

  it('把后端字段路径转换为 JSONPath 并定位到对应节点或最近父节点', () => {
    const text = `{
  "schemaVersion": 1,
  "routes": [
    {
      "route-id": "demo",
      "path-pattern": "/demo/**"
    }
  ],
  "api-keys": [
    {
      "key-id": "client"
    }
  ]
}`
    expect(fieldToPath('$.routes[0].route-id')).toEqual(['routes', 0, 'route-id'])
    expect(fieldToPath('$.api-keys[0].key-hash')).toEqual(['api-keys', 0, 'key-hash'])
    expect(fieldToPath('$')).toEqual([])
    expect(fieldToPath('routes[0]')).toBeUndefined()
    expect(fieldToPath('$.routes[')).toBeUndefined()

    const direct = locateField(text, '$.routes[0].route-id')
    expect(direct).toBeDefined()
    expect(text.slice(direct!.offset, direct!.offset + direct!.length)).toBe('"demo"')

    const missingKeyHash = locateField(text, '$.api-keys[0].key-hash')
    expect(missingKeyHash).toBeDefined()
    expect(
      text.slice(missingKeyHash!.offset, missingKeyHash!.offset + missingKeyHash!.length),
    ).toContain('"key-id"')

    const missingArray = locateField(text, '$.api-keys[7].key-hash')
    expect(missingArray).toBeDefined()
    expect(text.slice(missingArray!.offset, missingArray!.offset + missingArray!.length)).toContain(
      '"client"',
    )
  })

  it('拒绝编辑器内联 key-hash 并安全读取数组', () => {
    expect(
      hasInlineKeyHash({ schemaVersion: 1, routes: [], 'api-keys': [{ 'key-hash': 'x' }] }),
    ).toBe(true)
    expect(
      hasInlineKeyHash({ schemaVersion: 1, routes: [], 'api-keys': [{ 'key-id': 'client' }] }),
    ).toBe(false)
    expect(configEntries(null, 'routes')).toEqual([])
    expect(configEntries({ schemaVersion: 1, routes: [], 'api-keys': [] }, 'api-keys')).toEqual([])
  })
})
