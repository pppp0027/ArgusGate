import { client } from './client'
import type {
  AccessLogPage,
  AccessLogQuery,
  ConfigSnapshot,
  Directory,
  Health,
  LlmQuotaSnapshot,
  Metrics,
  MetricsWindow,
} from './types'

export async function getSnapshot(signal: AbortSignal) {
  const { data } = await client.get<ConfigSnapshot>('/configsnapshot', { signal })
  if (!Array.isArray(data?.routes)) throw new Error('Invalid snapshot response')
  return data
}

export async function getInstances(page: number, signal: AbortSignal) {
  const { data } = await client.get<Directory>('/console/instances', { params: { page }, signal })
  if (!Array.isArray(data?.services)) throw new Error('Invalid directory response')
  return data
}

export async function getHealth(signal: AbortSignal) {
  const { data, status } = await client.get<Health>('/health', {
    signal,
    validateStatus: (status) => status === 200 || status === 503,
  })
  if (status === 503 && !data?.status) return { status: 'DOWN' }
  if (!data?.status) throw new Error('Invalid health response')
  return data
}

export async function getMetrics(window: MetricsWindow, signal: AbortSignal, routeId = '') {
  const params = routeId ? { window, routeId } : { window }
  const { data } = await client.get<Metrics>('/console/metrics', { params, signal })
  if (data?.window !== window || (data.routeId ?? '') !== routeId) {
    throw new Error('Invalid metrics response')
  }
  return data
}

export async function getAccessLogs(query: AccessLogQuery, signal?: AbortSignal) {
  const params: Record<string, string | number> = {}
  if (query.traceId?.trim()) params.traceId = query.traceId.trim()
  if (query.routeId?.trim()) params.routeId = query.routeId.trim()
  if (query.status?.trim()) params.status = query.status.trim()
  if (query.from?.trim()) params.from = query.from.trim()
  if (query.to?.trim()) params.to = query.to.trim()
  if (query.page) params.page = query.page
  if (query.size) params.size = query.size
  const { data } = await client.get<AccessLogPage>('/console/logs', { params, signal })
  if (!Array.isArray(data?.items)) throw new Error('Invalid logs response')
  return data
}

export async function getLlmQuota(
  routeId: string,
  model: string,
  keyHash: string,
  signal?: AbortSignal,
) {
  const { data } = await client.get<LlmQuotaSnapshot>('/console/llm-quota', {
    params: { routeId, model, keyHash },
    signal,
  })
  if (data?.routeId !== routeId || data?.model !== model) {
    throw new Error('Invalid quota response')
  }
  return data
}
