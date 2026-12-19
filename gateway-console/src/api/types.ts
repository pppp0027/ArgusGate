export type MetricsWindow = '5m' | '15m' | '1h'

export interface RouteSummary {
  routeId: string
  targetKind: 'STATIC' | 'SERVICE' | 'DUBBO' | 'LLM'
  serviceName?: string
  interfaceName?: string
  method?: string
  models?: { name: string }[]
  authPolicy: string
  rateLimitEnabled: boolean
  resilienceEnabled: boolean
  gray?: {
    baselineVersion: string
    candidateVersion: string
    candidateBasisPoints: number
    key: string
    fallback: string
  }
}

export interface ConfigSnapshot {
  configVersion: number
  source: 'STATIC' | 'NACOS'
  sourceRevision: string
  loadedAt: string
  routeCount: number
  apiKeyCount: number
  routes: RouteSummary[]
}

export interface Directory {
  discoveryEnabled: boolean
  degraded: boolean
  lastSuccessfulSync: string | null
  page: number
  size: number
  total: number
  services: {
    serviceName: string
    lastSuccessfulSync: string | null
    instanceCount: number
    instances: {
      instanceId: string
      address: string
      version: string | null
      weight: number
      protocol: string
      state: 'AVAILABLE' | 'EJECTED'
      ejectionReason: 'failure_threshold' | 'probe_failed' | null
      nextProbeAt: string | null
      probeState: 'NONE' | 'WAITING' | 'ELIGIBLE' | 'IN_FLIGHT'
    }[]
  }[]
}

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
