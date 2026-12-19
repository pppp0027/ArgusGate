# ArgusGate 控制台

使用 Node.js 22.12+ 和 npm，在仓库根目录执行

```bash
cd gateway-console
npm ci
npm run dev
```

打开 Vite 输出的本地地址，默认是 http://127.0.0.1:5173 。先按[仓库快速启动说明](../README.md)启动网关与 demo。顶栏显示进程健康状态和加载版本，默认每 5 秒刷新，也可以选择 15 秒、30 秒或暂停。暂停后仍可手动刷新。

总览支持最近 5 分钟、15 分钟和 1 小时的进程内指标。路由页可展开查看策略与灰度比例，配置快照页显示同一脱敏摘要。实例页依赖服务发现，使用 [Nacos 示例](../deploy/nacos/README.md)可查看 HTTP 与 Dubbo 实例。接口字段和采样口径见[可观测性契约](../docs/observability.md)。

配置中心页面位于 `/center`。使用部署时配置的管理令牌登录后，可以查看版本列表与结构化 Diff、编辑并校验草稿、发布、回滚、查看发布状态和筛选审计。会话通过 HttpOnly、SameSite=Strict Cookie 传递，固定 15 分钟有效，令牌不会写入浏览器存储。详细契约与错误码见[可观测性契约](../docs/observability.md#配置中心控制台)。

开发服务器将 `/actuator` 转发到 `127.0.0.1:18081`，将 `/api/v1` 转发到 `127.0.0.1:8081`，将 `/gateway` 转发到 `127.0.0.1:8080`（去除 `/gateway` 前缀）。在 `.env.development.local` 中设置 `MANAGEMENT_TARGET`、`CENTER_TARGET` 和 `GATEWAY_TARGET` 可覆盖默认地址。

`npm run build` 完成类型检查并生成 `dist/`。生产 / Compose 环境使用同源 nginx 代理（见 `nginx.conf` 与 `Dockerfile`），`/gateway/` 已关闭响应缓冲以保障 LLM SSE 流式输出，并将前端路由回退到 `index.html`。注意 `sha256Hex` 使用浏览器 `crypto.subtle`，请在 `127.0.0.1` 或 `localhost` 等安全上下文访问。

使用 `npm test` 运行 Vitest，使用 `npm run lint` 和 `npm run format:check` 检查代码。隔离 Compose 环境下的端到端测试运行方式：

```bash
./deploy/e2e/init-env.sh
docker compose -p argusgate-e2e --env-file deploy/e2e/.runtime/compose.env \
  -f deploy/docker-compose.yml -f deploy/docker-compose.e2e.yml up -d --wait nacos redis postgres fake-llm
python3 deploy/e2e/seed.py nacos
docker compose -p argusgate-e2e --env-file deploy/e2e/.runtime/compose.env \
  -f deploy/docker-compose.yml -f deploy/docker-compose.e2e.yml up -d --build --wait demo-provider-a demo-provider-b gateway-core gateway-center console
python3 deploy/e2e/seed.py center
cd gateway-console && npx playwright install chromium && set -a && . ../deploy/e2e/.runtime/secrets.env && set +a && npm run test:e2e
```
