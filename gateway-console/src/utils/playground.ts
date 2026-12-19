export const MAX_BURST_COUNT = 100
export const MAX_BURST_CONCURRENCY = 10
export const MAX_BURST_INTERVAL_MS = 5000

export interface HeaderRow {
  key: string
  value: string
}

export interface BurstOptions {
  count: number
  concurrency: number
  intervalMs: number
}

export interface BurstSample {
  index: number
  status: number
  elapsedMs: number
  traceId: string
}

export interface BurstSummary {
  total: number
  succeeded: number
  rateLimited: number
  clientErrors: number
  serverErrors: number
  networkErrors: number
  rateLimitedRatio: number
  statusCounts: Record<string, number>
  avgLatencyMs: number
  p95LatencyMs: number
}

export interface DubboArgsResult {
  valid: boolean
  error: string
  value?: unknown[]
}

export function validatePath(path: string): string {
  const trimmed = path.trim()
  if (!trimmed) return '路径不能为空'
  if (!trimmed.startsWith('/')) return '路径必须以 / 开头'
  if (trimmed.startsWith('//')) return '路径不能以 // 开头'
  if (/[\r\n\t\0]/.test(trimmed)) return '路径不能包含控制字符'
  return ''
}

export function parseHeaders(rows: HeaderRow[]): Record<string, string> {
  const result: Record<string, string> = {}
  for (const row of rows) {
    if (/[\r\n:]/.test(row.key) || /[\r\n]/.test(row.value)) {
      throw new Error(`Header "${row.key.trim() || '(空)'}" 含有非法字符`)
    }
    const key = row.key.trim()
    if (!key) continue
    result[key] = row.value.trim()
  }
  return result
}

export function validateDubboArgs(raw: string): DubboArgsResult {
  const trimmed = raw.trim()
  if (!trimmed) {
    return { valid: true, error: '', value: [] }
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(trimmed)
  } catch (failure) {
    const message = failure instanceof Error ? failure.message : '未知语法错误'
    return { valid: false, error: `JSON 语法错误：${message}` }
  }
  if (!Array.isArray(parsed)) {
    const actual = parsed === null ? 'null' : typeof parsed
    return { valid: false, error: `参数必须为 JSON 数组（例如 ["hello", 1]），当前类型为 ${actual}` }
  }
  return { valid: true, error: '', value: parsed }
}

export function clampBurstOptions(options: BurstOptions): BurstOptions {
  const count = Math.min(MAX_BURST_COUNT, Math.max(1, Math.floor(options.count || 1)))
  const concurrency = Math.min(
    MAX_BURST_CONCURRENCY,
    Math.max(1, Math.floor(options.concurrency || 1)),
    count,
  )
  const intervalMs = Math.min(
    MAX_BURST_INTERVAL_MS,
    Math.max(0, Math.floor(options.intervalMs || 0)),
  )
  return { count, concurrency, intervalMs }
}

export function summarizeBurst(samples: BurstSample[]): BurstSummary {
  const total = samples.length
  if (total === 0) {
    return {
      total: 0,
      succeeded: 0,
      rateLimited: 0,
      clientErrors: 0,
      serverErrors: 0,
      networkErrors: 0,
      rateLimitedRatio: 0,
      statusCounts: {},
      avgLatencyMs: 0,
      p95LatencyMs: 0,
    }
  }
  let succeeded = 0
  let rateLimited = 0
  let clientErrors = 0
  let serverErrors = 0
  let networkErrors = 0
  let sumLatency = 0
  const statusCounts: Record<string, number> = {}

  for (const sample of samples) {
    const key = sample.status === 0 ? '网络错误' : String(sample.status)
    statusCounts[key] = (statusCounts[key] ?? 0) + 1
    sumLatency += sample.elapsedMs
    if (sample.status === 0) {
      networkErrors++
    } else if (sample.status === 429) {
      rateLimited++
    } else if (sample.status >= 200 && sample.status < 300) {
      succeeded++
    } else if (sample.status >= 400 && sample.status < 500) {
      clientErrors++
    } else if (sample.status >= 500) {
      serverErrors++
    }
  }

  const sorted = samples.map((s) => s.elapsedMs).sort((a, b) => a - b)
  const p95Index = Math.min(sorted.length - 1, Math.ceil(sorted.length * 0.95) - 1)
  return {
    total,
    succeeded,
    rateLimited,
    clientErrors,
    serverErrors,
    networkErrors,
    rateLimitedRatio: Number(((rateLimited / total) * 100).toFixed(1)),
    statusCounts,
    avgLatencyMs: Math.round(sumLatency / total),
    p95LatencyMs: Math.round(sorted[p95Index] ?? 0),
  }
}

function sleep(ms: number, signal?: AbortSignal): Promise<void> {
  if (ms <= 0) return Promise.resolve()
  return new Promise((resolve) => {
    const timer = globalThis.setTimeout(() => {
      signal?.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    function onAbort() {
      globalThis.clearTimeout(timer)
      resolve()
    }
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

export async function runBurst(
  options: BurstOptions,
  sender: (index: number, signal: AbortSignal) => Promise<BurstSample>,
  onProgress?: (completed: number, total: number, sample: BurstSample) => void,
  signal?: AbortSignal,
): Promise<BurstSample[]> {
  const safe = clampBurstOptions(options)
  const controller = new AbortController()
  const onParentAbort = () => controller.abort()
  signal?.addEventListener('abort', onParentAbort, { once: true })

  const results: BurstSample[] = []
  let nextIndex = 0
  let completed = 0

  async function worker() {
    while (!controller.signal.aborted) {
      const current = nextIndex++
      if (current >= safe.count) return
      const sample = await sender(current, controller.signal)
      results.push(sample)
      completed++
      onProgress?.(completed, safe.count, sample)
      if (safe.intervalMs > 0 && current + safe.concurrency < safe.count && !controller.signal.aborted) {
        await sleep(safe.intervalMs, controller.signal)
      }
    }
  }

  try {
    await Promise.all(Array.from({ length: safe.concurrency }, () => worker()))
    return results.sort((a, b) => a.index - b.index)
  } finally {
    signal?.removeEventListener('abort', onParentAbort)
  }
}

export function formatResponseBody(raw: string): string {
  const trimmed = raw.trim()
  if (!trimmed) return ''
  try {
    return JSON.stringify(JSON.parse(trimmed), null, 2)
  } catch {
    return raw
  }
}
