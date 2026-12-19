# 任务 C4：交付收口（E2E + Compose 集成 + 演示动线）

## 1. 目标

把控制台做到可交付：E2E 覆盖主流程、Compose 一键启动含控制台、
README 演示动线与截图、CI 前端构建与测试、已知限制文档化。

## 2. 前置与边界

- 前置：C1–C3 已合入。
- 控制台静态服务仅绑 127.0.0.1；不改变管理面暴露面与安全默认值。
- 不新增功能；只做集成、测试、文档与体验收尾。

## 3. 内容

- Playwright E2E：登录、总览数据、试验台限流、草稿发布回滚、LLM 流式，
  在隔离 Compose 环境运行，失败保留截图与 trace。
- Compose 增加 console 服务（nginx 静态托管 + 管理面/中心同源代理），
  健康检查与启动顺序明确；`deploy/README.md` 更新。
- CI 增加前端 job：`npm ci && npm run build && npm test`，与后端 job 并行。
- README 增加控制台章节：启动方式、5 分钟演示动线、截图（或 GIF）。
- 已知限制：单管理令牌、无多用户权限、日志内存缓冲保留时长、指标窗口上限。

## 4. 验收

- 全新克隆仓库按 README 操作：Compose 启动后浏览器打开控制台，
  5 分钟内完成演示动线全部步骤。
- E2E 与前后端测试在 CI 全绿；构建产物可复现。
- 断开 Nacos/Redis/PostgreSQL 时控制台如实降级，不白屏、不假数据。

## 5. 提交拆分建议

1. `test(console): Playwright E2E 主流程`
2. `feat(deploy): Compose 集成控制台服务`
3. `ci: 前端构建与测试 job`
4. `docs(readme): 控制台演示动线与截图`
