import { client } from './client'
import type { Health, Metrics, MetricsWindow } from './types'

export async function getHealth(signal: AbortSignal) {
  const { data, status } = await client.get<Health>('/health', {
    signal,
    validateStatus: (status) => status === 200 || status === 503,
  })
  if (status === 503 && !data?.status) return { status: 'DOWN' }
  if (!data?.status) throw new Error('Invalid health response')
  return data
}

export async function getMetrics(window: MetricsWindow, signal: AbortSignal) {
  const { data } = await client.get<Metrics>('/console/metrics', { params: { window }, signal })
  if (data?.window !== window) throw new Error('Invalid metrics response')
  return data
}
