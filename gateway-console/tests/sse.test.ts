import { describe, expect, it } from 'vitest'
import { createSseParser, formatMicrounits, parseChatChunk, sha256Hex } from '@/utils/sse'

describe('SSE parser', () => {
  it('reassembles events split across arbitrary chunks with CRLF and comments', () => {
    const parser = createSseParser()
    expect(parser.push(': keep-alive\r\nevent: delta\r\n')).toEqual([])
    expect(parser.push('data: {"choices":[{"delta":{"content":"你"}}]}\r')).toEqual([])
    expect(parser.push('\n\rdata: {"choices":[{"delta":{"content":"好"}}]}\n\n')).toEqual([
      { event: 'delta', data: '{"choices":[{"delta":{"content":"你"}}]}', done: false },
      { event: 'message', data: '{"choices":[{"delta":{"content":"好"}}]}', done: false },
    ])
  })

  it('joins multi-line data fields and detects [DONE] and flush tail', () => {
    const parser = createSseParser()
    expect(parser.push('data: line1\ndata: line2\n\ndata: [DONE]\n\n')).toEqual([
      { event: 'message', data: 'line1\nline2', done: false },
      { event: 'message', data: '[DONE]', done: true },
    ])
    expect(parser.push('data: trailing')).toEqual([])
    expect(parser.flush()).toEqual([{ event: 'message', data: 'trailing', done: false }])
    expect(parser.flush()).toEqual([])
  })
})

describe('chat chunk parser and helpers', () => {
  it('parses delta text, non-streaming message, usage and errors', () => {
    expect(parseChatChunk('[DONE]')).toEqual({ text: '' })
    expect(parseChatChunk('{"choices":[{"delta":{"content":"hi"}}]}')).toEqual({ text: 'hi' })
    expect(parseChatChunk('{"choices":[{"message":{"content":"full"}}]}')).toEqual({
      text: 'full',
    })
    expect(
      parseChatChunk('{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}'),
    ).toEqual({
      text: '',
      usage: { promptTokens: 10, completionTokens: 5, totalTokens: 15 },
    })
    expect(parseChatChunk('{"error":{"message":"quota exceeded"}}')).toEqual({
      text: '',
      error: 'quota exceeded',
    })
    expect(parseChatChunk('{not-json').error).toContain('无法解析 SSE 数据')
  })

  it('parses reasoning_content and completion_tokens_details.reasoning_tokens', () => {
    expect(
      parseChatChunk('{"choices":[{"delta":{"reasoning_content":"step 1","content":"ans"}}]}'),
    ).toEqual({ text: 'ans', reasoning: 'step 1' })
    expect(
      parseChatChunk(
        '{"choices":[{"message":{"reasoning_content":"thought","content":"final"}}],"usage":{"prompt_tokens":100,"completion_tokens":500,"total_tokens":600,"completion_tokens_details":{"reasoning_tokens":350}}}',
      ),
    ).toEqual({
      text: 'final',
      reasoning: 'thought',
      usage: { promptTokens: 100, completionTokens: 500, totalTokens: 600, reasoningTokens: 350 },
    })
  })

  it('formats microunits and computes lowercase sha256 hex', async () => {
    expect(formatMicrounits('42000')).toBe('0.042000')
    expect(formatMicrounits(1_500_000)).toBe('1.500000')
    const hash = await sha256Hex('abc')
    expect(hash).toBe('ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad')
  })
})
