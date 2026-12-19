import { describe, expect, it } from 'vitest'

import {
  changeSummary,
  diffConfiguration,
  editorText,
  emptyConfiguration,
  parsedKeyIds,
  redact,
} from '@/utils/configDiff'

const hash = 'a'.repeat(64)
const rotatedHash = 'b'.repeat(64)

describe('配置 Diff 与脱敏', () => {
  it('按路由和 Key 的 ID 计算新增、删除与修改，忽略数组重排', () => {
    const before = {
      schemaVersion: 1,
      routes: [
        { 'route-id': 'keep', 'path-pattern': '/keep/**' },
        { 'route-id': 'remove', 'path-pattern': '/remove/**' },
        { 'route-id': 'change', 'path-pattern': '/a/**' },
      ],
      'api-keys': [],
    }
    const after = {
      configuration: {
        schemaVersion: 1,
        routes: [
          { 'route-id': 'change', 'path-pattern': '/b/**' },
          { 'route-id': 'keep', 'path-pattern': '/keep/**' },
          { 'route-id': 'add', 'path-pattern': '/add/**' },
        ],
        'api-keys': [],
      },
      changedKeyIds: [],
    }

    const changes = diffConfiguration(before, after)
    expect(changes).toHaveLength(3)
    expect(changes).toEqual(
      expect.arrayContaining([
        expect.objectContaining({ group: '路由', id: 'remove', kind: '删除' }),
        expect.objectContaining({
          group: '路由',
          id: 'change',
          kind: '修改',
          fields: [{ name: 'path-pattern', before: '"/a/**"', after: '"/b/**"' }],
        }),
        expect.objectContaining({ group: '路由', id: 'add', kind: '新增' }),
      ]),
    )
    expect(changeSummary(changes)).toEqual({ routes: 3, keys: 0, total: 3 })
  })

  it('隐藏 Key 哈希的变化并标记哈希轮换，不输出任何完整哈希', () => {
    const before = {
      schemaVersion: 1,
      routes: [],
      'api-keys': [
        {
          'key-id': 'client',
          owner: 'team',
          'key-hash': hash,
          status: 'ACTIVE',
          'allowed-routes': ['demo'],
        },
      ],
    }
    const rotated = {
      configuration: {
        schemaVersion: 1,
        routes: [],
        'api-keys': [
          {
            'key-id': 'client',
            owner: 'team',
            status: 'ACTIVE',
            'allowed-routes': ['demo'],
          },
        ],
      },
      changedKeyIds: ['client'],
    }

    const changes = diffConfiguration(before, rotated)
    expect(changes).toEqual([
      {
        group: 'Key',
        id: 'client',
        kind: '修改',
        fields: [{ name: 'key-hash', before: '已隐藏', after: '已替换' }],
      },
    ])
    expect(JSON.stringify(changes)).not.toContain(hash)
    expect(JSON.stringify(changes)).not.toContain(rotatedHash)
  })

  it('编辑器文本移除 key-hash 并脱敏其他位置的 64 位十六进制值', () => {
    const text = editorText({
      schemaVersion: 1,
      routes: [{ 'route-id': 'route', note: `value ${hash}` }],
      'api-keys': [
        {
          'key-id': 'client',
          owner: 'team',
          'key-hash': hash,
          status: 'ACTIVE',
          'allowed-routes': ['route'],
        },
      ],
    })
    expect(text).not.toContain('key-hash')
    expect(text).not.toContain(hash)
    expect(text).toContain('••••••')
    expect(redact(`prefix ${hash} suffix`)).toBe('prefix •••••• suffix')
  })

  it('空配置和 Key ID 提取兼容不完整输入', () => {
    expect(emptyConfiguration()).toEqual({ schemaVersion: 1, routes: [], 'api-keys': [] })
    expect(parsedKeyIds(null)).toEqual([])
    expect(
      parsedKeyIds({
        schemaVersion: 1,
        routes: [],
        'api-keys': [{ 'key-id': 'one' }, {}, { 'key-id': 42 }, { 'key-id': 'two' }],
      }),
    ).toEqual(['one', 'two'])
  })
})
