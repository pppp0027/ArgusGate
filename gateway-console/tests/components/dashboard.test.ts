import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { createConsole } from '@/app'
import router from '@/router'
import { client } from '@/api/client'
import { useMetricsStore } from '@/stores/metrics'

const empty = {
  routeIds: ['zhimesh', 'other'],
  requestCount: 0,
  qps: [],
  latencyMs: { p50: 0, p95: 0, p99: 0 },
  rateLimitRejected: 0,
  circuitOpened: 0,
  llm: { requests: 0, totalTokens: 0, activeStreams: 0, costMicrounits: 0 },
}
let app: ReturnType<typeof createConsole>
let root: HTMLElement
const get = vi.spyOn(client, 'get')

beforeEach(async () => {
  root = document.createElement('div')
  app = createConsole()
  await router.push('/')
  await router.isReady()
  get.mockReset().mockImplementation(async (path, options) => {
    if (path === '/health')
      return {
        data: {
          status: 'UP',
          components: { argusgateReadiness: { details: { configVersion: 7, components: [] } } },
        },
      }
    const params = options?.params as { window: string; routeId?: string }
    return { data: { ...empty, ...params } }
  })
})
afterEach(() => {
  app.unmount()
  vi.useRealTimers()
})

it('显示空态，切换窗口并暂停和恢复刷新', async () => {
  vi.useFakeTimers()
  app.mount(root)
  await vi.advanceTimersByTimeAsync(0)
  expect(root.textContent).toContain('窗口内暂无请求')
  expect(root.textContent).toContain('配置版本 7')
  const buttons = root.querySelectorAll<HTMLButtonElement>('.toolbar button')
  buttons[1]!.click()
  await nextTick()
  expect(get).toHaveBeenCalledWith(
    '/console/metrics',
    expect.objectContaining({ params: { window: '15m' } }),
  )
  expect(buttons[1]!.getAttribute('aria-pressed')).toBe('true')
  const interval = root.querySelector('select')!
  interval.value = '0'
  interval.dispatchEvent(new Event('change'))
  await nextTick()
  get.mockClear()
  await vi.advanceTimersByTimeAsync(15000)
  expect(get).not.toHaveBeenCalled()
  interval.value = '5'
  interval.dispatchEvent(new Event('change'))
  await nextTick()
  await vi.advanceTimersByTimeAsync(5000)
  expect(get).toHaveBeenCalledTimes(2)
})

it('保留 503 响应中的就绪原因与降级依赖', async () => {
  get.mockResolvedValueOnce({
    status: 503,
    data: {
      status: 'DOWN',
      components: {
        argusgateReadiness: {
          details: {
            reason: 'redis_not_connected',
            components: [{ dependency: 'redis', state: 'down', lastSuccess: null }],
          },
        },
      },
    },
  })
  app.mount(root)
  await expect
    .poll(() => root.querySelector('[role=alert]')?.textContent)
    .toContain('redis_not_connected')
  expect(root.querySelector('.dependencies')?.textContent).toContain('Redis不可用')
  expect(root.querySelector('.health .down')).toBeTruthy()
})

it('旧窗口的迟到响应不会覆盖新窗口', async () => {
  app.mount(root)
  await expect.poll(() => root.textContent).toContain('窗口内暂无请求')
  const store = useMetricsStore()
  let finish!: () => void
  get.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = () => resolve({ data: { ...empty, window: '15m' } })
      }),
  )
  const pending = store.select('15m')
  await store.select('1h')
  finish()
  await pending
  expect(store.data?.window).toBe('1h')
})

it.each([
  [401, '身份认证'],
  [403, '访问被拒绝'],
  [503, '暂时不可用'],
  [undefined, '无法连接'],
] as const)('指标请求失败 %s 后可重试', async (status, message) => {
  get
    .mockResolvedValueOnce({ data: { status: 'UP' } })
    .mockRejectedValueOnce({ isAxiosError: true, response: { status } })
  app.mount(root)
  await expect.poll(() => root.querySelector('[role=alert]')?.textContent).toContain(message)
  root.querySelector<HTMLButtonElement>('[role=alert] button')!.click()
  await expect.poll(() => root.textContent).toContain('窗口内暂无请求')
})

it('按路由切换指标并在更换窗口后保留选择', async () => {
  app.mount(root)
  const select = () => root.querySelector<HTMLSelectElement>('select[aria-label="指标路由"]')!
  await expect.poll(() => select()?.options.length).toBe(3)
  select().value = 'zhimesh'
  select().dispatchEvent(new Event('change'))
  await nextTick()
  expect(get).toHaveBeenCalledWith(
    '/console/metrics',
    expect.objectContaining({ params: { window: '5m', routeId: 'zhimesh' } }),
  )
  await useMetricsStore().select('15m')
  expect(select().value).toBe('zhimesh')
  expect(get).toHaveBeenCalledWith(
    '/console/metrics',
    expect.objectContaining({ params: { window: '15m', routeId: 'zhimesh' } }),
  )
  select().value = ''
  select().dispatchEvent(new Event('change'))
  await nextTick()
  expect(get).toHaveBeenLastCalledWith(
    '/console/metrics',
    expect.objectContaining({ params: { window: '15m' } }),
  )
})
