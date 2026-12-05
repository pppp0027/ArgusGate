# 配置参考

当前 `gateway-core` 使用静态配置，位于 `gateway-core/src/main/resources/application.yml`。启动时完成配置校验，非法配置会停止启动并报告字段位置。配置中不保存 API Key 明文或真实生产凭据。

## argusgate.server

| 配置项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `port` | int | `8080` | Netty HTTP 监听端口；`0` 表示系统分配随机端口，主要用于测试 |
| `max-request-size` | DataSize | `1MB` | 单个请求体上限，超过返回 `413 PAYLOAD_TOO_LARGE`，不会先完整聚合超大请求 |

`port` 必须为 `0` 到 `65535`。`max-request-size` 必须为正数且不超过 `2147483647B`。

## argusgate.upstream

| 配置项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `connect-timeout` | Duration | `2s` | 建立上游连接的超时时间；连接超时返回 `502 BAD_GATEWAY` |
| `response-timeout` | Duration | `3s` | 从发起请求到完整接收响应体的总时限，超时返回 `504 GATEWAY_TIMEOUT` |

两个超时都必须至少为 `1ms`。

## argusgate.routes

静态路由列表，每条路由的字段如下：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `route-id` | string | 是 | 路由唯一标识，不可为空或重复 |
| `path-pattern` | string | 是 | 精确路径或以 `/**` 结尾的前缀模式 |
| `methods` | string[] | 是 | 允许的 HTTP 方法，统一转为大写 |
| `upstream-uri` | URI | 是 | 只支持 `http`、`https` 的 origin 或基础路径，禁止用户名密码、查询参数和片段 |
| `strip-prefix` | int | 否（默认 `0`） | 转发前移除的路径段数，必须非负 |
| `auth-policy` | string | 是，无默认值 | 严格使用 `NONE` 或 `API_KEY`；未声明或值非法时启动失败 |

匹配规则：

- 精确路径优先于相同基础路径的前缀模式，更长前缀优先于更短前缀。
- 同一最高优先级的路径命中但方法不允许时返回 `405` 和 `Allow` 头，不回退到更宽泛的路由。
- `/api/demo/**` 匹配 `/api/demo` 及其子路径，不匹配 `/api/demolition`。
- 先匹配路由再鉴权，因此无 Key 的请求也可能先得到 404、405。
- `NONE` 路由允许公开访问，即使客户端提交了无效 Key，也不据此建立身份。
- `API_KEY` 路由要求凭据有效且该路由 ID 在凭据的 `allowed-routes` 中。

从任务 002 升级时，每条已有路由必须补充 `auth-policy`；配置不再兼容省略该字段的旧格式。

## argusgate.api-keys

静态 API Key 列表。可在没有受保护路由时留空；存在 `API_KEY` 路由但列表为空时启动失败。

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `key-id` | string | 是 | 稳定且唯一的凭据标识；1～128 个字母、数字、点、下划线或连字符 |
| `owner` | string | 是 | 调用方标识，字符与长度限制同 `key-id`；多个 Key 可以属于同一 owner |
| `key-hash` | string | 是 | 明文 Key 的 SHA-256 哈希，必须是 64 位小写十六进制；不允许重复哈希 |
| `status` | string | 是 | 严格使用 `ACTIVE` 或 `DISABLED` |
| `expires-at` | string | 否 | ISO-8601 时间点，如 `2030-01-02T03:04:05Z`；省略表示不过期，显式空字符串非法 |
| `allowed-routes` | string[] | 是 | 非空、无重复的既有路由 ID 列表，不支持通配符 |

身份字段的字符限制保证这些值可安全用于下游 HTTP 头和结构化日志。校验错误报告字段位置，不输出完整哈希。

允许所有 Key 已禁用或已过期时启动。请求处理时检查状态和到期时间，`expires-at` 时刻起视为过期；失效凭据仍返回 401。支持同一 owner 的多把有效 Key 并存，本任务不提供自动轮换或凭据管理接口。

客户端通过单个 `X-API-Key` 请求头传递 Key。值必须为 1～256 个可打印且非空白的 ASCII 字符（`0x21`～`0x7e`），不做 trim；重复头、空值、过长值或非法字符均被拒绝。网关计算 SHA-256 后以 `MessageDigest.isEqual` 比较摘要，不记录明文或完整哈希。

## 配置示例

以下配置将 `/api/demo/**` 去掉前两段转发给示例服务，并启用 API Key 鉴权：

