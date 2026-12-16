# Chat Completions 部署示例

> 当前状态（2026-12-15）：任务 014A/014B 已在隔离 Compose 中使用本地可控
> fake provider 和 Redis 实测非流式、配额、主备切换、SSE 取消/背压/超时与压测基线，
> 未调用任何真实收费模型。实际结果、缺陷和限制见
> [故障演练](../../docs/fault-drills.md)与[压测记录](../../docs/benchmark.md)；
> 隔离环境见[演练说明](../drill/README.md)。

[application-llm.yml](application-llm.yml) 用两个静态 provider 和一个逻辑模型演示配置。生产默认 HTTPS，占位域名使用 `.invalid`，部署时必须替换为获授权的服务。价格仅作示意，示例币种为美元，1 美元等于 1,000,000 微单位。单价按每百万 Token 的微单位填写。价格快照在启动时固定，可能与实际账单不同。

## 本地离线验收

在仓库根目录运行，Maven 依赖需已缓存。Java 测试启动随机端口假模型与网关，使用内存配额适配器。独立 Lua 测试直接加载生产脚本，用内存命令桩验证过期、降额、幂等、跨日和大整数结算。它可用 Lua 5.1 兼容解释器运行，也可使用带 LuaJIT 的 Neovim。

```bash
mvn -o test
nvim --headless -u NONE -i NONE -l gateway-core/src/test/lua/token-quota-contract.lua
git diff --check
```

## 部署准备

1. 将 `LLM_REDIS_HOST`、`LLM_REDIS_PASSWORD`、`LLM_PROVIDER_A_BASE_URL`、`LLM_PROVIDER_B_BASE_URL`、`LLM_PROVIDER_A_API_KEY`、`LLM_PROVIDER_B_API_KEY` 通过部署系统注入网关。基础地址允许固定路径，网关追加 `/v1/chat/completions`。不要再把该后缀写入基础地址。
2. 将独立的客户端凭据保存在客户端，网关只接收其 SHA-256 小写十六进制摘要 `LLM_CLIENT_KEY_SHA256`。不要复用 provider 凭据。将 `model-a`、`model-b`、额度、价格和超时替换为本次部署的值。
3. 在网关启动参数中使用 `--spring.config.additional-location=file:./deploy/llm/application-llm.yml`。保持 Nacos 关闭时，示例路由和 Key 列表会替换默认列表。启用 Nacos 时，网关仅从该文件读取启动设置，远端完整配置要包含路由和 Key 摘要。
4. 如果使用配置中心，在中心启动配置声明能力和 ID 白名单，逐实例核对后再发布。中心不接收 provider 地址、凭据和价格。新增 provider 时先滚动更新网关，再开放中心白名单。移除时先撤销动态引用并等待在途请求结束。

```yaml
argusgate:
  center:
    gateway-capabilities:
      rate-limit: true
      llm: true
      llm-provider-ids: [provider-a, provider-b]
```

客户端以 `POST /v1/chat/completions` 发送 `application/json`，使用 Bearer 或 `X-API-Key` 鉴权。将 `stream` 改为 `false` 可检查非流式用量。反向代理须禁用响应缓冲，并为长流留出足够的超时时间。

```json
{"model":"chat-default","messages":[{"role":"user","content":"hello"}],"max_completion_tokens":8,"stream":true}
```

任务 013 收尾时未启动真实 Compose、执行真实 Redis 脚本、调用收费模型、发布 Nacos 配置或注册实例；该历史状态已由 2026-12-15 的 014A 隔离 Compose 演练部分推进：真实 Redis 脚本、Nacos 配置发布/回滚、中心能力白名单、fake provider 主备切换与 SSE 边界已有实际容器证据，但真实收费模型、真实第三方 provider、生产多实例配额并发和长时间 soak 仍未验证。执行[真实演练](../../docs/tasks/013-llm-gateway-extension.md#14-后续真实演练边界)前仍需当次明确批准，使用隔离配置和低额度凭据。回滚配置不会撤销已产生的费用。
