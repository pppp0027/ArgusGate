import { expect, it } from 'vitest'
import { nextTick } from 'vue'
import { createConsole } from '@/app'
import router from '@/router'

it('通过侧栏切换四个页面并保留折叠状态', async ({ onTestFinished }) => {
  const root = document.createElement('div')
  const app = createConsole()
  await router.isReady()
  app.mount(root)
  onTestFinished(() => app.unmount())

  const toggle = root.querySelector('button')!
  toggle.click()
  for (const [path, title, message] of [
    ['/routes', '路由', '尚未接入路由数据'],
    ['/instances', '实例', '尚未接入实例目录'],
    ['/snapshot', '配置快照', '尚未接入配置快照'],
    ['/', '总览', '尚未接入网关指标'],
  ]) {
    root.querySelector<HTMLAnchorElement>(`nav a[href="${path}"]`)!.click()
    await expect.poll(() => root.querySelector('h1')?.textContent).toBe(title)
    expect(root.querySelector('h2')?.textContent).toBe(message)
    expect(root.querySelector('nav [aria-current="page"]')?.getAttribute('href')).toBe(path)
    expect(toggle.getAttribute('aria-expanded')).toBe('false')
  }
  toggle.click()
  await nextTick()
  expect(root.querySelector('nav')?.textContent).toContain('配置快照')
})
