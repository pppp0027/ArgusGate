# 配置参考

`gateway-core` 有两种配置来源，由 `argusgate.nacos.enabled` 选择：

- 默认关闭：从 `gateway-core/src/main/resources/application.yml` 加载静态配置，现有字段格式保持兼容。
- 启用 Nacos：从 Nacos 读取一份完整 JSON 配置并订阅变更，YAML 中的 `argusgate.routes`、`argusgate.api-keys` 不再作为候选来源。

两种来源都先转换为完整候选，再编译版本 1 的运行时快照；非法初始配置会停止启动并报告字段位置，不加载部分配置。配置中不保存 API Key 明文或真实生产凭据。

## 运行时配置更新

| 配置范围 | 是否可热更新 | 生效方式 |
|---|---|---|
| `argusgate.routes`、`argusgate.api-keys` | 是 | 通过进程内入口一起提交完整候选，或由 Nacos 通知整份 JSON 更新，校验成功后原子发布 |
| `argusgate.server.port`、`max-request-size` | 否 | 修改启动配置并重启 |
| `argusgate.upstream.connect-timeout`、`response-timeout` | 否 | 修改启动配置并重启 |
| `argusgate.nacos.*` | 否 | 修改启动配置并重启 |

静态模式下的进程内入口为 `GatewayConfigStore.update(GatewayConfigCandidate)`，接收结构化的全部路由与全部 Key，不解析 YAML/JSON、不合并增量。领域模型校验单项字段，编译器统一校验路由冲突、重复标识和路由权限引用。调用方原始列表在构造候选后或提交后被修改，不会影响已发布快照。

初始版本为 `1`，成功更新在单个进程内依次递增，重启后重新从 `1` 开始；静态模式的进程内入口即使提交相同配置也生成下一版本。更新结果包含 `oldVersion`、`newVersion`、`routeCount` 和 `keyCount`。非法候选不改变当前快照，也不消耗版本号，旧路由和旧 Key 继续可用。初始配置非法时因没有旧版本而启动失败。

Nacos 模式额外维护两个内容摘要：最近处理摘要和当前生效摘要，以来源内容的全量 SHA-256 作为来源修订。更新器以有界单线程串行处理通知，待处理槽只保留最新内容。相同内容不重复发布；已拒绝的相同非法内容不重复解析和刷新同类拒绝日志；内容 A 被合法内容 C 替换后再次发布 A，会作为新的成功更新发布，因为此时 A 已不是当前生效内容。Nacos 的空内容、非法 JSON 或编译失败都不改变当前快照，也不消耗版本号。请求日志中的 `configVersion` 是进程内版本，来源与修订只记录短前缀，用于区分“收到过什么”和“正在使用什么”。

每个请求在进入处理器时固定快照，更新后进入的新请求使用新版本；在途请求沿用原版本，包括路由匹配、鉴权和上游目标。Netty 的 400、413 拒绝请求也记录所固定的版本。配置版本只用于日志追踪，不加入客户端错误响应。

除 Nacos 外，当前没有 HTTP 管理接口或文件监听；直接修改 YAML 文件不会刷新运行中的配置。历史版本、持久化、审计和回滚留待后续任务。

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

## argusgate.nacos

Nacos 客户端只存在于 `gateway-core` 与 `demo-provider`，固定 3.3.0，不引入 Spring Cloud Alibaba。默认关闭；关闭时不创建任何 Nacos 客户端，静态 YAML 配置中的 `lb://` 目标会被拒绝。

| 配置项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `enabled` | boolean | `false` | 启用后从 Nacos 读取配置并订阅服务实例 |
| `server-addr` | string | `127.0.0.1:8848` | 一个或逗号分隔的 `host:port`；SDK 使用 `8848` 并通过偏移自动连接 gRPC `9848`，不是控制台端口 |
| `namespace` | string | `public` | namespace ID，不是显示名 |
| `username` | string | 无 | 启用时必填；不提供默认凭据 |
| `password` | string | 无 | 启用时必填；错误信息不回显值 |
| `config.data-id` | string | `argusgate-gateway.json` | 完整 JSON 配置的 Data ID |
| `config.group` | string | `ARGUSGATE` | 配置分组 |
| `config.timeout` | Duration | `5s` | 单次读取与监听的请求超时，范围 `1ms`～`5m` |
| `discovery.group` | string | `DEFAULT_GROUP` | 服务实例分组；启用 demo 注册时 `DEMO_NACOS_GROUP` 必须与此值相同 |
| `discovery.initial-retry-delay` | Duration | `1s` | 订阅或实例同步失败后的首次退避，范围 `1ms`～`5m` |
| `discovery.max-retry-delay` | Duration | `30s` | 退避上限，必须不小于初始值，范围 `1ms`～`5m` |
| `discovery.jitter` | double | `0.2` | 退避抖动比例，范围 `0`～`1`；实际延迟不超过最大间隔 |

`discovery.group` 同时决定 `lb://` 订阅的实例分组。启用 `demo-provider` 的可选注册时，其注册分组 `DEMO_NACOS_GROUP`（默认 `DEFAULT_GROUP`）必须与网关的 `argusgate.nacos.discovery.group` 相同；只改一侧会导致网关订阅不到实例并返回 503。

启用后首次读取直接查询 Nacos 服务端，不使用普通配置查询的 failover/本地快照回退。Nacos 不可达、配置缺失、内容为空、JSON 非法或编译失败都会使网关启动失败，不会退回 YAML 或 SDK 磁盘缓存。启动成功后才激活变更通知；启动失败会释放已创建的监听与客户端。

