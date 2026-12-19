import { expect, test, type Page } from '@playwright/test'

const ADMIN_TOKEN = process.env.E2E_ADMIN_TOKEN || ''
const API_KEY = process.env.E2E_API_KEY || ''

test.beforeAll(() => {
  if (!ADMIN_TOKEN || !API_KEY) {
    throw new Error('E2E_ADMIN_TOKEN and E2E_API_KEY must be set before running E2E tests')
  }
})

async function loginCenter(page: Page) {
  await page.goto('/center')
  const tokenInput = page.locator('input[name="admin-token"]')
  const workspace = page.getByText('配置管理会话')
  // Wait for initial session check to settle (isVisible() does not wait in Playwright).
  await expect(tokenInput.or(workspace)).toBeVisible()
  if (await tokenInput.isVisible()) {
    await tokenInput.fill(ADMIN_TOKEN)
    await page.getByRole('button', { name: '登录' }).click()
  }
  await expect(workspace).toBeVisible()
}

test.describe.serial('ArgusGate 控制台主流程', () => {
  test('登录配置中心并检查总览真实数据', async ({ page }) => {
    await loginCenter(page)

    await page.goto('/')
    await expect(page.getByRole('heading', { level: 1 })).toBeVisible()
    // 确认总览依赖状态和路由快照页可正常渲染，无白屏报错
    await expect(page.getByText('Nacos').first()).toBeVisible()
    await expect(page.getByText('Redis').first()).toBeVisible()

    await page.goto('/routes')
    await expect(page.getByText('demo-http')).toBeVisible()

    await page.goto('/instances')
    await expect(page.getByText('demo-provider').first()).toBeVisible()

    await page.goto('/snapshot')
    await expect(page.getByText('demo-http').first()).toBeVisible()
  })

  test('HTTP 试验台：单次 200 → 连发触发 429 → traceId 跳查日志', async ({ page }) => {
    await loginCenter(page)

    await page.goto('/playground')
    await page.getByPlaceholder('仅存浏览器内存，请求经网关业务面真实链路发送').fill(API_KEY)

    // 单次请求
    await page.getByPlaceholder('/api/demo/echo').fill('/api/demo/echo/hello')
    await page.getByRole('button', { name: '发送', exact: true }).click()

    const responseCard = page.getByRole('region', { name: '响应结果' })
    await expect(responseCard).toBeVisible()
    await expect(responseCard.getByText(/200/)).toBeVisible()

    // 点击“查日志”跳转至访问日志并按 traceId 定位
    await responseCard.getByRole('button', { name: '查日志' }).click()
    await expect(page).toHaveURL(/\/logs\?traceId=/)
    await expect(page.getByText('内存环形缓冲')).toBeVisible()
    await expect(page.getByRole('button', { name: '详情' }).first()).toBeVisible()

    // 回到试验台连发触发 429（demo-http 容量 5，连发 10 次）
    await page.goto('/playground')
    await page.getByPlaceholder('仅存浏览器内存，请求经网关业务面真实链路发送').fill(API_KEY)
    await page.getByPlaceholder('/api/demo/echo').fill('/api/demo/echo/burst')

    const countInput = page.locator('.burst-controls input').first()
    await countInput.fill('10')
    await page.getByRole('button', { name: '开始连发' }).click()

    await expect(page.getByRole('img', { name: /429 占比 [1-9]\d*/ })).toBeVisible({
      timeout: 25_000,
    })

    // 切回总览，等待至少一次 5s 采样后确认请求计数 > 0
    await page.goto('/')
    await expect
      .poll(
        async () => {
          const resp = await page.request.get('/actuator/console/metrics?window=5m')
          if (!resp.ok()) return 0
          const data = (await resp.json()) as { requestCount?: number }
          return data.requestCount ?? 0
        },
        { timeout: 15_000, intervals: [1500] },
      )
      .toBeGreaterThan(0)
  })

  test('LLM 流式试验台：SSE 输出、用量/配额回显与取消流', async ({ page }) => {
    await loginCenter(page)

    await page.goto('/playground')
    await page.getByPlaceholder('仅存浏览器内存，请求经网关业务面真实链路发送').fill(API_KEY)
    await page.getByRole('tab', { name: 'LLM 流式试验台' }).click()

    await page.getByRole('button', { name: '发送对话' }).click()
    await expect(page.getByText('API 网关是系统的统一流量入口')).toBeVisible({ timeout: 20_000 })
    await expect(page.getByText(/Prompt|prompt|Token/i).first()).toBeVisible()

    // 验证取消流（[slow] 触发 fake-llm 拉长事件间隔）
    const messageBox = page.getByPlaceholder('输入消息内容').first()
    await messageBox.fill('[slow] 请介绍网关')
    await page.getByRole('button', { name: '发送对话' }).click()
    const cancelBtn = page.getByRole('button', { name: '取消流' })
    await expect(cancelBtn).toBeVisible({ timeout: 5000 })
    await cancelBtn.click()
    await expect(page.getByText(/已取消|cancelled/i).first()).toBeVisible({ timeout: 10_000 })
  })

  test('配置中心：基于确认版本建草稿 → 校验 → 保存 → 发布 → 回滚 → 审计', async ({
    page,
    context,
  }) => {
    await loginCenter(page)

    // 读取当前确认版本详情并基于此建草稿
    await page.getByRole('button', { name: '详情' }).first().click()
    await expect(page.getByRole('button', { name: '基于此版本建草稿' })).toBeVisible()
    await page.getByRole('button', { name: '基于此版本建草稿' }).click()

    // MonacoEditor 仅按需引入 editor.api（不含查找替换插件），通过剪贴板全选粘贴修改脱敏配置 JSON
    const monacoTextbox = page.getByRole('textbox', { name: '配置 JSON 编辑器' })
    await expect(monacoTextbox).toBeVisible({ timeout: 15_000 })
    await expect(page.locator('.monaco-editor .view-lines')).toContainText('schemaVersion')

    const pubResp = await page.request.get('/api/v1/publication', {
      headers: { 'X-ArgusGate-Console': '1' },
    })
    expect(pubResp.ok()).toBeTruthy()
    const pub = (await pubResp.json()) as { confirmedVersion: { versionId: string } }
    const previewResp = await page.request.get(
      `/api/v1/config-versions/${pub.confirmedVersion.versionId}/preview`,
      { headers: { 'X-ArgusGate-Console': '1' } },
    )
    expect(previewResp.ok()).toBeTruthy()
    const preview = (await previewResp.json()) as {
      configuration: { routes: Array<Record<string, unknown>> }
    }
    const demoHttp = preview.configuration.routes.find((r) => r['route-id'] === 'demo-http')
    expect(demoHttp).toBeTruthy()
    const gray = demoHttp!.gray as Record<string, unknown>
    gray['candidate-basis-points'] = 2000
    const updatedJson = JSON.stringify(preview.configuration, null, 2) + '\n'

    await context.grantPermissions(['clipboard-read', 'clipboard-write'])
    await page.evaluate(async (text) => {
      await navigator.clipboard.writeText(text)
    }, updatedJson)
    await page.locator('.monaco-editor .view-lines').click()
    await page.keyboard.press('Control+a')
    await page.keyboard.press('Control+v')
    await expect(page.getByText('有未保存修改')).toBeVisible()

    await page.locator('#change-reason').fill('e2e bump gray basis points')
    await page.getByRole('button', { name: '校验配置' }).click()
    await expect(page.getByText(/校验通过/)).toBeVisible()

    await page.getByRole('button', { name: '保存草稿' }).click()
    await expect(page.getByText(/草稿已保存为 v/)).toBeVisible()

    // 发布草稿
    await page.getByRole('button', { name: '发布', exact: true }).click()
    const confirmPublishBtn = page.getByRole('button', { name: '确认发布' })
    await expect(confirmPublishBtn).toBeVisible()
    await expect(confirmPublishBtn).toBeEnabled()
    await page.getByPlaceholder('说明本次发布').fill('e2e publish v2')
    await confirmPublishBtn.click()
    await expect(page.getByText(/已接受发布/)).toBeVisible()

    // 等待发布任务收敛为 confirmed
    await expect
      .poll(
        async () => {
          const resp = await page.request.get('/api/v1/publication', {
            headers: { 'X-ArgusGate-Console': '1' },
          })
          if (!resp.ok()) return 'ERR'
          const data = (await resp.json()) as {
            confirmedVersion?: { versionNumber?: number } | null
            activeTask?: unknown
            task?: { status?: string } | null
          }
          if (data.activeTask) return 'BUSY'
          return `${data.task?.status ?? 'NONE'}:${data.confirmedVersion?.versionNumber ?? 0}`
        },
        { timeout: 30_000, intervals: [1000] },
      )
      .toMatch(/^PUBLISHED:[2-9]/)

    // 回到版本列表，回滚到 v1
    await page.getByRole('tab', { name: '版本列表与 Diff' }).click()
    await page.getByRole('button', { name: '刷新列表' }).click()
    const v1Row = page
      .locator('tbody tr')
      .filter({ has: page.locator('strong', { hasText: /^v1$/ }) })
    await v1Row.getByRole('button', { name: '回滚' }).click()
    const confirmRollbackBtn = page.getByRole('button', { name: '确认回滚' })
    await expect(confirmRollbackBtn).toBeVisible()
    await expect(confirmRollbackBtn).toBeEnabled()
    await page.getByPlaceholder('说明为什么回滚').fill('e2e rollback to v1')
    await confirmRollbackBtn.click()
    await expect(page.getByText(/已接受回滚/)).toBeVisible()

    // 等待回滚发布完成并检查审计记录
    await expect
      .poll(
        async () => {
          const resp = await page.request.get('/api/v1/publication', {
            headers: { 'X-ArgusGate-Console': '1' },
          })
          if (!resp.ok()) return 'ERR'
          const data = (await resp.json()) as {
            confirmedVersion?: { versionNumber?: number } | null
            activeTask?: unknown
            task?: { status?: string } | null
          }
          if (data.activeTask) return 'BUSY'
          return `${data.task?.status ?? 'NONE'}:${data.confirmedVersion?.versionNumber ?? 0}`
        },
        { timeout: 30_000, intervals: [1000] },
      )
      .toMatch(/^PUBLISHED:[3-9]/)

    await page.getByRole('tab', { name: '审计记录' }).click()
    await expect(page.getByText(/ROLLBACK|PUBLISH/i).first()).toBeVisible()
  })
})
