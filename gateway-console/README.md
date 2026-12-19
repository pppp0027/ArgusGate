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

开发服务器将 `/actuator` 转发到 `127.0.0.1:18081`，将 `/api/v1` 转发到 `127.0.0.1:8081`。在 `.env.development.local` 中设置 `MANAGEMENT_TARGET` 和 `CENTER_TARGET` 可覆盖默认地址。

`npm run build` 完成类型检查并生成 `dist/`。生产环境使用同源 API，静态服务器需将前端路由回退到 `index.html`。

使用 `npm test` 运行 Vitest，使用 `npm run lint` 和 `npm run format:check` 检查代码。