服务发现订阅与配置发布分开：成功发布的路由快照决定订阅哪些 `lb://` 服务。订阅失败或实例拉取失败按上述退避重试，单个服务同时最多一个待执行重试；连接恢复只表示可以重新尝试，不表示数据已经同步。实例列表全部为空是合法结果，会清空该服务目录；断连或拉取失败保留最后一次成功列表。退出时先停止 Netty，再拒绝配置发布，随后取消订阅与重试并关闭客户端。

## argusgate.routes

完整路由列表，不得为空；每条路由的字段如下：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `route-id` | string | 是 | 路由唯一标识，不可为空或重复 |
| `path-pattern` | string | 是 | 精确路径或以 `/**` 结尾的前缀模式 |
| `methods` | string[] | 是 | 允许的 HTTP 方法，统一转为大写 |
| `upstream-uri` | URI | 是 | 静态目标为 `http`、`https` 的 origin 或基础路径；服务目标为 `lb://服务名[/基础路径]`，仅在启用服务发现时允许 |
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

`lb://` 服务名只允许字母、数字、点、下划线或连字符，不允许端口、用户信息、查询参数和片段；可选基础路径必须以 `/` 开头。静态目标与 `lb://` 目标都不能携带用户名密码或查询参数。请求转发前先按路由 `strip-prefix` 改写路径，再与服务目标的基础路径拼接；每次请求按服务目录选择实例，服务名和实例稳定标识写入访问日志。目录为空或没有可选中实例时返回 `503 SERVICE_UNAVAILABLE`；已经选中实例后的连接失败仍为 `502`、响应超时仍为 `504`，不会因为目录中还有其他实例而自动重试。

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

## Nacos JSON 配置格式

Nacos 中 `argusgate.nacos.config.data-id` 指向的 Data ID 保存一个完整 JSON 对象，UTF-8 编码且不超过 1 MiB：

```json
{
  "schemaVersion": 1,
  "routes": [
    {
      "route-id": "demo-http",
      "path-pattern": "/api/demo/**",
      "methods": ["GET", "POST"],
      "upstream-uri": "lb://demo-provider",
      "strip-prefix": 2,
      "auth-policy": "API_KEY"
    }
  ],
  "api-keys": [
    {
      "key-id": "local-demo",
      "owner": "local",
      "key-hash": "<64 位小写 SHA-256>",
      "status": "ACTIVE",
      "allowed-routes": ["demo-http"]
    }
  ]
}
```

- 顶层只允许 `schemaVersion`、`routes`、`api-keys`；三者都必填，`schemaVersion` 必须是数字 `1`。
- `routes` 和 `api-keys` 使用与 YAML 相同的字段名、类型和校验规则；字段名采用 kebab-case，数组不得为 `null`。
- 未知字段、重复字段、类型错误、尾随内容、空内容、超过大小上限、重复路由 ID、重复 Key 哈希和非法权限引用都会被拒绝。
- 拒绝信息包含 JSON 路径（如 `$.routes[0].upstream-uri`）和安全原因，不回显完整配置、Key 哈希或凭据。
- Nacos 内容是唯一候选来源，不做 YAML 与 JSON 的字段合并；每次发布都必须是完整配置。

完整示例见 [deploy/nacos/argusgate-gateway.json](deploy/nacos/argusgate-gateway.json)，其中哈希是故意不可用的占位值，本地演练前必须替换，替换步骤见 [deploy/nacos/README.md](deploy/nacos/README.md)。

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
| 服务目标没有可选实例，或实例列表为空 | 503 | `SERVICE_UNAVAILABLE` |
| 上游未在总时限内返回完整响应 | 504 | `GATEWAY_TIMEOUT` |

所有 401 使用相同错误内容，不通过响应区分凭据状态。鉴权失败不调用上游。下游正常返回的 4xx、5xx 状态码和响应体原样透传，也不会被标记为网关自身错误。

## 访问日志

按请求记录字段 `traceId`、`configVersion`、`method`、无查询参数的 `path`、`routeId`、`upstreamService`、`upstreamInstance`、`status`、`durationMs`、`apiKeyId`、`owner`、`errorCode` 和 `authFailure`；缺失值使用 `-`。静态目标或尚未选择实例时 `upstreamService`、`upstreamInstance` 为 `-`；已选择实例后即使连接失败也记录服务名与实例稳定标识。`upstreamInstance` 只写入 1～256 个字母、数字、点、下划线、连字符或冒号组成的稳定实例标识；不满足的实例在目录层被单独过滤，不参与选择，过滤日志只记录拒绝数量，以保证 `key=value` 日志字段可稳定解析。拒绝请求也经过同一日志过滤器。耗时以单调时钟计算，覆盖请求处理与上游响应接收，不包括响应写回完成后的网络耗时。

日志不记录请求头、查询参数、请求体、API Key 或完整哈希。鉴权失败（包括 403）只记录失败类别，不记录 `apiKeyId`、`owner`；未认证时也不会记录客户端伪造的身份。失败类别仅为 `missing`、`invalid`、`disabled`、`expired`、`forbidden`。下游自身错误的 `errorCode` 为 `-`。

请求在处理期间取消时，访问日志以 `status=499` 标记取消，不向客户端生成 HTTP 499 响应。

配置更新日志在成功时记录旧版本、新版本、路由数量和 Key 数量，Nacos 模式还记录来源和修订摘要短前缀；在失败时记录当前版本和安全的失败原因，不记录完整配置或凭据。服务发现日志只在连接状态变化、同步失败和恢复时记录，避免按请求或按轮询刷屏；日志不含 Nacos 地址、凭据或完整实例列表。

## 待后续任务补充

限流、熔断、上游失败重试、主动健康检查与 LLM 相关配置尚未实现。上游响应体上限与完整优雅停机仍按任务 002 补充清单在后续任务落实。
