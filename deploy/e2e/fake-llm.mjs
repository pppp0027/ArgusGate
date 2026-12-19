import http from 'node:http'

const port = Number(process.env.PORT || 8090)
const expectedKey = process.env.FAKE_LLM_API_KEY || ''
const chunkDelayMs = Number(process.env.FAKE_LLM_CHUNK_DELAY_MS || 120)

const CHUNKS = [
  'API 网关',
  '是系统的',
  '统一流量',
  '入口，',
  '负责鉴权、',
  '限流、',
  '熔断与',
  '可观测性。',
]

function jsonResponse(res, status, body) {
  const payload = JSON.stringify(body)
  res.writeHead(status, {
    'Content-Type': 'application/json',
    'Content-Length': Buffer.byteLength(payload),
  })
  res.end(payload)
}

function unauthorized(res) {
  jsonResponse(res, 401, { error: { message: 'unauthorized', type: 'auth_error' } })
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const parts = []
    req.on('data', (chunk) => parts.push(chunk))
    req.on('end', () => resolve(Buffer.concat(parts).toString('utf8')))
    req.on('error', reject)
  })
}

const server = http.createServer(async (req, res) => {
  if (req.method === 'GET' && req.url === '/healthz') {
    res.writeHead(200, { 'Content-Type': 'text/plain' })
    res.end('ok\n')
    return
  }

  if (req.method !== 'POST' || req.url !== '/v1/chat/completions') {
    jsonResponse(res, 404, { error: { message: 'not found', type: 'invalid_request_error' } })
    return
  }

  if (expectedKey) {
    const auth = req.headers.authorization || ''
    if (auth !== `Bearer ${expectedKey}`) {
      unauthorized(res)
      return
    }
  }

  let body
  try {
    body = JSON.parse((await readBody(req)) || '{}')
  } catch {
    jsonResponse(res, 400, { error: { message: 'invalid json', type: 'invalid_request_error' } })
    return
  }

  const model = typeof body.model === 'string' && body.model ? body.model : 'fake-model'
  const stream = body.stream !== false
  const usage = { prompt_tokens: 12, completion_tokens: CHUNKS.length * 3, total_tokens: 12 + CHUNKS.length * 3 }
  const id = `chatcmpl-e2e-${Date.now()}`
  const created = Math.floor(Date.now() / 1000)

  if (!stream) {
    jsonResponse(res, 200, {
      id,
      object: 'chat.completion',
      created,
      model,
      choices: [
        {
          index: 0,
          message: { role: 'assistant', content: CHUNKS.join('') },
          finish_reason: 'stop',
        },
      ],
      usage,
    })
    return
  }

  // Optional delay mode requested via message keyword so E2E can reliably test stream cancel.
  const promptText = Array.isArray(body.messages)
    ? body.messages.map((m) => (typeof m?.content === 'string' ? m.content : '')).join(' ')
    : ''
  const delayMs = promptText.includes('[slow]') ? 400 : chunkDelayMs

  res.writeHead(200, {
    'Content-Type': 'text/event-stream; charset=utf-8',
    'Cache-Control': 'no-cache, no-transform',
    Connection: 'keep-alive',
    'X-Accel-Buffering': 'no',
  })
  res.flushHeaders()

  let closed = false
  let timer = null
  const cleanup = () => {
    closed = true
    if (timer) {
      clearTimeout(timer)
      timer = null
    }
  }
  req.on('close', cleanup)
  res.on('close', cleanup)

  const writeEvent = (data) => {
    if (closed || res.writableEnded) return
    res.write(`data: ${typeof data === 'string' ? data : JSON.stringify(data)}\n\n`)
  }

  let index = 0
  const sendNext = () => {
    if (closed) return
    if (index < CHUNKS.length) {
      const content = CHUNKS[index++]
      writeEvent({
        id,
        object: 'chat.completion.chunk',
        created,
        model,
        choices: [{ index: 0, delta: { content }, finish_reason: null }],
      })
      timer = setTimeout(sendNext, delayMs)
      return
    }
    writeEvent({
      id,
      object: 'chat.completion.chunk',
      created,
      model,
      choices: [],
      usage,
    })
    writeEvent('[DONE]')
    cleanup()
    res.end()
  }

  // Send the first chunk immediately after headers for snappy TTFT.
  sendNext()
})

server.listen(port, '0.0.0.0', () => {
  console.log(`fake-llm listening on 0.0.0.0:${port}`)
})
