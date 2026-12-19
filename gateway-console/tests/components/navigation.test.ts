import { expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { createConsole } from '@/app'
import router from '@/router'

vi.mock('@/api/console', () => ({
  getHealth: async () => ({ status: 'UP' }),
  getSnapshot: async () => ({ configVersion: 7, source: 'STATIC', routes: [] }),
  getInstances: async () => ({ discoveryEnabled: false, services: [] }),
  getMetrics: async () => ({ requestCount: 0, latencyMs: {}, llm: {} }),
}))

it('通过侧栏切换四个页面并保留折叠状态', async ({ onTestFinished }) => {
  const root = document.createElement('div')
  const app = createConsole()
  await router.isReady()
  app.mount(root)
  onTestFinished(() => app.unmount())

  const toggle = root.querySelector('button')!
  toggle.click()
  for (const [path, title, content] of [
    ['/routes', '路由', '当前快照没有路由'],
    ['/instances', '实例', '未启用服务发现'],
    ['/snapshot', '配置快照', '"configVersion": 7'],
    ['/', '总览', '窗口内暂无请求'],
  ]) {
    root.querySelector<HTMLAnchorElement>(`nav a[href="${path}"]`)!.click()
    await expect.poll(() => root.querySelector('h1')?.textContent).toBe(title)
    await expect.poll(() => root.querySelector('main')?.textContent).toContain(content)
    expect(root.querySelector('nav [aria-current="page"]')?.getAttribute('href')).toBe(path)
    expect(toggle.getAttribute('aria-expanded')).toBe('false')
  }
  toggle.click()
  await nextTick()
  expect(root.querySelector('nav')?.textContent).toContain('配置快照')
})
