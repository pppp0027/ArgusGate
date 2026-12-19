# 任务 C3：试验台与日志查询（HTTP/Dubbo + LLM SSE + traceId 检索）

## 1. 目标

交付请求试验台与排障能力：HTTP/Dubbo 路由一键调用与连发限流演示、
LLM Chat 流式试验台与配额结算回显、访问日志按 traceId/路由/状态检索。

## 2. 前置与边界

- 前置：C1 已合入；C2 登录会话复用（试验台需登录）。
- 测试 Key 只存浏览器内存，不落盘、不进日志；请求经网关业务面真实链路，
  不新增绕过鉴权/限流的后门接口。
- 日志查询只读、脱敏、分页有界；不暴露原始 owner/IP/Key。

## 3. 后端补齐

- 访问日志查询接口（管理面）：内存环形缓冲（容量与保留时长有界并写明），
  按 traceId、路由、状态、时间范围过滤，字段与访问日志契约一致。
- LLM 配额只读接口：按 Key 哈希标识查询当日用量、余量、成本累计。
- 契约与脱敏审查、自动化测试同 C1 标准。

### 结构影响说明（步骤 1 后端）

- **新增状态所有者**：`AccessLogBuffer`（唯一职责：有界并发环形缓冲，默认容量 `1000` 条、保留时长 `30m`，保存脱敏后的 `AccessLogEntry` 并提供只读过滤分页查询）；LLM 当日成本累计复用现有 Redis 配额窗口状态（`token-quota-v1.lua` 新增 `cost` 字段与只读 `read` 操作），不新增第二真相源。
- **锁、监听器、生命周期与外部客户端**：`AccessLogBuffer` 仅用短 `synchronized` 保护环形数组读写；不新增监听器、后台线程、生命周期钩子或外部客户端；不修改 `GatewayConfigStore` 与 `MicrometerGatewayMetrics`。
- **职责变化**：`AccessLogFilter` 仅在既有写日志处可选追加脱敏条目到 `AccessLogBuffer`（构造器重载，默认无参保持兼容）；`ApiKeyAuthenticator` 仅新增按 `keyHash` 恒定时间查找 `ApiKeyIdentity` 的只读方法（供管理面内部定位配额窗口，不对外返回身份明文）；`LlmAccounting` / `TokenQuota` / `RedisTokenQuota` 仅透传结算成本微单位与只读快照；`ConsoleEndpoint` 仅新增 `logs` 与 `llm-quota` 两个只读资源分发。
- **保持不变的外部契约**：既有 SLF4J 访问日志格式、`/actuator/console/metrics`、`/actuator/console/instances`、`/actuator/configsnapshot` 与业务面请求处理契约均不变。

## 4. 前端页面

- 请求试验台：路由选择（来自快照）、方法/路径/Header/Body 编辑、测试 Key
  输入、发送与响应展示（状态、耗时、traceId、响应头/体）；连发 N 次
  （可设并发与间隔）结果统计，429 占比可视化。
- Dubbo 试验：JSON 参数数组编辑与结果展示，参数校验错误可读化。
- LLM 试验台：模型选择、消息编辑、流式开关；SSE 打字机渲染、首事件
  延迟、Token 用量、成本与配额余量回显；取消按钮验证流取消。
- 日志查询：过滤表单 + 结果表 + traceId 详情抽屉；从试验台结果一键跳查。

## 5. 非目标

- 不做压测工具（连发上限有界，防误用）；不做日志长期存储与告警。
- 不调用真实收费模型做默认演示（fake provider 或用户自备凭据）。

## 6. 验收

- 演示动线：发请求 200→连发触发 429→查日志按 traceId 定位→
  LLM 流式输出并看到结算→取消流后配额状态正确。
- 日志缓冲满时旧数据淘汰且查询不报错；敏感字段不出现在接口响应中。
- 前端单测覆盖 SSE 解析与连发统计；后端日志/配额接口测试齐全。

## 7. 提交拆分建议

1. `feat(core): 访问日志查询与 LLM 配额只读接口`
2. `feat(console): HTTP/Dubbo 请求试验台`
3. `feat(console): LLM 流式试验台`
4. `feat(console): 访问日志检索与 traceId 详情`
