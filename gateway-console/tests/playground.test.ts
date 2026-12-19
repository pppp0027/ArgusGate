import { describe, expect, it, vi } from 'vitest'
import { buildGatewayUrl, sendGatewayRequest } from '@/api/playground'
import {
  MAX_BURST_CONCURRENCY,
  MAX_BURST_COUNT,
  clampBurstOptions,
  formatResponseBody,
  parseHeaders,
  runBurst,
  summarizeBurst,
  validateDubboArgs,
  validatePath,
} from '@/utils/playground'

describe('playground validation helpers', () => {
  it('validates paths strictly', () => {
    expect(validatePath('/api/demo/echo')).toBe('')
    expect(validatePath('')).not.toBe('')
    expect(validatePath('api/demo')).not.toBe('')
    expect(validatePath('//evil.example')).not.toBe('')
    expect(validatePath('/api\r\ninjected')).not.toBe('')
  })

  it('parses headers and rejects CRLF injection', () => {
    expect(
      parseHeaders([
        { key: ' Content-Type ', value: ' application/json ' },
        { key: '', value: 'ignored' },
      ]),
    ).toEqual({ 'Content-Type': 'application/json' })
    expect(() => parseHeaders([{ key: 'X-Bad\n', value: '1' }])).toThrow()
    expect(() => parseHeaders([{ key: 'X-Bad', value: 'a\rb' }])).toThrow()
  })

  it('validates Dubbo JSON argument arrays with readable errors', () => {
    expect(validateDubboArgs('')).toEqual({ valid: true, error: '', value: [] })
    expect(validateDubboArgs('["hello", 1, {"a":true}]')).toEqual({
      valid: true,
      error: '',
      value: ['hello', 1, { a: true }],
    })
    const nonArray = validateDubboArgs('{"name":"demo"}')
    expect(nonArray.valid).toBe(false)
    expect(nonArray.error).toContain('JSON 数组')
    const syntax = validateDubboArgs('["unterminated')
    expect(syntax.valid).toBe(false)
    expect(syntax.error).toContain('JSON 语法错误')
  })

  it('formats valid JSON response bodies and keeps plain text intact', () => {
    expect(formatResponseBody('{"a":1}')).toBe('{\n  "a": 1\n}')
    expect(formatResponseBody('plain text')).toBe('plain text')
    expect(formatResponseBody('   ')).toBe('')
  })
})

describe('burst runner and statistics', () => {
  it('clamps count and concurrency to safe upper bounds', () => {
    expect(clampBurstOptions({ count: 999, concurrency: 50, intervalMs: 99999 })).toEqual({
      count: MAX_BURST_COUNT,
      concurrency: MAX_BURST_CONCURRENCY,
      intervalMs: 5000,
    })
    expect(clampBurstOptions({ count: 2, concurrency: 8, intervalMs: -10 })).toEqual({
      count: 2,
      concurrency: 2,
      intervalMs: 0,
    })
  })

  it('summarizes 429 ratio, status counts and latencies accurately', () => {
    const summary = summarizeBurst([
      { index: 0, status: 200, elapsedMs: 10, traceId: 't1' },
      { index: 1, status: 200, elapsedMs: 20, traceId: 't2' },
      { index: 2, status: 429, elapsedMs: 5, traceId: 't3' },
      { index: 3, status: 429, elapsedMs: 15, traceId: 't4' },
      { index: 4, status: 500, elapsedMs: 100, traceId: 't5' },
      { index: 5, status: 0, elapsedMs: 30, traceId: '' },
    ])
    expect(summary.total).toBe(6)
    expect(summary.succeeded).toBe(2)
    expect(summary.rateLimited).toBe(2)
    expect(summary.serverErrors).toBe(1)
    expect(summary.networkErrors).toBe(1)
    expect(summary.rateLimitedRatio).toBe(33.3)
    expect(summary.statusCounts).toEqual({ '200': 2, '429': 2, '500': 1, 网络错误: 1 })
    expect(summary.avgLatencyMs).toBe(30)
    expect(summary.p95LatencyMs).toBe(100)
  })

  it('respects concurrency limit and supports aborting mid-run', async () => {
    let active = 0
    let maxActive = 0
    const controller = new AbortController()
    const samples = await runBurst(
      { count: 10, concurrency: 3, intervalMs: 0 },
      async (index) => {
        active++
        maxActive = Math.max(maxActive, active)
        await new Promise((r) => setTimeout(r, 5))
        active--
        if (index === 2) controller.abort()
        return { index, status: index % 2 === 0 ? 200 : 429, elapsedMs: 5, traceId: `t-${index}` }
      },
      undefined,
      controller.signal,
    )
    expect(maxActive).toBeLessThanOrEqual(3)
    expect(samples.length).toBeGreaterThanOrEqual(1)
    expect(samples.length).toBeLessThan(10)
  })
})

describe('playground gateway client', () => {
  it('prefixes business requests with proxy path and passes in-memory api key header', async () => {
    expect(buildGatewayUrl('/api/demo/echo')).toBe('/gateway/api/demo/echo')
    expect(buildGatewayUrl('api/demo/echo')).toBe('/gateway/api/demo/echo')
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      new Response(JSON.stringify({ ok: true }), {
        status: 200,
        statusText: 'OK',
        headers: { 'x-trace-id': 'trace-abc', 'content-type': 'application/json' },
      }),
    )
    const result = await sendGatewayRequest({
      method: 'POST',
      path: '/api/demo/echo',
      headers: { 'Content-Type': 'application/json' },
      body: '{"x":1}',
      apiKey: 'mem-only-key',
    })
    expect(fetchSpy).toHaveBeenCalledWith(
      '/gateway/api/demo/echo',
      expect.objectContaining({
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-API-Key': 'mem-only-key' },
        body: '{"x":1}',
      }),
    )
    expect(result.status).toBe(200)
    expect(result.traceId).toBe('trace-abc')
    expect(result.body).toBe('{"ok":true}')
    fetchSpy.mockRestore()
  })
})
