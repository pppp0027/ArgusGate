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
| `argusgate.redis.*`、`failure-mode` | 否 | 修改启动配置并重启；路由限流策略随完整配置热更新 |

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

## argusgate.redis

Redis 限流是可选能力，默认关闭。关闭时不创建 Lettuce 客户端，也不校验已经成功绑定的 Redis 参数语义；此时任何路由声明 `rate-limit` 都会使初始配置启动失败、进程内更新或 Nacos 更新被拒绝，旧快照和版本号保持不变。启用后启动阶段完成一次连通性检查，连接或鉴权失败使网关启动失败；运行中断连不退出进程，按 `failure-mode` 处理。

| 配置项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `enabled` | boolean | `false` | 启用 Redis 令牌桶限流并创建 Lettuce 客户端 |
| `host` | string | `127.0.0.1` | Redis 地址；非空且不含空白或控制字符；建议通过 `REDIS_HOST` 注入 |
| `port` | int | `6379` | Redis 端口，`1`～`65535` |
| `username` | string | 空 | 可选 ACL 用户名；为空时只发送密码 |
| `password` | string | 空 | 必须通过 `REDIS_PASSWORD` 等环境变量注入；仓库和日志不得包含真实值，错误不回显密码 |
| `database` | int | `0` | Redis 逻辑库，`0`～`15` |
| `ssl` | boolean | `false` | 是否使用 TLS 连接 |
| `connect-timeout` | Duration | `2s` | 启动连接和网络连接超时，范围 `1ms`～`5m` |
| `command-timeout` | Duration | `200ms` | 单次脚本执行与脚本加载超时，范围 `1ms`～`5m`；超时后不自动重试 |
| `max-in-flight` | int | `256` | 同时执行的限流检查上限，`1`～`65536`；达到上限立即按失败模式处理，不排队 |
| `failure-mode` | string | `FAIL_OPEN` | 只允许 `FAIL_OPEN` 或 `FAIL_CLOSED`，是启动配置；通过 `ARGUSGATE_REDIS_FAILURE_MODE` 覆盖，未设置时为 `FAIL_OPEN` |

`FAIL_OPEN` 在 Redis 不可用、命令超时、脚本返回非法或并发上限已满时放行请求，并记录 `rateLimitOutcome=degraded`；它优先保证可用性，但故障期间不能保证限流强度。`FAIL_CLOSED` 对同类故障返回 `503 RATE_LIMIT_UNAVAILABLE`，不调用上游；它优先保护下游，但会把 Redis 故障放大为限流路由不可用。未配置限流的路由不受 Redis 故障影响。Redis 恢复后后续请求自动恢复判断，不需要重启网关。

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
| `rate-limit` | object | 否 | 令牌桶限流策略；缺失表示不限流，出现时四个子字段全部必填，不使用隐含默认值 |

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

### 路由 rate-limit 策略

YAML 使用时长字符串，Nacos JSON 使用整数毫秒字段 `refill-period-ms`；两种来源进入同一份配置快照。

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `capacity` | int | 是 | 桶容量，即允许的突发量，`1`～`1000000` |
| `refill-tokens` | int | 是 | 每个补充周期补充的令牌数，`1`～`1000000` |
| `refill-period` / `refill-period-ms` | Duration / int | 是 | 补充周期，`100ms`～`1d`（JSON 为 `100`～`86400000`） |
| `dimension` | string | 是 | 只允许 `ROUTE`、`API_KEY`、`OWNER`、`CLIENT_IP` |

每个请求固定消耗 1 个令牌；长期平均速率由 `refill-tokens / refill-period` 决定。桶初始为满桶，补充量按经过时间连续计算，令牌数不超过当前容量。

维度语义：

- `ROUTE`：同一路由共享一个桶；
- `API_KEY`：按路由和可信 `keyId` 分桶，同一 owner 的多把 Key 分别计数；
- `OWNER`：按路由和可信 `owner` 分桶，Key 轮换不能绕过限流；
- `CLIENT_IP`：按路由和 Netty 连接的远端地址分桶，不信任 `X-Forwarded-For`；远端地址为 `null` 或空白时归一为共享的 `unknown` 桶，不返回 500。

