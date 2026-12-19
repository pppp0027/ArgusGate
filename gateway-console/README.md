# ArgusGate 控制台

使用 Node.js 22.12+ 和 npm，在仓库根目录执行

```bash
cd gateway-console
npm ci
npm run dev
```

打开 Vite 输出的本地地址，默认是 http://127.0.0.1:5173 。总览、路由、实例和配置快照页面目前展示待接入状态，可以独立于后端启动。

开发服务器将 `/actuator` 转发到 `127.0.0.1:18081`，将 `/api/v1` 转发到 `127.0.0.1:8081`。在 `.env.development.local` 中设置 `MANAGEMENT_TARGET` 和 `CENTER_TARGET` 可覆盖默认地址。

`npm run build` 完成类型检查并生成 `dist/`。生产环境使用同源 API，静态服务器需将前端路由回退到 `index.html`。

使用 `npm test` 运行 Vitest，使用 `npm run lint` 和 `npm run format:check` 检查代码。