```yaml
argusgate:
  server:
    port: 8080
    max-request-size: 1MB
  upstream:
    connect-timeout: 2s
    response-timeout: 3s
  routes:
    - route-id: demo-http
      path-pattern: /api/demo/**
      methods: [GET, POST]
      upstream-uri: http://localhost:8082
      strip-prefix: 2
      auth-policy: API_KEY
  api-keys:
    - key-id: local-demo
      owner: local
      key-hash: ${ARGUSGATE_DEMO_API_KEY_HASH:}
      status: ACTIVE
      allowed-routes: [demo-http]
```

启动前必须设置环境变量 `ARGUSGATE_DEMO_API_KEY_HASH`，未设置时空哈希会导致启动失败。生成本地随机演示 Key 和哈希的命令见 [README](../README.md)。明文 Key 只供客户端使用，无需传给网关进程；示例凭据仅限本地使用。

Spring 配置列表被更高优先级的配置来源覆盖时，应完整提供该列表项的必填字段，不能假定其余字段会与低优先级列表自动合并。

## 转发请求与响应头

- 透传请求方法、查询参数、请求体和端到端头；过滤逐跳头及 `Connection` 声明的其他逐跳头。
- `Host`、`Content-Length` 由转发客户端重新生成。
- `X-Trace-Id` 合法值只包含字母、数字、连字符和下划线，长度 1～64；缺失或非法时生成 UUID，响应中始终使用网关确认的 traceId。
- 追加 `X-Forwarded-For`，设置 `X-Forwarded-Host` 和 `X-Forwarded-Proto: http`。
- 所有路由在转发时移除 `X-API-Key`，不向下游传递原始凭据。
- 移除客户端的 `X-Gateway-Api-Key-Id`、`X-Gateway-Owner`。认证成功后以可信身份重建这两个头，公开路由不设置身份头。
- `demo-provider` 回显 `apiKeyId`、`owner`，未认证时为 `null`，不回显 API Key 请求头。

## 转发与错误行为

网关自身错误统一为 JSON：`{"code":"...","message":"...","traceId":"..."}`，响应带 `X-Trace-Id`。

| 场景 | HTTP 状态码 | code / 额外头 |
|---|---:|---|
| 请求格式非法 | 400 | `BAD_REQUEST` |
| Key 缺失、格式非法、不存在、禁用或过期 | 401 | `UNAUTHORIZED`；`WWW-Authenticate: ApiKey realm="ArgusGate"` |
| 身份有效，但无路由权限 | 403 | `FORBIDDEN` |
| 路由不存在 | 404 | `ROUTE_NOT_FOUND` |
| 方法不允许 | 405 | `METHOD_NOT_ALLOWED`；`Allow` |
| 请求体超限 | 413 | `PAYLOAD_TOO_LARGE` |
| 网关内部处理失败或重复执行下一步 | 500 | `INTERNAL_ERROR` |
| 连接超时、连接失败或其他上游调用异常 | 502 | `BAD_GATEWAY` |
| 上游未在总时限内返回完整响应 | 504 | `GATEWAY_TIMEOUT` |

所有 401 使用相同错误内容，不通过响应区分凭据状态。鉴权失败不调用上游。下游正常返回的 4xx、5xx 状态码和响应体原样透传，也不会被标记为网关自身错误。

## 访问日志

按请求记录字段 `traceId`、`method`、无查询参数的 `path`、`routeId`、`status`、`durationMs`、`apiKeyId`、`owner`、`errorCode` 和 `authFailure`；缺失值使用 `-`。拒绝请求也经过同一日志过滤器。耗时以单调时钟计算，覆盖请求处理与上游响应接收，不包括响应写回完成后的网络耗时。

日志不记录请求头、查询参数、请求体、API Key 或完整哈希。鉴权失败（包括 403）只记录失败类别，不记录 `apiKeyId`、`owner`；未认证时也不会记录客户端伪造的身份。失败类别仅为 `missing`、`invalid`、`disabled`、`expired`、`forbidden`。下游自身错误的 `errorCode` 为 `-`。

请求在处理期间取消时，访问日志以 `status=499` 标记取消，不向客户端生成 HTTP 499 响应。

## 待后续任务补充

限流、熔断、配置热更新、负载均衡和 LLM 相关配置尚未实现。上游响应体上限、完整优雅停机和路由冲突校验仍按任务 002 补充清单在后续任务落实。
