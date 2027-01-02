export interface SseEvent {
  event: string
  data: string
  done: boolean
}

export interface ChatMessage {
  role: 'system' | 'user' | 'assistant'
  content: string
}

export interface ParsedChatChunk {
  text: string
  reasoning?: string
  usage?: {
    promptTokens: number
    completionTokens: number
    totalTokens: number
    reasoningTokens?: number
  }
  error?: string
}

/**
 * Incremental SSE decoder supporting chunk splits, CRLF/LF endings, comment lines,
 * multi-line data fields and OpenAI-style [DONE] markers.
 */
export function createSseParser() {
  let buffer = ''

  function parseBlock(block: string): SseEvent | null {
    const lines = block.split('\n')
    let event = 'message'
    const dataLines: string[] = []
    for (const raw of lines) {
      if (!raw || raw.startsWith(':')) continue
      const colon = raw.indexOf(':')
      const field = colon === -1 ? raw : raw.slice(0, colon)
      let value = colon === -1 ? '' : raw.slice(colon + 1)
      if (value.startsWith(' ')) value = value.slice(1)
      if (field === 'event') {
        event = value || 'message'
      } else if (field === 'data') {
        dataLines.push(value)
      }
    }
    if (dataLines.length === 0) return null
    const data = dataLines.join('\n')
    return { event, data, done: data === '[DONE]' }
  }

  return {
    push(chunk: string): SseEvent[] {
      buffer += chunk.replace(/\r\n/g, '\n').replace(/\r/g, '\n')
      const events: SseEvent[] = []
      let boundary = buffer.indexOf('\n\n')
      while (boundary !== -1) {
        const block = buffer.slice(0, boundary)
        buffer = buffer.slice(boundary + 2)
        const parsed = parseBlock(block)
        if (parsed) events.push(parsed)
        boundary = buffer.indexOf('\n\n')
      }
      return events
    },
    flush(): SseEvent[] {
      const remaining = buffer.trim()
      buffer = ''
      if (!remaining) return []
      const parsed = parseBlock(remaining)
      return parsed ? [parsed] : []
    },
  }
}

export function parseChatChunk(data: string): ParsedChatChunk {
  if (data === '[DONE]') return { text: '' }
  let parsed: Record<string, unknown>
  try {
    parsed = JSON.parse(data) as Record<string, unknown>
  } catch {
    return { text: '', error: `无法解析 SSE 数据：${data.slice(0, 120)}` }
  }
  if (parsed.error && typeof parsed.error === 'object') {
    const message = (parsed.error as Record<string, unknown>).message
    return { text: '', error: typeof message === 'string' ? message : '上游返回错误事件' }
  }
  let text = ''
  let reasoning = ''
  const choices = parsed.choices
  if (Array.isArray(choices) && choices.length > 0) {
    const first = choices[0] as Record<string, unknown>
    const delta = first.delta as Record<string, unknown> | undefined
    const message = first.message as Record<string, unknown> | undefined
    if (typeof delta?.content === 'string') {
      text = delta.content
    } else if (typeof message?.content === 'string') {
      text = message.content
    }
    if (typeof delta?.reasoning_content === 'string') {
      reasoning = delta.reasoning_content
    } else if (typeof message?.reasoning_content === 'string') {
      reasoning = message.reasoning_content
    }
  }
  const result: ParsedChatChunk = { text }
  if (reasoning) {
    result.reasoning = reasoning
  }
  const usageRaw = parsed.usage as Record<string, unknown> | undefined
  if (
    usageRaw &&
    typeof usageRaw.prompt_tokens === 'number' &&
    typeof usageRaw.completion_tokens === 'number'
  ) {
    const total =
      typeof usageRaw.total_tokens === 'number'
        ? usageRaw.total_tokens
        : usageRaw.prompt_tokens + usageRaw.completion_tokens
    const completionDetails = usageRaw.completion_tokens_details as
      | Record<string, unknown>
      | undefined
    const outputDetails = usageRaw.output_tokens_details as Record<string, unknown> | undefined
    const reasoningRaw =
      typeof completionDetails?.reasoning_tokens === 'number'
        ? completionDetails.reasoning_tokens
        : typeof outputDetails?.reasoning_tokens === 'number'
          ? outputDetails.reasoning_tokens
          : undefined
    result.usage = {
      promptTokens: usageRaw.prompt_tokens,
      completionTokens: usageRaw.completion_tokens,
      totalTokens: total,
      ...(reasoningRaw !== undefined ? { reasoningTokens: reasoningRaw } : {}),
    }
  }
  return result
}

export async function sha256Hex(input: string): Promise<string> {
  const bytes = new TextEncoder().encode(input)
  const digest = await globalThis.crypto.subtle.digest('SHA-256', bytes)
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('')
}

export function formatMicrounits(microunits: string | number): string {
  const numeric = typeof microunits === 'string' ? Number(microunits) : microunits
  if (!Number.isFinite(numeric)) return String(microunits)
  return (numeric / 1_000_000).toFixed(6)
}