`API_KEY` 和 `OWNER` 只能用于 `auth-policy: API_KEY` 的路由；公开路由使用这两种维度会在配置编译阶段被拒绝，不会等到请求到达才发现没有身份。

限流策略属于完整配置候选和运行时快照。静态来源修订摘要包含策略字段；Nacos 来源继续使用完整内容摘要。热更新只影响后续请求，在途请求继续使用进入处理器时的旧快照。策略热更新后的现有令牌先按新容量截断；容量或补充速率变化不会把新速率追溯应用到策略变更前的 elapsed 时间。维度变化会形成新桶；只改容量或补充速率不换 Key、不清零已有令牌。Redis Key 不包含配置版本。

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
- `schemaVersion` 保持为 `1`；`rate-limit` 是可选新增字段，旧 JSON 无需迁移并继续有效，不因限流升级到版本 2。

带限流策略的完整 JSON 片段：

```json
{
  "route-id": "demo-http",
  "path-pattern": "/api/demo/**",
  "methods": ["GET", "POST"],
  "upstream-uri": "lb://demo-provider",
  "strip-prefix": 2,
  "auth-policy": "API_KEY",
  "rate-limit": {
    "capacity": 20,
    "refill-tokens": 10,
    "refill-period-ms": 1000,
    "dimension": "OWNER"
  }
}
```

`rate-limit` 对象同样严格拒绝未知字段、重复字段、缺失字段和类型错误；错误只报告 JSON 路径与安全原因，不回显原值。`deploy/nacos/argusgate-gateway.json` 主示例不加入 `rate-limit`，避免既有 Nacos 演练额外依赖 Redis；限流 YAML 示例只放在本文和 [deploy/redis/README.md](../deploy/redis/README.md) 手动演练中。完整示例见 [deploy/nacos/argusgate-gateway.json](../deploy/nacos/argusgate-gateway.json)，其中哈希是故意不可用的占位值，本地演练前必须替换，替换步骤见 [deploy/nacos/README.md](../deploy/nacos/README.md)。

## 转发请求与响应头

- 透传请求方法、查询参数、请求体和端到端头；过滤逐跳头及 `Connection` 声明的其他逐跳头。
- `Host`、`Content-Length` 由转发客户端重新生成。
- `X-Trace-Id` 合法值只包含字母、数字、连字符和下划线，长度 1～64；缺失或非法时生成 UUID，响应中始终使用网关确认的 traceId。
- 追加 `X-Forwarded-For`，设置 `X-Forwarded-Host` 和 `X-Forwarded-Proto: http`。
- 所有路由在转发时移除 `X-API-Key`，不向下游传递原始凭据。
- 移除客户端的 `X-Gateway-Api-Key-Id`、`X-Gateway-Owner`。认证成功后以可信身份重建这两个头，公开路由不设置身份头。
- `demo-provider` 回显 `apiKeyId`、`owner`，未认证时为 `null`，不回显 API Key 请求头。

## 限流响应与响应头

限流检查在鉴权之后、终端转发之前执行；401、403、404、405 不消耗令牌，超限请求不选择实例、不调用上游。

已执行限流判断的放行和拒绝响应都设置：

- `X-RateLimit-Limit`：当前策略容量；
- `X-RateLimit-Remaining`：剩余令牌向下取整且不小于 0；
- `X-RateLimit-Reset`：桶恢复满额的 Unix 秒时间。

超限响应为 HTTP `429`，JSON code 为 `RATE_LIMITED`，带 `X-Trace-Id`；`Retry-After` 为向上取整后的秒数且最小为 1。下游若返回同名限流头，网关覆盖而不是重复追加。未配置限流、鉴权失败、路由失败或 Redis 故障降级放行时不伪造网关限流头。

