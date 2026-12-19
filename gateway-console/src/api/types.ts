export type MetricsWindow = '5m' | '15m' | '1h'

export interface Dependency {
  dependency: 'nacos_config' | 'nacos_discovery' | 'redis'
  state: 'up' | 'degraded' | 'disabled' | 'down'
  lastSuccess: string | null
}

export interface Health {
  status: string
  components?: {
    argusgateReadiness?: {
      details?: { configVersion?: number; reason?: string; components: Dependency[] }
    }
  }
}

export interface Metrics {
  window: MetricsWindow
  bucketSeconds: number
  requestCount: number
  qps: { timestamp: number; qps: number }[]
  statusDistribution: Record<string, number>
  outcomeDistribution: Record<string, number>
  latencyMs: { p50: number; p95: number; p99: number }
  rateLimitRejected: number
  circuitOpened: number
  llm: { requests: number; totalTokens: number; costMicrounits: number; activeStreams: number }
}
