# 配置参考

当前 `gateway-core` 从 `gateway-core/src/main/resources/application.yml` 加载初始配置，现有字段格式保持兼容。启动时转换为完整候选并编译版本 1 的运行时快照；非法初始配置会停止启动并报告字段位置。配置中不保存 API Key 明文或真实生产凭据。

## 运行时配置更新

| 配置范围 | 是否可热更新 | 生效方式 |
|---|---|---|
| `argusgate.routes`、`argusgate.api-keys` | 是 | 通过进程内入口一起提交完整候选，校验成功后原子发布 |
| `argusgate.server.port`、`max-request-size` | 否 | 修改启动配置并重启 |
| `argusgate.upstream.connect-timeout`、`response-timeout` | 否 | 修改启动配置并重启 |

进程内入口为 `GatewayConfigStore.update(GatewayConfigCandidate)`，接收结构化的全部路由与全部 Key，不解析 YAML/JSON、不合并增量。领域模型校验单项字段，编译器统一校验路由冲突、重复标识和路由权限引用。调用方原始列表在构造候选后或提交后被修改，不会影响已发布快照。

初始版本为 `1`，成功更新在单个进程内依次递增，重启后重新从 `1` 开始；即使提交相同配置，成功更新也生成下一版本。更新结果包含 `oldVersion`、`newVersion`、`routeCount` 和 `keyCount`。非法候选不改变当前快照，也不消耗版本号，旧路由和旧 Key 继续可用。初始配置非法时因没有旧版本而启动失败。

每个请求在进入处理器时固定快照，更新后进入的新请求使用新版本；在途请求沿用原版本，包括路由匹配、鉴权和上游目标。Netty 的 400、413 拒绝请求也记录所固定的版本。配置版本只用于日志追踪，不加入客户端错误响应。

当前没有 HTTP 管理接口、Nacos 客户端、文件监听或定时刷新；直接修改 YAML 文件不会刷新运行中的配置。更新机制由自动化测试调用进程内入口验证。历史版本、持久化、审计和回滚留待后续任务。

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

完整路由列表，不得为空；每条路由的字段如下：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `route-id` | string | 是 | 路由唯一标识，不可为空或重复 |
| `path-pattern` | string | 是 | 精确路径或以 `/**` 结尾的前缀模式 |
| `methods` | string[] | 是 | 允许的 HTTP 方法，统一转为大写 |
| `upstream-uri` | URI | 是 | 只支持 `http`、`https` 的 origin 或基础路径，禁止用户名密码、查询参数和片段 |
| `strip-prefix` | int | 否（默认 `0`） | 转发前移除的路径段数，必须非负且不超过路径模式字面部分的段数 |
| `auth-policy` | string | 是，无默认值 | 严格使用 `NONE` 或 `API_KEY`；未声明或值非法时启动失败 |

同一路径模式的方法集合不得重叠，方法按大写归一化后比较。例如两条 `/api/demo/**` 路由分别允许 GET 和 POST 可以共存；都允许 GET 则拒绝配置。精确路径与前缀模式、不同长度前缀可按优先级共存。`strip-prefix` 上限示例：`/api/demo/**` 为 `2`，`/**` 和 `/` 为 `0`。

匹配规则：

- 精确路径优先于相同基础路径的前缀模式，更长前缀优先于更短前缀。
- 同一最高优先级的路径命中但方法不允许时返回 `405` 和 `Allow` 头，不回退到更宽泛的路由。
- `/api/demo/**` 匹配 `/api/demo` 及其子路径，不匹配 `/api/demolition`。
- 先匹配路由再鉴权，因此无 Key 的请求也可能先得到 404、405。
- `NONE` 路由允许公开访问，即使客户端提交了无效 Key，也不据此建立身份。
- `API_KEY` 路由要求凭据有效且该路由 ID 在凭据的 `allowed-routes` 中。

从任务 002 升级时，每条已有路由必须补充 `auth-policy`；配置不再兼容省略该字段的旧格式。

## argusgate.api-keys

完整 API Key 列表。可在没有受保护路由时留空；存在 `API_KEY` 路由但列表为空时拒绝启动或更新。`allowed-routes` 只能引用同一候选中的路由 ID。

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `key-id` | string | 是 | 稳定且唯一的凭据标识；1～128 个字母、数字、点、下划线或连字符 |
| `owner` | string | 是 | 调用方标识，字符与长度限制同 `key-id`；多个 Key 可以属于同一 owner |
| `key-hash` | string | 是 | 明文 Key 的 SHA-256 哈希，必须是 64 位小写十六进制；不允许重复哈希 |
| `status` | string | 是 | 严格使用 `ACTIVE` 或 `DISABLED` |
| `expires-at` | string | 否 | ISO-8601 时间点，如 `2030-01-02T03:04:05Z`；省略表示不过期，显式空字符串非法 |
| `allowed-routes` | string[] | 是 | 非空、无重复的既有路由 ID 列表，不支持通配符 |

身份字段的字符限制保证这些值可安全用于下游 HTTP 头和结构化日志。校验错误报告字段位置，不输出完整哈希。

允许所有 Key 已禁用或已过期时启动或更新。请求处理时检查状态和到期时间，`expires-at` 时刻起视为过期；失效凭据仍返回 401。支持同一 owner 的多把有效 Key 并存，本任务不提供自动轮换或凭据管理接口。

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

按请求记录字段 `traceId`、`configVersion`、`method`、无查询参数的 `path`、`routeId`、`status`、`durationMs`、`apiKeyId`、`owner`、`errorCode` 和 `authFailure`；缺失值使用 `-`。拒绝请求也经过同一日志过滤器。耗时以单调时钟计算，覆盖请求处理与上游响应接收，不包括响应写回完成后的网络耗时。

日志不记录请求头、查询参数、请求体、API Key 或完整哈希。鉴权失败（包括 403）只记录失败类别，不记录 `apiKeyId`、`owner`；未认证时也不会记录客户端伪造的身份。失败类别仅为 `missing`、`invalid`、`disabled`、`expired`、`forbidden`。下游自身错误的 `errorCode` 为 `-`。

请求在处理期间取消时，访问日志以 `status=499` 标记取消，不向客户端生成 HTTP 499 响应。

配置更新日志在成功时记录旧版本、新版本、路由数量和 Key 数量，在失败时记录当前版本和安全的失败原因；不记录完整配置或凭据。

## 待后续任务补充

限流、熔断、Nacos 外部配置监听、负载均衡和 LLM 相关配置尚未实现。上游响应体上限与完整优雅停机仍按任务 002 补充清单在后续任务落实。