只要本次请求已得到 `allowed` 或 `rejected` 限流判断，最终返回客户端的响应就带同一次判断的三个限流头，不论该响应由终端、下游、后续过滤器还是外层错误映射生成。请求级上下文在判断完成后记录限流头，由请求处理器边界统一应用一次。错误响应的状态码、code、消息、`Retry-After` 等既有错误头和 `X-Trace-Id` 保持不变；同名限流头以本次判断的值覆盖，不重复追加。客户端取消不产生响应。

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
| 令牌不足 | 429 | `RATE_LIMITED`；`Retry-After` 与限流头 |
| 网关内部处理失败或重复执行下一步 | 500 | `INTERNAL_ERROR` |
| 连接超时、连接失败或其他上游调用异常 | 502 | `BAD_GATEWAY` |
| 服务目标没有可选实例，或实例列表为空 | 503 | `SERVICE_UNAVAILABLE` |
| Redis 故障且 `failure-mode=FAIL_CLOSED` | 503 | `RATE_LIMIT_UNAVAILABLE` |
| 上游未在总时限内返回完整响应 | 504 | `GATEWAY_TIMEOUT` |

所有 401 使用相同错误内容，不通过响应区分凭据状态。鉴权失败不调用上游。下游正常返回的 4xx、5xx 状态码和响应体原样透传，也不会被标记为网关自身错误。

## 访问日志

按请求记录字段 `traceId`、`configVersion`、`method`、无查询参数的 `path`、`routeId`、`upstreamService`、`upstreamInstance`、`status`、`durationMs`、`apiKeyId`、`owner`、`errorCode`、`authFailure`、`rateLimitOutcome`、`rateLimitDimension` 和 `rateLimitRemaining`；缺失值使用 `-`。

限流字段约定：

- `rateLimitOutcome` 使用小写值 `not_applicable`、`allowed`、`rejected`、`degraded`；
- `rateLimitDimension` 使用枚举大写值 `ROUTE`、`API_KEY`、`OWNER`、`CLIENT_IP`，未配置限流或维度未知时为 `-`；
- `rateLimitRemaining` 记录向下取整后的剩余令牌，未配置限流或降级时为 `-`；
- `FAIL_OPEN` 放行和 `FAIL_CLOSED` 返回 503 都记录 `degraded`；`FAIL_CLOSED` 同时记录 `errorCode=RATE_LIMIT_UNAVAILABLE`；`rejected` 只表示令牌不足导致的 429，不把 Redis 故障混入超限口径；
- 降级时只要维度已知就记录维度，但不记录原始维度值、Redis Key、密码或完整脚本参数。静态目标或尚未选择实例时 `upstreamService`、`upstreamInstance` 为 `-`；已选择实例后即使连接失败也记录服务名与实例稳定标识。`upstreamInstance` 只写入 1～256 个字母、数字、点、下划线、连字符或冒号组成的稳定实例标识；不满足的实例在目录层被单独过滤，不参与选择，过滤日志只记录拒绝数量，以保证 `key=value` 日志字段可稳定解析。拒绝请求也经过同一日志过滤器。耗时以单调时钟计算，覆盖请求处理与上游响应接收，不包括响应写回完成后的网络耗时。

日志不记录请求头、查询参数、请求体、API Key 或完整哈希。鉴权失败（包括 403）只记录失败类别，不记录 `apiKeyId`、`owner`；未认证时也不会记录客户端伪造的身份。失败类别仅为 `missing`、`invalid`、`disabled`、`expired`、`forbidden`。下游自身错误的 `errorCode` 为 `-`。

请求在处理期间取消时，访问日志以 `status=499` 标记取消，不向客户端生成 HTTP 499 响应。

配置更新日志在成功时记录旧版本、新版本、路由数量和 Key 数量，Nacos 模式还记录来源和修订摘要短前缀；在失败时记录当前版本和安全的失败原因，不记录完整配置或凭据。服务发现日志只在连接状态变化、同步失败和恢复时记录，避免按请求或按轮询刷屏；日志不含 Nacos 地址、凭据或完整实例列表。

## 待后续任务补充

熔断、上游失败重试、主动健康检查与 LLM 相关配置尚未实现；本任务只实现每请求固定消耗 1 个令牌的 Redis 令牌桶，不实现 LLM Token 配额、成本计量或本地限流兜底。上游响应体上限与完整优雅停机仍按任务 002 补充清单在后续任务落实。
