import { client } from './client'
import type { ConfigSnapshot, Directory, Health, Metrics, MetricsWindow } from './types'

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

export async function getMetrics(window: MetricsWindow, signal: AbortSignal) {
  const { data } = await client.get<Metrics>('/console/metrics', { params: { window }, signal })
  if (data?.window !== window) throw new Error('Invalid metrics response')
  return data
}
