export type MetricsWindow = '5m' | '15m' | '1h'

export interface LlmModelSummary {
  name: string
  displayName?: string | null
  modelType?: 'CHAT' | 'EMBEDDING' | 'RERANK' | 'IMAGE_GEN'
  capabilities?: {
    inputModalities?: string[]
    outputModalities?: string[]
    contextWindow?: number
    maxOutputTokens?: number | null
    toolCalling?: boolean
    structuredOutput?: string[]
    webSearch?: boolean
    thinking?: {
      mode?: 'NONE' | 'OPTIONAL' | 'ALWAYS_ON'
      supportedEfforts?: string[]
      defaultEffort?: 'none' | 'low' | 'medium' | 'high'
      compatibleWithTools?: boolean
    }
  }
  spec?: {
    dimension?: number | null
    maxDocuments?: number | null
    sizes?: string[]
    qualities?: string[]
    maxImages?: number | null
  }
}

export interface RouteSummary {
  routeId: string
  targetKind: 'STATIC' | 'SERVICE' | 'DUBBO' | 'LLM' | 'LLM_CATALOG'
  serviceName?: string
  interfaceName?: string
  method?: string
  models?: LlmModelSummary[]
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
  routeId: string | null
  routeIds: string[]
  window: MetricsWindow
  bucketSeconds: number
  requestCount: number
  qps: { timestamp: number; qps: number }[]
  statusDistribution: Record<string, number>
  outcomeDistribution: Record<string, number>
  latencyMs: { p50: number; p95: number; p99: number }
  rateLimitRejected: number
  circuitOpened: number
  llm: { requests: number; totalTokens: number; costMicrounits: number; activeStreams: number } | null
}

export interface AccessLogLlmSummary {
  model: string
  deployment: string
  stream: boolean
  promptTokens: string
  completionTokens: string
  totalTokens: string
  costMicrounits: string
  quotaResult: string
  failover: boolean
  streamResult: string
  providerStatus: string
}

export interface AccessLogEntry {
  timestamp: string
  traceId: string
  configVersion: number
  method: string
  path: string
  routeId: string
  upstreamService: string
  upstreamInstance: string
  upstreamAttempts: number
  circuitState: string
  circuitOutcome: string
  status: string
  durationMs: number
  keyRef: string
  errorCode: string
  authFailure: string
  rateLimitOutcome: string
  rateLimitDimension: string
  rateLimitRemaining: string
  grayCohort: string
  grayVersion: string
  grayFallback: boolean
  outcome: string
  llm: AccessLogLlmSummary | null
}

export interface AccessLogPage {
  items: AccessLogEntry[]
  total: number
  page: number
  size: number
  capacity: number
  retentionSeconds: number
}

export interface AccessLogQuery {
  traceId?: string
  routeId?: string
  status?: string
  from?: string
  to?: string
  page?: number
  size?: number
}

export interface LlmQuotaSnapshot {
  routeId: string
  model: string
  dimension: string
  keyHash: string
  present: boolean
  limit: number
  used: string
  reserved: string
  remaining: string
  costMicrounits: string
  windowStart: string
  windowEnd: string
}
