export const GATEWAY_PROXY_PREFIX = '/gateway'

export interface GatewayCallInput {
  method: string
  path: string
  headers: Record<string, string>
  body?: string
  apiKey?: string
}

export interface GatewayCallResult {
  status: number
  statusText: string
  elapsedMs: number
  traceId: string
  headers: Record<string, string>
  body: string
  error?: string
}

export function buildGatewayUrl(path: string): string {
  const normalized = path.startsWith('/') ? path : `/${path}`
  return `${GATEWAY_PROXY_PREFIX}${normalized}`
}

/** Sends a request through the real gateway business plane without persisting the test key. */
export async function sendGatewayRequest(
  input: GatewayCallInput,
  signal?: AbortSignal,
): Promise<GatewayCallResult> {
  const headers: Record<string, string> = { ...input.headers }
  const trimmedKey = input.apiKey?.trim()
  if (trimmedKey && !Object.keys(headers).some((k) => k.toLowerCase() === 'x-api-key')) {
    headers['X-API-Key'] = trimmedKey
  }
  const hasBody = !['GET', 'HEAD'].includes(input.method.toUpperCase()) && input.body !== undefined
  const started = performance.now()
  try {
    const response = await fetch(buildGatewayUrl(input.path), {
      method: input.method.toUpperCase(),
      headers,
      body: hasBody ? input.body : undefined,
      signal,
    })
    const body = await response.text()
    const elapsedMs = Math.round(performance.now() - started)
    const responseHeaders: Record<string, string> = {}
    response.headers.forEach((value, key) => {
      responseHeaders[key] = value
    })
    const traceId = response.headers.get('x-trace-id') ?? ''
    return {
      status: response.status,
      statusText: response.statusText,
      elapsedMs,
      traceId,
      headers: responseHeaders,
      body,
    }
  } catch (failure) {
    const elapsedMs = Math.round(performance.now() - started)
    const aborted = failure instanceof DOMException && failure.name === 'AbortError'
    return {
      status: 0,
      statusText: aborted ? '已取消' : '网络错误',
      elapsedMs,
      traceId: '',
      headers: {},
      body: '',
      error: aborted ? '请求已取消' : failure instanceof Error ? failure.message : '请求失败',
    }
  }
}
