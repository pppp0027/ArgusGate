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
| `server.port`、`management.server.port`、`management.server.address` | 否 | 修改启动配置并重启 |
| `argusgate.lifecycle.shutdown-timeout` | 否 | 修改启动配置并重启 |
| `argusgate.upstream.connect-timeout`、`response-timeout` | 否 | 修改启动配置并重启 |
| `argusgate.nacos.*` | 否 | 修改启动配置并重启 |
| `argusgate.redis.*`、`failure-mode` | 否 | 修改启动配置并重启；路由限流策略随完整配置热更新 |
| 路由 `resilience` | 是 | 随全部路由与 Key 原子发布；在途请求的超时/重试固定旧快照，熔断共享状态使用当前已发布策略 |
| `argusgate.instance-health.*` | 否 | 修改启动配置并重启，不从 Nacos JSON 热更新 |
| `argusgate.dubbo.*` | 否 | 修改启动配置并重启；路由的 `dubbo` 目标随完整候选热更新 |
| 下游 `argusgate.sdk.*`、`argusgate.demo.http.*`、`argusgate.demo.dubbo.*` | 否 | 下游应用的启动配置，修改后重启；不属于网关 Nacos JSON |

静态模式下的进程内入口为 `GatewayConfigStore.update(GatewayConfigCandidate)`，接收结构化的全部路由与全部 Key，不解析 YAML/JSON、不合并增量。领域模型校验单项字段，编译器统一校验路由冲突、重复标识和路由权限引用。调用方原始列表在构造候选后或提交后被修改，不会影响已发布快照。

初始版本为 `1`，成功更新在单个进程内依次递增，重启后重新从 `1` 开始；静态模式的进程内入口即使提交相同配置也生成下一版本。更新结果包含 `oldVersion`、`newVersion`、`routeCount` 和 `keyCount`。非法候选不改变当前快照，也不消耗版本号，旧路由和旧 Key 继续可用。初始配置非法时因没有旧版本而启动失败。

Nacos 模式额外维护两个内容摘要：最近处理摘要和当前生效摘要，以来源内容的全量 SHA-256 作为来源修订。更新器以有界单线程串行处理通知，待处理槽只保留最新内容。相同内容不重复发布；已拒绝的相同非法内容不重复解析和刷新同类拒绝日志；内容 A 被合法内容 C 替换后再次发布 A，会作为新的成功更新发布，因为此时 A 已不是当前生效内容。Nacos 的空内容、非法 JSON 或编译失败都不改变当前快照，也不消耗版本号。请求日志中的 `configVersion` 是进程内版本，来源与修订只记录短前缀，用于区分“收到过什么”和“正在使用什么”。

每个请求在进入处理器时固定快照，更新后进入的新请求使用新版本；在途请求沿用原版本，包括路由匹配、鉴权和上游目标。Netty 的 400、413 拒绝请求也记录所固定的版本。配置版本只用于日志追踪，不加入客户端错误响应。

配置中心通过 Nacos 发布和回滚完整配置，网关直接订阅 Nacos。直接修改 YAML 文件不会刷新运行中的配置。`/actuator/configsnapshot` 是只读诊断端点，不能修改配置。

## argusgate.server

| 配置项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `port` | int | `8080` | Netty HTTP 监听端口；`0` 表示系统分配随机端口，主要用于测试 |
| `max-request-size` | DataSize | `1MB` | 缺省请求体上限，超过返回 `413 PAYLOAD_TOO_LARGE` |
| `large-request-budget` | DataSize | `128MB` | 超过缺省上限的大请求在途正文预算，正数，耗尽返回 503 |

`port` 必须为 `0` 到 `65535`。`max-request-size` 必须为正数且不超过 `2147483647B`。

## server 与 management（管理面）

业务流量继续由 Netty 使用 `argusgate.server.port` 监听，主 Spring Web 服务器通过 `server.port=-1` 关闭。管理面使用独立内嵌 Tomcat：

| 配置项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `server.port` | int | `-1` | 主 Web 服务器不监听业务端口；不要改成业务端口 |
| `management.server.port` | int | `18081` | 管理面端口，可由 `ARGUSGATE_MANAGEMENT_PORT` 覆盖 |
| `management.server.address` | string | `127.0.0.1` | 管理面绑定地址，可由 `ARGUSGATE_MANAGEMENT_ADDRESS` 覆盖；只应在受控网络中改成 `0.0.0.0` |
| `management.endpoints.web.exposure.include` | list | `health,prometheus,configsnapshot` | 只允许这三个只读端点；敏感端点不暴露 |
| `management.prometheus.metrics.export.enabled` | boolean | `true` | 启用 Prometheus registry 与 `/actuator/prometheus` |
| `management.endpoint.health.show-details` / `show-components` | string | `always` | 健康详情包含依赖组件状态，不含凭据或连接串 |
| `management.metrics.distribution.percentiles-histogram.*` | boolean | 两个请求/尝试 Timer 为 `true` | 输出可跨实例聚合的 histogram bucket |

管理端点、健康语义、指标契约、访问日志和配置快照的完整定义见 [可观测性与运维契约](observability.md)。管理面没有账号体系，默认仅回环地址，不能直接暴露公网。

## argusgate.lifecycle

| 配置项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `shutdown-timeout` | Duration | `10s` | 优雅关闭等待在途请求的上界，范围 `1s`～`60s`；可由 `ARGUSGATE_SHUTDOWN_TIMEOUT` 覆盖 |

关闭时 readiness 先转为非 `UP`，随后停止接受新连接并在该时限内等待在途请求；超时后强制取消剩余 Future，再关闭连接、EventLoop、延迟调度器、Nacos 与 Redis 资源。超过上限的配置会使启动失败。

## argusgate.upstream

| 配置项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `connect-timeout` | Duration | `2s` | 建立上游连接的超时时间；连接超时返回 `502 BAD_GATEWAY` |
| `response-timeout` | Duration | `3s` | 未声明路由 `resilience.timeout` 时的单次完整响应时限，超时返回 `504 GATEWAY_TIMEOUT` |

两个超时都必须至少为 `1ms`。`connect-timeout` 继续控制 TCP 连接建立；路由超时不替换它。响应时限覆盖完整聚合响应或普通 SSE 首个非空数据块。普通 HTTP 上游返回带正文的 2xx `text/event-stream` 时自动流式转发。启动参数 `argusgate.upstream.sse-idle-timeout` 默认 `6m`、最小 `1ms`，控制首块之后有读需求时的空闲上限。

## argusgate.dubbo

Dubbo 执行基础设施默认启用；没有 Dubbo 路由时仍可继续使用原有 HTTP 配置。此块是独立启动配置，不放入 Nacos JSON，也不随路由更新改变。

| 配置项 | 类型 | 默认值 | 范围 / 说明 |
|---|---|---|---|
| `enabled` | boolean | `true` | 创建 Dubbo 执行基础设施；关闭时拒绝任何 Dubbo 路由 |
| `core-threads` | int | `8` | `1`～`256`，阻塞调用线程池核心线程数 |
| `max-threads` | int | `32` | 不小于 core，且不超过 `512` |
| `queue-capacity` | int | `128` | `0`～`10000`；`0` 表示不排队 |
| `max-references` | int | `256` | `1`～`10000`，直连 Reference 缓存上限 |
| `connect-timeout` | Duration | `2s` | `1ms`～`30s`，Dubbo 建立连接时限 |

```yaml
argusgate:
  dubbo:
    enabled: true
    core-threads: 8
    max-threads: 32
    queue-capacity: 128
    max-references: 256
    connect-timeout: 2s
```

参数越界使启动失败。Dubbo 路由同时要求 `argusgate.nacos.enabled=true` 和 `argusgate.dubbo.enabled=true`；任一关闭时初始配置拒绝启动，更新拒绝发布，旧快照和版本号保持不变。业务线程池拒绝时立即返回 `503 SERVICE_UNAVAILABLE`，不回退到 Netty EventLoop，不记录下游失败。Reference 缓存复用直连客户端，按服务、接口、group、version、实例地址和固定单次尝试超时隔离；逐请求变化的剩余预算不进入缓存键。调用方持有可关闭租约，配置退役、实例移除和淘汰只在最后一个租约释放后物理关闭，缓存不得无界增长。

## argusgate.instance-health

适用于 `lb://` 和 Dubbo 服务实例，始终执行被动健康判断，不要求路由声明 `resilience`。以下参数为启动配置；整块或单个字段省略时使用相应默认值，默认 `application.yml` 显式列出此块。

| 配置项 | 类型 | 默认值 | 范围 / 说明 |
|---|---|---|---|
| `failure-threshold` | int | `3` | `1`～`100`，达到连续失败次数后摘除 |
| `ejection-duration` | Duration | `30s` | `100ms`～`10m`，首次摘除时长 |
| `max-ejection-duration` | Duration | `5m` | 不小于 `ejection-duration` 且不超过 `1h`，失败恢复探测的指数摘除上限 |

```yaml
argusgate:
  instance-health:
    failure-threshold: 3
    ejection-duration: 30s
    max-ejection-duration: 5m
```

每次真实尝试分别记结果：连接失败、连接超时、响应超时、任意上游 5xx 为失败；状态码小于 500 为成功，并清零连续失败。客户端取消不记失败，并释放恢复探测许可。Nacos 的 `healthy=false`、`enabled=false` 实例仍先由目录过滤。

摘除期间实例不参与轮询。到期后优先用一个真实请求探测最早到期的实例；单个实例同时只允许一个探测，探测选择不推进正常平滑加权轮询。探测成功恢复并清零失败和摘除退避，失败后摘除时长翻倍并封顶。其他请求选择其余可用实例；没有可选实例返回 `503 SERVICE_UNAVAILABLE`。状态键包含服务名、实例 ID、scheme、host、port；目录删除时清理状态，同一端点重新加入从新状态开始。没有主动探活流量，低流量时要等真实请求才能发现恢复。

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

## argusgate.llm

默认 `enabled=false`，关闭时不创建模型客户端与 Token 配额组件。开启要求 `argusgate.redis.enabled=true` 且 `providers` 非空。下表字段均相对于 `argusgate.llm.providers.<provider-id>`。provider ID 区分大小写，限 1～128 个 ASCII 字母、数字、点、下划线或连字符。示例见 [application-llm.yml](../deploy/llm/application-llm.yml)。

| 字段 | 规则 |
|---|---|
| `base-url` | 必填。HTTP 或 HTTPS origin，可带固定基础路径。禁止用户信息、查询、片段和非规范路径。生产使用 HTTPS。按端点拼接相对路径并自动去重 `/v1/v1` |
| `api-key` | 必填。由环境变量或安全配置注入。缺失、空白、不可用于请求头或未解析占位符导致启动失败 |
| `connect-timeout` | 必填。连接超时，1 ms～1 h |
| `first-byte-timeout` | 必填。等待首个非流式正文片段或完整 SSE 事件，1 ms～1 h |
| `idle-timeout` | 必填。正文开始后的空闲上限，1 ms～1 h |
| `max-duration` | 必填。总时长上限，1 ms～1 h |
| `input-price-microunits-per-million`、`output-price-microunits-per-million` | 必填。每百万 Token 的输入、输出单价，取非负 `long`，单位为部署约定币种的百万分之一 |
| `dialect` | 可选，默认 `OPENAI`。支持 `OPENAI`、`DEEPSEEK`、`DASHSCOPE`、`OPENROUTER`、`OLLAMA`、`VLLM` |
| `thinking-budgets` | 可选，默认 `{low: 1024, medium: 4096, high: 16384}`。要求 `0 < low <= medium <= high <= 1000000`，供按 Token 预算控制思考深度的方言（如 `DASHSCOPE`）使用 |
| `endpoint-paths` | 可选，含 `chat`、`embeddings`、`rerank`、`images` 四个相对路径覆写项；须以 `/` 开头，无查询、片段、空白或控制字符 |
| `image-price-microunits-per-image` | 可选，默认 `0`。每张生成图片的成本（非负整数 microunits） |
| `rerank-price-microunits-per-call` | 可选，默认 `0`。每次重排调用的固定成本（非负整数 microunits）；为 `0` 时按 `input-price-microunits-per-million` × token 计算 |
| `max-response-bytes` | 可选，默认 `4194304`（4 MiB），允许 `65536..33554432`（64 KiB～32 MiB），作用于非流式响应体上限（如含 `b64_json` 的生图响应） |
| `supports-reasoning-history` | 可选布尔覆写项。控制是否向上游透传多轮 `messages[].reasoning_content`；省略时 `OPENAI` 默认 `false`，其余方言默认 `true` |

注册表只在进程启动时加载。新增 provider、轮换凭据、修改价格、方言或超时需滚动重启。所有实例和中心应先同步能力与 provider ID，再发布路由。网关启动及热更新都会复核，热更新失败保留旧快照。动态文档禁止放注册表、URL、价格、方言和凭据。

## argusgate.nacos

本节是 `gateway-core` 的配置与服务发现参数；下游注册使用后文独立的 `argusgate.sdk`。Nacos 客户端封装在 `gateway-core` 与 `gateway-sdk`，固定 3.3.0，不引入 Spring Cloud Alibaba，demo 不直接依赖或引用 Nacos SDK 类型。网关 Nacos 默认关闭；关闭时不创建网关的 Nacos 客户端，静态 YAML 配置中的 `lb://` 和 Dubbo 目标会被拒绝。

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
| `discovery.jitter` | double | `0.2` | 退避与降级对账抖动比例，范围 `0`～`1`；默认 0.2 表示实际延迟在基准值的 ±20% 范围内 |
| `discovery.reconcile-interval` | Duration | `15s` | 发现通道降级时的兜底对账基准间隔，范围 `1ms`～`5m`；实际延迟按 `discovery.jitter` 抖动（默认 ±20%，即 12～18 秒），连接恢复但发现仍失败或待确认时单飞执行，恢复后停止 |

`discovery.group` 同时决定 `lb://` 订阅的实例分组。启用 `demo-provider` 的可选注册时，其注册分组 `DEMO_NACOS_GROUP`（默认 `DEFAULT_GROUP`）必须与网关的 `argusgate.nacos.discovery.group` 相同；只改一侧会导致网关订阅不到实例并返回 503。

启用后首次读取直接查询 Nacos 服务端，不使用普通配置查询的 failover/本地快照回退。Nacos 不可达、配置缺失、内容为空、JSON 非法或编译失败都会使网关启动失败，不会退回 YAML 或 SDK 磁盘缓存。启动成功后才激活变更通知；启动失败会释放已创建的监听与客户端。

服务发现订阅与配置发布分开：成功发布的路由快照决定订阅哪些 `lb://` 服务。订阅失败或实例拉取失败按上述退避重试，单个服务同时最多一个待执行重试；连接恢复只表示可以重新尝试，不表示数据已经同步。恢复以 Nacos 推送事件为主路径：重连后订阅进入待确认状态，空表在本地目录非空时前两次仅延迟确认、第三次才发布并保持待确认，非空结果或权威事件确认后清除；连接已恢复但仍有失败或待确认时按 `discovery.reconcile-interval` 带抖动单飞兜底对账，单次 Nacos 命名请求超时固定为 3 秒。实例列表全部为空最终是合法结果，会清空该服务目录；断连或拉取失败保留最后一次成功列表。退出时先停止 Netty，再拒绝配置发布，随后取消订阅、重试与待执行对账并关闭客户端。

## argusgate.center（配置中心）

配置中心是独立的管理进程，默认监听 `8081`，不属于网关请求热路径，也不是网关 Nacos JSON 的一部分。中心只发布完整配置，不生成路由；发布成功只表示 Nacos 已回读确认，不表示任何网关实例已应用。除能力门禁外，以下配置都是启动配置，修改后重启中心。

### 数据库与迁移

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `spring.datasource.url` | `jdbc:postgresql://127.0.0.1:5432/argusgate_center` | PostgreSQL 连接串；生产必须由环境变量注入 |
| `spring.datasource.username` | 无 | 缺失或空值时启动失败 |
| `spring.datasource.password` | 无 | 缺失或空值时启动失败；不记录到日志或错误响应 |
| `spring.flyway.enabled` | `true` | 启动时从 `db/migration` 自动迁移；测试可用隔离 H2 验证仓储与 SQL，但不能替代真实 PostgreSQL 锁行为演练 |

迁移包含 `config_version`、`publication_state`、`publish_outbox`、`audit_event`、`idempotency_record` 与版本号序列。版本内容不可更新；回滚复制历史内容创建新版本编号。

### 启动与安全

| 配置项 | 环境变量 | 默认值 | 说明 |
|---|---|---|---|
| `admin-token-hash` | `ARGUSGATE_CENTER_ADMIN_TOKEN_HASH` | 无 | 管理令牌的小写 SHA-256 十六进制，必须 64 字符；不提供默认值。明文只保存在本地安全位置，`.env` 中只保存管理令牌哈希 |
| `actor` | `ARGUSGATE_CENTER_ACTOR` | `admin` | 审计主体，1～64 个安全字符；不接受请求头伪造主体 |
| `nacos.enabled` | - | `true` | `false` 时需由测试或部署提供其他 `RemoteConfigPort`；正常部署应启用 |
| `nacos.server-addr` | `ARGUSGATE_CENTER_NACOS_SERVER_ADDR` | `127.0.0.1:8848` | 与核心相同的 `host:port` 较严格校验；Compose 中为 `nacos:8848` |
| `nacos.namespace` | `ARGUSGATE_CENTER_NACOS_NAMESPACE` | `public` | Nacos namespace ID |
| `nacos.username` / `nacos.password` | `ARGUSGATE_CENTER_NACOS_USERNAME` / `..._PASSWORD` | 无 | 必填；日志、审计与响应不回显 |
| `nacos.data-id` | `ARGUSGATE_CENTER_NACOS_DATA_ID` | `argusgate-gateway.json` | 与网关读取的完整配置相同 |
| `nacos.group` | `ARGUSGATE_CENTER_NACOS_GROUP` | `ARGUSGATE` | 与网关 `argusgate.nacos.config.group` 相同 |
| `nacos.timeout` | `ARGUSGATE_CENTER_NACOS_TIMEOUT` | `5s` | 单次远端读取/发布请求超时，`1ms`～`5m` |

所有 `/api/v1/**` 请求要求 `Authorization: Bearer <admin-token>`。中心对令牌计算 SHA-256 后与配置哈希做常量时间比较；缺失、格式错误与不匹配统一返回 `401`，并记录不带令牌的安全审计事件。请求体上限为 1 MiB 加 8 KiB 管理字段余量，缺失 `Content-Length` 或分块传输同样受限，超限返回 `413`。管理外层与 `configuration` 内层都拒绝重复字段、未知字段和尾随内容。

中心启动入口在 Spring 启动前设置 `nacos.logging.default.config.enabled=false`，禁用 Nacos 默认文件日志；生产控制台日志对消息和异常文本中的 accessToken、refreshToken、独立 token、password、secret/secretKey、clientSecret、API Key 和 Bearer 凭据做 `<redacted>` 替换，保留 `Client-RequestToken` 等关联标识。

### 发布与能力门禁

| 配置项 | 环境变量 | 默认值 | 说明 |
|---|---|---|---|
| `gateway-capabilities.service-discovery` | `ARGUSGATE_CENTER_SERVICE_DISCOVERY` | `true` | 关闭时拒绝 `upstream-uri` 服务目标、Dubbo 目标与灰度策略 |
| `gateway-capabilities.dubbo` | `ARGUSGATE_CENTER_DUBBO` | `true` | 关闭时拒绝 Dubbo 目标 |
| `gateway-capabilities.rate-limit` | `ARGUSGATE_CENTER_RATE_LIMIT` | `true` | 关闭时拒绝路由限流策略 |
| `gateway-capabilities.llm` | 中心启动配置 | `false` | 开启要求 `rate-limit=true`，与目标网关同步 |
| `gateway-capabilities.llm-provider-ids` | 中心启动配置 | `[]` | 允许引用的 provider ID 集合，草稿、发布与回滚都复核 |

门禁在创建草稿、发布、回滚和导入时按当前中心配置重新执行；修改门禁后旧版本可能校验失败，但不会被自动删除。

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `publish.poll-interval` | `1s` | 工作器轮询间隔，`100ms`～`60s` |
| `publish.lease-duration` | `30s` | 单任务租约，`1s`～`10m`，且不短于轮询间隔 |
| `publish.max-attempts` | `8` | 单任务累计尝试上限 `1`～`20`；重新领取不重置预算 |
| `publish.initial-backoff` | `1s` | 可重试失败首次退避，`100ms`～`1m` |
| `publish.max-backoff` | `30s` | 退避上限，不小于初始值且不超过 `5m`；实际加入有界抖动 |

### 管理 API

| 方法与路径 | 说明 |
|---|---|
| `POST /api/v1/config-versions` | 创建草稿；请求体 `{changeReason, configuration}`，返回 `201` 摘要，不返回全文 |
| `GET /api/v1/config-versions?page&size` | 按版本号倒序分页；不返回全文或 Key 哈希 |
| `GET /api/v1/config-versions/{id}` | 版本详情、来源、原因、创建者与期望/确认状态 |
| `GET /api/v1/config-versions/{id}/content` | 仅 Bearer 鉴权后返回规范配置全文 |
| `POST /api/v1/config-versions/{id}/validate` | 按当前能力重新解析和整份校验，不写 Nacos |
| `POST /api/v1/config-versions/{id}/publish` | 请求体 `{expectedRevision, changeReason}`；成功返回 `202` 与发布任务 |
| `POST /api/v1/config-versions/{id}/rollback` | 同样使用 `expectedRevision`；复制目标内容创建新版本并进入同一发布流水线 |
| `GET /api/v1/publication` | 期望版本、已确认版本、修订号、当前任务与阻塞任务及安全原因 |
| `GET /api/v1/audit-events?page&size&action&versionId` | 追加式审计，按时间倒序，可按动作与版本过滤，不返回全文或凭据 |
| `POST /api/v1/publication/import-current` | 仅当尚无期望版本时导入当前 Nacos 完整配置，保存原文 MD5，不回写 Nacos；已有期望返回 `409` |

创建、发布、回滚与导入支持 `Idempotency-Key`：同主体、同操作、同键和相同请求摘要返回原结果；摘要以带长度编码的操作、目标存在标记、目标版本 ID（发布/回滚，或创建草稿时的 `X-Base-Version`）和原始请求体字节计算 SHA-256，未带基准的创建与导入使用空目标。同操作同键但目标或原始请求体不同返回 `409 IDEMPOTENCY_CONFLICT`，不创建版本或任务、不改变期望修订号。操作之间仍独立隔离。旧摘要算法的幂等记录不做兼容匹配，重试可返回冲突；如需保留旧记录必须先设计迁移。

控制台会话、脱敏预览与草稿校验接口的完整契约见[可观测性契约](observability.md#配置中心控制台)。

版本和审计列表统一要求 `page >= 0`、`1 <= size <= 100`，以 `long` 计算 offset；合法极大页码无数据时返回空列表及正确总数。非法参数返回 `400 INVALID_REQUEST`，字段为 `$.page` 或 `$.size`，分页响应结构与排序不变。

成功业务变更的期望状态、Outbox、审计和幂等结果同事务提交，审计失败导致业务回滚；校验失败、修订冲突等拒绝审计在业务回滚后通过独立事务尽力记录。拒绝审计的事务开启、写入或提交失败只记录动作、请求 ID 和异常类型，保留原业务错误及状态码；鉴权仍返回 401，原基础设施错误仍返回安全的 503。错误响应只含安全 `code`、`message`、`requestId` 与 `field`，不回显配置、Key 哈希、令牌或外部异常原文。

数据库连接或资源不可用（`DataAccessResourceFailureException` 及明确属于资源故障的子类）、事务创建失败（`CannotCreateTransactionException`）、事务超时（`TransactionTimedOutException`），以及原因或应用异常确认为上述基础设施异常的 `TransactionSystemException`，在全部管理 API（包括创建草稿、发布、回滚、导入、校验与读接口）统一返回 503 `INFRASTRUCTURE_UNAVAILABLE`，响应体只含安全 `message`、`requestId` 与空 `field`，日志仅记录异常简单类名。无法确认原因的 `TransactionSystemException` 返回 500 `INTERNAL_ERROR` 并记录异常类名；完整性约束冲突、数据校验与 SQL/映射类数据访问异常不映射 503，按既有冲突口径或 500 `INTERNAL_ERROR` 返回，响应体继续脱敏。配置校验、修订冲突、幂等冲突、参数校验与鉴权错误保持原有状态，不会被泛化为 503。写路径事务失败时版本、审计、幂等记录、Outbox 与发布状态不出现半写入，恢复后可继续正常发布与回滚。

### 摘要、CAS 与漂移

- 版本保存规范内容的 SHA-256 与规范 JSON 的 UTF-8 MD5；前者用于语义比较，后者不是远端 CAS 基线；
- 导入保存 Nacos 实际返回原文的 MD5；即使原文缩进或字段顺序不同，后续首次覆盖仍以该原文 MD5 做 `publishConfigCas`；
- 工作器每次写入前重新读取服务端原文，只有“规范摘要等于目标”或“规范摘要等于当前已确认版本”才允许确认或 CAS；本地 failover、snapshot 与缓存内容不能作为确认；
- 外部语义漂移、非法内容或确认后删除进入 `CONFLICT`，不自动覆盖；接管后不提供重新导入或强制覆盖接口，需先人工把 Nacos 恢复到中心最近已确认版本，再用最新 `expectedRevision` 重新发布或回滚；
- 回滚创建新版本、不删除历史，也不绕过漂移保护；发布失败不会自动把期望版本改回旧版本。

## argusgate.sdk（下游自动注册）

下游 Spring Boot 应用引入 `gateway-sdk` 后，通过 `@ArgusGateService` 声明端点，自动配置会在主上下文 Ready 后注册 Nacos 临时实例。SDK 只注册实例，不生成或发布网关路由；网关仍独立声明 Route、Policy 与 ApiKey。此配置不放入网关 Nacos JSON，不支持运行期热更新。

| 配置项（相对于 `argusgate.sdk`） | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `enabled` | boolean | `false` | 显式为 true 才创建扫描器、注册器与 Nacos 客户端；关闭时不校验 Nacos 账号 |
| `fail-fast` | boolean | `true` | 注册或创建客户端失败时清理并使启动失败；false 的组级 best-effort 语义见下文 |
| `nacos.server-addr` | string | `127.0.0.1:8848` | 一个或逗号分隔的 `host:port`；不得含空白、用户信息、路径、查询或片段；使用客户端端口而非控制台端口 |
| `nacos.namespace` | string | `public` | 非空 namespace ID |
| `nacos.username` | string | 无 | 启用时必填，不提供默认凭据 |
| `nacos.password` | string | 无 | 启用时必填，不在异常、日志或配置对象诊断中输出 |
| `registration.group` | string | `DEFAULT_GROUP` | `1..128` 个字母、数字、点、下划线或连字符；须与网关 discovery.group 一致 |
| `registration.ip` | string | 无 | 必须显式提供可被网关访问的 IPv4/IPv6 字面量，不自动探测、不解析域名 |
| `registration.weight` | double | `1.0` | 有限正数，拒绝 0、负数、NaN、无穷大 |
| `registration.metadata` | map | `{}` | 所有端点的默认用户元数据，遵守下述限制 |

最小启用配置如下；缺少 IP 或凭据会拒绝启动，不会猜测默认值：

```yaml
argusgate:
  sdk:
    enabled: true
    fail-fast: true
    nacos:
      server-addr: ${NACOS_SERVER_ADDR}
      namespace: ${NACOS_NAMESPACE:public}
      username: ${NACOS_USERNAME}
      password: ${NACOS_PASSWORD}
    registration:
      ip: ${ARGUSGATE_REGISTRATION_IP}
      group: DEFAULT_GROUP
      weight: 1.0
      metadata: {}
```

### 端点注解与元数据

公开类型位于 `com.pppp.argusgate.sdk.annotation`：`ArgusGateService`、重复容器 `ArgusGateServices` 与枚举 `ArgusGateProtocol`（`HTTP`、`HTTPS`、`DUBBO`）。注解标在 Spring Bean 类型上，可直接、重复或作为元注解使用，也支持父类、接口与代理目标类型。扫描不为读取注解而提前实例化懒加载 Bean。所有字符串属性支持 Spring 占位符，未解析占位符必须失败。

| 注解属性 | 默认值 | 规则 |
|---|---|---|
| `service` | 必填 | 解析后匹配 `[A-Za-z0-9._-]+` |
| `protocol` | `HTTP` | 决定小写 `scheme` 元数据，不负责启动协议服务器 |
| `group` | `""` | 空时继承全局注册分组，否则使用合法显式分组 |
| `port` | `""` | HTTP/HTTPS 空时使用主 Web Server 实际端口；显式声明必须为实际端口；DUBBO 必填 `1..65535`，不支持 0 或导出后回填 |
| `weight` | `""` | 空时继承全局权重；显式值必须为有限正数 |
| `version` | `""` | 非空写入 `argusgate.service.version`，遵守元数据值限制；纯空白非法 |
| `metadata` | `{}` | 字符串数组，每项 `key=value`，以第一个 `=` 分隔；数组最多 16 项，同注解重复键拒绝 |

```java
@ArgusGateService(service = "${argusgate.demo.http.service-name:demo-provider}",
        port = "${argusgate.demo.http.port:}")
@RestController
public class EchoController { /* HTTP 接口 */ }
```

```java
@ArgusGateService(service = "${argusgate.demo.dubbo.service-name:demo-dubbo-provider}",
        protocol = ArgusGateProtocol.DUBBO, port = "${argusgate.demo.dubbo.port:20880}")
@Component
public class RpcEndpoint { /* 由应用自行导出 */ }
```

SDK 不依赖 Dubbo 或 Web MVC；只有 Dubbo 端点时无需 Web 依赖，但应用必须在 Ready 前完成导出。声明 HTTP/HTTPS 则必须存在主 Web Server，管理子上下文不能提供或覆盖该端口。SDK 不配置 TLS，HTTPS 监听由下游应用负责。

用户元数据键匹配 `[A-Za-z0-9._-]{1,64}`，值长度 `1..128`，不含空白或控制字符；不裁剪、不截断。全局元数据与注解元数据分别最多 16 项，先分别校验，再由注解覆盖同名全局键，合并后用户键仍最多 16 个。不能用覆盖隐藏非法全局值。用户禁止声明保留键 `scheme`、`argusgate.sdk.version`、`argusgate.service.version`，即使与自动值相同也拒绝。SDK 固定增加 `scheme=http|https|dubbo` 与 `argusgate.sdk.version=1`，版本非空时再增加 `argusgate.service.version`；因此最终最多 18 项，带版本时最多 19 项。元数据不得放账号、密码、Token、API Key 或完整连接串。

同一服务、分组、IP、实际端口与协议的最终权重和元数据相同则去重；不同权重、版本或元数据为冲突，同实例身份不同协议也拒绝。比较基于默认值继承与合并后的有效值，元数据声明顺序不影响比较；HTTP 空端口与显式实际端口可归并。一个服务可声明多个不同端口；所有冲突在创建客户端前拒绝，启用却无端点也失败。

### 注册失败与关闭

全部端点只创建一个客户端。注册器按 `service/group` 分组并以服务、分组顺序调用 Nacos `batchRegisterInstance`，组内按协议、端口排序；同组全部端口一次注册，避免逐个调用覆盖前一个端口。成功组是保留与回滚单位。实例固定 `ephemeral=true`、`enabled=true`、`healthy=true`，不由 SDK 主动探活或周期修改健康状态。

- 默认 `fail-fast=true`：客户端创建失败使启动失败；某组注册抛异常时，该组可能已被远端接受，先对整组尽力注销，再按相反顺序注销已成功组、关闭客户端，抛固定安全异常且不携带外部 cause。没有尝试的组不得清理。
- `fail-fast=false`：失败整组尽力清理后继续其余组，成功组保留；失败组的清理尝试不在正常关闭时重复。客户端创建失败时不逐组注册；全部失败时关闭客户端，应用仍可运行。SDK 不增加后台周期重试，应用健康不代表网关有可用实例，需检查安全日志与服务目录。
- 编程与部署配置错误（无端点、非法字段、注解冲突、HTTP 实际端口不匹配）始终失败，不受 best-effort 豁免。
- 正常关闭按成功组逆序、组内端点逆序注销，单个注销失败继续清理其它端点，最后关闭客户端。远端清理为尽力保证；客户端可能已注册但响应丢失，或注销失败，残留临时实例最终移除依赖会话终止与心跳过期。best-effort 保留成功组时客户端仍在使用，失败组残留也可能持续到会话终止。

重复 Ready、并发注册、重复关闭、回滚与关闭竞争都共用一次注册和唯一清理所有权。关闭先拒绝新的操作，等待在途创建或注册交还结果，再完成端点与客户端清理；不会把客户端关闭与在途注册并行执行。`CLOSED` 仅表示本地清理尝试完成，同步停止与异步完成回调均不能早于该状态。

SDK 使用高于 Web Server 与 demo Dubbo 导出的停止阶段，先注销、后停服务。严格顺序以清理在 Spring `spring.lifecycle.timeout-per-shutdown-phase` 内完成为前提；底层调用未返回时不能提前完成停止，Spring 阶段超时后可能继续关闭其它生命周期。SDK 不新增专用超时配置或重试线程。

日志只输出服务、协议、分组、IP/端口、权重与结果；不输出外部异常文本/cause/堆栈、账号密码、Token、完整连接串或用户元数据全文。默认自动配置在用户提供 `ServiceRegistrar` 时退让，客户端工厂也是可替换的测试接缝；普通下游无需实现工厂。

### demo 配置与旧环境变量映射

`demo-provider` 已移除自有 Nacos 注册类和直接 Nacos 依赖。HTTP 默认仍可独立启动，Dubbo 启用时必须同时启用 SDK。注解与导出共同读取以下生效 Spring 属性；旧 `argusgate.nacos.registration.*` 不再是 demo 注册配置。

| 生效属性 | 保留的环境变量 | demo 默认值 / 约束 |
|---|---|---|
| `argusgate.sdk.enabled` | `ARGUSGATE_NACOS_ENABLED` | `false` |
| `argusgate.sdk.nacos.server-addr` | `NACOS_SERVER_ADDR` | `127.0.0.1:8848` |
| `argusgate.sdk.nacos.namespace` | `NACOS_NAMESPACE` | `public` |
| `argusgate.sdk.nacos.username` / `password` | `NACOS_USERNAME` / `NACOS_PASSWORD` | 空，启用时必填 |
| `argusgate.sdk.registration.group` | `DEMO_NACOS_GROUP` | `DEFAULT_GROUP`，与网关 discovery.group 一致 |
| `argusgate.sdk.registration.ip` | `DEMO_NACOS_IP` | 本地 demo 映射默认为 `127.0.0.1`；部署时须显式提供可达 IP，SDK 自身无缺省 IP |
| `argusgate.sdk.registration.weight` | `DEMO_NACOS_WEIGHT` | `1.0`，HTTP 与 Dubbo 共用 |
| `argusgate.demo.http.service-name` | `DEMO_NACOS_SERVICE_NAME` | `demo-provider` |
| `argusgate.demo.http.port` | `DEMO_NACOS_PORT` | 空，用实际 HTTP 端口；显式声明必须一致 |
| `server.port` | `SERVER_PORT` | `8082`；可用 0 选择随机 HTTP 端口 |
| `argusgate.demo.dubbo.enabled` | `DEMO_DUBBO_ENABLED` | `false`；true 时要求 SDK enabled |
| `argusgate.demo.dubbo.port` | `DEMO_DUBBO_PORT` | `20880`；仅 `1..65535`，必须是实际导出端口 |
| `argusgate.demo.dubbo.service-name` | `DEMO_DUBBO_SERVICE_NAME` | `demo-dubbo-provider`，不得等于 HTTP 服务名 |
| SDK 注解 `version` | `DEMO_SERVICE_VERSION` | `v1`；Compose 中 A 为 `v1`、B 为 `v2`，用于示例灰度 |

Compose 的 A/B 仍通过环境变量提供 5:1 权重和各自 IP；两个不同名服务使用一个客户端的两组批量注册。demo 保留 main 启动前禁用 Nacos 默认文件日志以及控制台敏感字段替换；凭据不得进入仓库或日志。

## argusgate.routes

完整路由列表，不得为空；每条路由的字段如下：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `route-id` | string | 是 | 路由唯一标识，不可为空或重复 |
| `path-pattern` | string | 是 | 精确路径或以 `/**` 结尾的前缀模式 |
| `methods` | string[] | 是 | 允许的 HTTP 方法，统一转为大写 |
| `upstream-uri` | URI | 四选一 | 静态目标为 HTTP(S) origin 或基础路径，服务目标为 `lb://服务名[/基础路径]`，仅在启用服务发现时允许 |
| `dubbo` | object | 四选一 | 配置允许调用的 Dubbo 服务、接口、方法和参数类型 |
| `llm` | object | 四选一 | 非空的逻辑模型列表，支持 `/v1/chat/completions`、`/v1/embeddings`、`/v1/rerank`、`/v1/images/generations` |
| `llm-catalog` | boolean | 四选一 | 仅允许 `true`，固定 `GET /v1/models`，按 API Key 授权范围返回逻辑模型目录与健康态 |
| `strip-prefix` | int | 否（默认 `0`） | 转发前移除的路径段数，必须非负且不超过路径模式字面部分的段数 |
| `auth-policy` | string | 是，无默认值 | 严格使用 `NONE` 或 `API_KEY`；未声明或值非法时启动失败 |
| `rate-limit` | object | 否 | 令牌桶限流策略；缺失表示不限流，出现时四个子字段全部必填，不使用隐含默认值 |
| `max-request-size-bytes` | integer | 否 | 单次请求体上限，1～2147483647 字节，适用于普通 HTTP 及 LLM 的 chat/embeddings/rerank 路由；省略继承 `server.max-request-size`，YAML 与 JSON 同名 |
| `resilience` | object | 否 | 路由容错策略；至少包含 `timeout`、`retry`、`circuit-breaker` 之一，不接受空对象 |
| `gray` | object | 否 | 灰度路由策略；仅服务发现目标（`lb://` 或 Dubbo）允许，字段见下文 |

同一路径模式的方法集合不得重叠，方法按大写归一化后比较。例如两条 `/api/demo/**` 路由分别允许 GET 和 POST 可以共存；都允许 GET 则拒绝配置。精确路径与前缀模式、不同长度前缀可按优先级共存。`strip-prefix` 上限示例：`/api/demo/**` 为 `2`，`/**` 和 `/` 为 `0`。

匹配规则：

- 精确路径优先于相同基础路径的前缀模式，更长前缀优先于更短前缀。
- 同一最高优先级的路径命中但方法不允许时返回 `405` 和 `Allow` 头，不回退到更宽泛的路由。
- `/api/demo/**` 匹配 `/api/demo` 及其子路径，不匹配 `/api/demolition`。
- 先匹配路由再鉴权，因此无 Key 的请求也可能先得到 404、405。
- `NONE` 路由允许公开访问，即使客户端提交了无效 Key，也不据此建立身份。
- `API_KEY` 路由要求凭据有效且该路由 ID 在凭据的 `allowed-routes` 中。

`lb://` 服务名只允许字母、数字、点、下划线或连字符，不允许端口、用户信息、查询参数和片段；可选基础路径必须以 `/` 开头。静态目标与 `lb://` 目标都不能携带用户名密码或查询参数。请求转发前先按路由 `strip-prefix` 改写路径，再与服务目标的基础路径拼接；每次请求按服务目录选择实例，服务名和实例稳定标识写入访问日志。首次尝试前目录为空或没有可选实例时返回 `503 SERVICE_UNAVAILABLE`；连接失败映射为 `502`、响应超时映射为 `504`。是否重试由路由策略、方法与失败类别共同决定；重试找不到未尝试实例时保留最后一次失败结果，不改写为无实例 503。

每条已有路由都必须显式声明 `auth-policy`，配置不兼容省略该字段的旧格式。

### 路由 llm 与 llm-catalog 目标

每条路由只声明 `upstream-uri`、`dubbo`、`llm`、`llm-catalog` 中的一种。禁止缺失、空对象或显式 `null`。Nacos JSON `schemaVersion` 保持 `1`，省略新增可选字段时规范输出与 SHA-256 与旧配置完全一致。

- **`llm-catalog: true`**：固定 `path-pattern=/v1/models`、`methods=[GET]`、`auth-policy=API_KEY`、`strip-prefix=0`，禁止 `gray` 与 `max-request-size-bytes`；要求启用 LLM 能力。仅读当前配置快照与进程内熔断器状态（`CLOSED`/`DISABLED` → `"healthy"`，`OPEN`/`HALF_OPEN` → `"degraded"`），按当前 API Key `allowed-routes` 聚合授权逻辑模型，零上游网络探测，绝不泄露物理模型名、fallback、provider URL、单价或凭据。
- **`llm` 推理路由**：固定 `methods=[POST]`、`auth-policy=API_KEY`、`strip-prefix=0`，禁止 `gray`；`path-pattern` 与路由内全部模型的 `model-type` 必须严格对应：
  - `/v1/chat/completions` ↔ `chat`（允许配置 `max-request-size-bytes`）
  - `/v1/embeddings` ↔ `embedding`（允许配置 `max-request-size-bytes`）
  - `/v1/rerank` ↔ `rerank`（允许配置 `max-request-size-bytes`）
  - `/v1/images/generations` ↔ `image_gen`（禁止配置 `max-request-size-bytes`）
- 同一 `api-keys[].allowed-routes` 覆盖的多条 LLM 路由不得暴露同名逻辑模型。

YAML 与 JSON 的 `llm.models` 均为非空数组，各元素字段如下：

| 字段 | 规则 |
|---|---|
| `name` | 路由内唯一的逻辑模型名，大小写敏感，1～128 个字符，禁止空白与控制字符 |
| `display-name` | 可选展示名，1～128 字符，禁止空白与控制字符；省略时目录回退为 `name` |
| `model-type` | 可选，默认 `chat`；允许 `chat`、`embedding`、`rerank`、`image_gen` |
| `primary.provider`、`primary.model` | 已注册的 provider ID 和部署模型名，模型名沿用 `name` 字符规则 |
| `fallback` | 可选，结构同 `primary`，两者不能指向相同的 provider 和模型组合 |
| `quota.dimension` | `OWNER` 或 `API_KEY_ID`，来自鉴权后的身份 |
| `quota.window` | `DAILY`，按 UTC 自然日 |
| `quota.token-limit` | 每日上限，整数 `1..1000000000000`（`image_gen` 计量单位为每日生图张数） |
| `quota.max-output-tokens` | `chat` 必填正整数；非 `chat` 可选，填写时须为正整数 |
| `failover.enabled` | 默认 `false`，开启时必须配置备用部署 |
| `failover.statuses` | 默认 `[]`，只允许 `408,429,500,502,503,504` 的子集，拒绝重复，规范输出升序 |
| `capabilities` | 可选技术能力声明：`input-modalities`/`output-modalities`（`text`/`image`）、`context-window`、`max-output-tokens`、`tool-calling`、`structured-output`（`json_object`/`json_schema`）、`web-search` 及 `thinking` |
| `capabilities.thinking` | `mode`（`NONE`/`OPTIONAL`/`ALWAYS_ON`）、`supported-efforts`（`low`/`medium`/`high` 子集）、`default-effort`（统一取值 `none`/`low`/`medium`/`high`）、`compatible-with-tools`；`NONE` 要求空 `supported-efforts` 与 `default-effort=none`，`ALWAYS_ON` 禁止 `none` 且须在支持集合内，`OPTIONAL` 允许 `none` 或支持集合内值 |
| `spec` | 可选强类型端点规格：`dimension`（仅 `embedding`，`1..65536`）、`max-documents`（仅 `rerank`，`1..1024`）、`sizes`/`qualities`/`max-images`（仅 `image_gen`，`max-images` 为 `1..10`） |

`failover` 可省略。未声明状态时仍可按开关处理连接失败、首事件前断连及首字节超时。路由 `resilience.timeout` 只会收紧主部署总预算，`retry.max-attempts` 不触发重复生成。路由熔断只处理最终可用性；`400 BAD_REQUEST` 与 `400 INVALID_CAPABILITY` 均不消耗配额、不记熔断失败。改名、降额、跨日与故障结算细节见[架构说明](architecture.md#token-配额与费用)。

客户端提供一个 `Authorization: Bearer …` 或 `X-API-Key`，重复或并用返回 401。仅接收无查询参数的 `application/json`，请求体超路由 `max-request-size-bytes`（或默认 `server.max-request-size`）返回 413。请求必须为严格 UTF-8 JSON 对象，禁止重复键、尾随内容与控制穿透字段。网关向全部上游 LLM 请求透传经校验的 `X-Trace-Id`。

- **Chat（`/v1/chat/completions`）**：`stream` 默认 `false`；`n` 只允许 `1`；支持文本、工具调用以及 `role=user` 的 `image_url`（仅放行 `data:image/(png|jpeg|jpg|webp|gif|bmp);base64,...`，单图解码上限 20 MiB，单请求最多 10 张）；不支持识图或不支持所传 `reasoning_effort`（`none`/`low`/`medium`/`high`）时返回 `400 INVALID_CAPABILITY`。Base64 图片载荷从文本字节估算中剥离，按每图 1024 Token 估算预扣。方言翻译在各部署发送阶段执行以支持异构主备切换；非标准 `reasoning` 字段在阻塞和 SSE 响应中统一归一至 `reasoning_content`；`completion_tokens_details.reasoning_tokens`（或 `output_tokens_details.reasoning_tokens`）计入日志与 `kind="reasoning"` 指标，且遵循 `completion_tokens` 已含思考 Token 的不重复计费不变量。
- **Embeddings（`/v1/embeddings`）**：支持非空字符串、字符串数组（最多 2048 项）或整数向量数组；超 `spec.dimension` 返回 `400 INVALID_CAPABILITY`；按 `prompt_tokens` 结算配额与输入单价成本，响应 `model` 回写逻辑名。
- **Rerank（`/v1/rerank`）**：接受 `{model, query, documents, top_n}`；超 `spec.max-documents`（缺省 256）或 `top_n <= 0` 返回 400，`top_n > documents.size()` 自动向下截断；支持标准方言及 `DASHSCOPE` 原生重排协议双向翻译，统一输出降序 `results[].{index, relevance_score}`。
- **Images（`/v1/images/generations`）**：校验 `prompt`、`n`、`size`、`quality`、`response_format`（`url`/`b64_json`），超 `spec.sizes`/`spec.qualities`/`spec.max-images` 返回 `400 INVALID_CAPABILITY`；非流式响应上限遵循 provider `max-response-bytes`（最高 32 MiB）；按生成张数结算配额与整数 `image-price-microunits-per-image` 成本。

余量不足返回 `429 LLM_QUOTA_EXCEEDED`，`Retry-After` 为距 UTC 次日的向上取整秒数。Redis 预扣故障始终返回 503，即使普通限流使用 `FAIL_OPEN`。成功响应头 `X-ArgusGate-Deployment` 只显示 `primary` 或 `fallback`。客户端与 provider 的认证头、Cookie、内部身份头互不透传。

LLM 路由内错误保留网关 `code`、`message`、`traceId`，另含 `error.code/type/message`。能力不匹配返回 `400 INVALID_CAPABILITY`，参数或模型错误返回 `400 BAD_REQUEST`，凭据或协议错误映射到 502，不可用映射到 503，等待首字节或总预算超时映射到 504。流已开始时直接终止连接，禁止补发错误正文或拼接备用输出。LLM 访问日志额外追加 `llmEndpoint` 与 `reasoningTokens` 字段。

### 路由 dubbo 目标

Dubbo 目标与 HTTP、LLM 目标互斥。已有 HTTP 配置继续有效。

| YAML 字段（相对于 `dubbo`） | Nacos JSON 字段 | 类型 | 必填 / 规则 |
|---|---|---|---|
| `service` | 同名 | string | 必填，与 `lb://` 相同的安全服务名，只含字母、数字、点、下划线、连字符 |
| `interface` | 同名 | string | 必填，合法 Java 全限定接口名，不含空白、通配符或注入片段 |
| `method` | 同名 | string | 必填，合法 Java 方法名，不能以 `$` 开头，禁止 `$invoke` 等泛化入口 |
| `parameter-types` | 同名 | string[] | 必填，顺序即参数顺序；显式 `[]` 表示无参，缺失与 `null` 均非法 |
| `group` | 同名 | string | 省略为 `""`，显式 `null` 非法 |
| `version` | 同名 | string | 省略为 `""`，显式 `null` 非法；YAML 数字版本必须加引号 |
| `idempotent` | 同名 | boolean | 省略为 `false`；原生 `true` / `false`，不接受字符串、数字或 `null` |

YAML 和 JSON 使用完全相同的 Dubbo 字段名，不接受 `parameterTypes`、`parameter_types`、`interface-name` 等别名。未知字段、重复字段、缺失必填字段、错误类型均拒绝，错误只报告字段位置和安全原因。YAML 支持嵌套对象和规范平铺路径，如 `argusgate.routes[0].dubbo.parameter-types[0]`；数组索引必须从 0 连续递增。

```yaml
argusgate:
  routes:
    - route-id: demo-dubbo-echo
      path-pattern: /api/dubbo/echo
      methods: [POST]
      auth-policy: NONE
      strip-prefix: 0
      dubbo:
        service: demo-dubbo-provider
        interface: com.pppp.argusgate.demo.dubbo.DemoEchoService
        method: echo
        parameter-types: [java.lang.String]
        group: ""
        version: ""
        idempotent: false
      resilience:
        timeout: 2s
```

相同路由的完整 Nacos JSON 示例：

```json
{
  "schemaVersion": 1,
  "routes": [{
    "route-id": "demo-dubbo-echo",
    "path-pattern": "/api/dubbo/echo",
    "methods": ["POST"],
    "auth-policy": "NONE",
    "strip-prefix": 0,
    "dubbo": {
      "service": "demo-dubbo-provider",
      "interface": "com.pppp.argusgate.demo.dubbo.DemoEchoService",
      "method": "echo",
      "parameter-types": ["java.lang.String"],
      "group": "",
      "version": "",
      "idempotent": false
    },
    "resilience": {"timeout-ms": 2000}
  }],
  "api-keys": []
}
```

`auth-policy`、限流、熔断、总时限和实例健康沿用既有契约。Dubbo 不进行 HTTP 目标路径拼接，`strip-prefix` 只能省略或设为 `0`。单次时限来自路由 `resilience.timeout`，省略使用 `argusgate.upstream.response-timeout`。重试要求同时配置 `resilience.retry`、HTTP 方法为 `GET` / `HEAD` / `OPTIONS`，且 `idempotent=true`；`idempotent=false` 配置 retry 不会拒绝候选，但运行时不重试。连接失败和超时才可进入重试判断，业务异常、签名不存在、参数错误和容量过载不重试。

网关继续通过现有 Nacos 服务目录选择实例，Dubbo 只使用直连协议和泛化调用；不订阅 Dubbo 注册中心，不使用 Dubbo Cluster 负载均衡，自带 retries 固定为 `0`，cluster 固定为 `failfast`。Provider 使用独立服务名和 Dubbo 协议端口注册，并通过 `scheme=dubbo` 元数据与 HTTP 实例区分；协议不匹配的实例不参与选择，也不计失败。HTTP 旧实例缺少协议元数据时继续按 HTTP 处理。单个服务无实例只影响对应路由，不主动探活 Provider，也不使整个网关 readiness 下降。

#### 请求参数、响应与错误映射

客户端只能提供参数值，不能从路径、查询参数、请求头或请求体覆盖接口、方法、签名、group 或 version。请求体为 `Content-Type: application/json` 的 JSON 数组，例如调用 `echo(String)` 使用 `["hello"]`，`add(int,int)` 使用 `[1,2]`。无参方法只接受空请求体或 `[]`；查询参数不参与绑定，参数个数必须严格匹配，大小继续受 `max-request-size` 限制。

| 配置中的参数类型 | JSON 参数值与转换规则 |
|---|---|
| `boolean` / `java.lang.Boolean` | JSON boolean，不解析字符串 `"true"` |
| `byte` / `java.lang.Byte` | JSON 整数，`-128`～`127` |
| `short` / `java.lang.Short` | JSON 整数，`-32768`～`32767` |
| `int` / `java.lang.Integer` | JSON 整数，32 位有符号范围 |
| `long` / `java.lang.Long` | JSON 整数，64 位有符号范围 |
| `float` / `java.lang.Float` | JSON 数字，须在有限 float 范围，不接受溢出或静默截断 |
| `double` / `java.lang.Double` | JSON 数字，须在有限 double 范围，不接受溢出 |
| `java.math.BigDecimal` | JSON 数字，按十进制数值转换，不解析数字字符串 |
| `java.lang.String` | JSON string，不隐式转换其他类型 |
| `java.util.List` | JSON array，深拷贝隔离可变内容 |
| `java.util.Map` | JSON object，深拷贝隔离可变内容 |
| 合法业务全限定 POJO 类名，如 `com.example.Payload` | JSON object，字符串键 `class` 的值必须与声明类型完全一致；只校验结构、深拷贝，不在网关反射加载或实例化 |

基本类型不能接收 JSON `null`，包装类型与引用类型可以。业务 POJO 参数示例：配置 `parameter-types: [com.example.Payload]` 对应请求 `[{"class":"com.example.Payload","name":"demo"}]`。参数类型校验不加载下游接口或 POJO 类；数组、`void`、`char`、未列出的 `java.*` 类和 `javax.*`、`jdk.*`、`sun.*`、`com.sun.*` 平台类均在配置编译前拒绝，不支持任意对象反序列化。每次尝试取得隔离的参数副本，避免第一次调用修改参数污染重试。

成功响应为 `200` 和 JSON，Content-Type 为 `application/json`；返回 `null` 或 void 时响应体为 JSON `null`。结果超过 1 MiB 或序列化失败返回 502，不输出完整超大结果。

| 场景 | HTTP 状态 / code | 重试及记录 |
|---|---|---|
| 非 JSON、非数组、参数个数/类型/范围错误、Content-Type 错误 | `400 BAD_REQUEST` | 不选实例、不调用、不计熔断或实例失败 |
| 无协议匹配的可选实例 | `503 SERVICE_UNAVAILABLE` | 不计熔断失败 |
| Dubbo 线程池队列已满 | `503 SERVICE_UNAVAILABLE` | 不重试、不计下游失败 |
| 连接失败、Provider 不可达 | `502 BAD_GATEWAY` | 满足上述幂等条件时可重试，记录失败 |
| 接口/方法/参数签名不存在、Provider 业务异常 | `502 BAD_GATEWAY` | 不重试，记录失败，不把内部异常消息返回客户端 |
| 单次调用超时 | `504 GATEWAY_TIMEOUT` | 满足上述幂等条件时可重试，记录失败 |
| 熔断打开或半开许可已满 | `503 CIRCUIT_OPEN` | 沿用现有 Retry-After 契约 |
| 客户端取消 | 无响应 | 停止重试、不计下游失败，丢弃迟到结果 |

只传递可信 `traceId` 和认证成功后的 `apiKeyId`、`owner`，单次尝试结束后清理线程上下文；公开路由不设置身份。不传原始 API Key、Authorization 或任意客户端请求头。参数、返回值、业务异常消息和完整 Dubbo URL 不写入日志或指标标签。`/actuator/configsnapshot` 对 Dubbo 目标仅新增 `targetKind=DUBBO`、`serviceName`、`interfaceName`、`method`，不输出参数类型、参数值、group、version 或实例列表；HTTP 摘要字段保持原样。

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
普通 HTTP 的 `CLIENT_IP` 以 TCP 对端为信任起点。`argusgate.server.trusted-proxies` 为启动时读取的地址或 CIDR 列表，默认空。例如 `["192.0.2.10", "2001:db8::/64"]`。只有可信对端才从右向左解析 X-Forwarded-For，取首个非可信地址。链内无候选时采用单个有效的 X-Real-IP，畸形链退回对端。限流和上游 X-Forwarded-For、X-Real-IP 共用解析结果。边缘反代应覆盖外部地址头。LLM 入口使用原连接地址。

`API_KEY` 和 `OWNER` 只能用于 `auth-policy: API_KEY` 的路由；公开路由使用这两种维度会在配置编译阶段被拒绝，不会等到请求到达才发现没有身份。

限流策略属于完整配置候选和运行时快照。静态来源修订摘要包含策略字段；Nacos 来源继续使用完整内容摘要。热更新只影响后续请求，在途请求继续使用进入处理器时的旧快照。策略热更新后的现有令牌先按新容量截断；容量或补充速率变化不会把新速率追溯应用到策略变更前的 elapsed 时间。维度变化会形成新桶；只改容量或补充速率不换 Key、不清零已有令牌。Redis Key 不包含配置版本。

### 路由 resilience 策略

`resilience` 缺失时：单次尝试使用全局 `argusgate.upstream.response-timeout`、只调用一次、不启用熔断；`lb://` 被动健康仍生效。三个子项独立可选，`retry` 或 `circuit-breaker` 出现时其内部字段全部必填，没有隐含默认值。

| YAML 字段（相对于 `resilience`） | Nacos JSON 字段 | 类型 | 范围 / 缺省行为 |
|---|---|---|---|
| `timeout` | `timeout-ms` | Duration / 整数毫秒 | `10ms`～`30s`（JSON `10`～`30000`）；省略使用全局响应超时 |
| `retry.max-attempts` | 同名 | int | `1`～`3`，包含第一次调用；省略整个 `retry` 表示一次 |
| `retry.initial-backoff` | `retry.initial-backoff-ms` | Duration / 整数毫秒 | `0`～`5s`（JSON `0`～`5000`） |
| `retry.max-backoff` | `retry.max-backoff-ms` | Duration / 整数毫秒 | `0`～`10s`（JSON `0`～`10000`），不得小于 initial |
| `circuit-breaker.sliding-window-size` | 同名 | int | `5`～`1000`，最近逻辑请求的计数窗口 |
| `circuit-breaker.minimum-calls` | 同名 | int | `1`～`sliding-window-size` |
| `circuit-breaker.failure-rate-threshold` | 同名 | int | `1`～`100` 的整数百分比，达到或超过即打开 |
| `circuit-breaker.wait-duration-in-open-state` | `circuit-breaker.wait-duration-in-open-state-ms` | Duration / 整数毫秒 | `100ms`～`10m`（JSON `100`～`600000`） |
| `circuit-breaker.permitted-calls-in-half-open` | 同名 | int | `1`～`20`，半开探测逻辑请求许可数 |

以下 YAML 是演练路由片段；完整启动配置仍需提供相应 Key。静态模式可把 `upstream-uri` 换成 `http://127.0.0.1:8082`，`lb://` 要求启用 Nacos。

```yaml
argusgate:
  routes:
    - route-id: demo-http
      path-pattern: /api/demo/**
      methods: [GET, POST]
      upstream-uri: lb://demo-provider
      strip-prefix: 2
      auth-policy: API_KEY
      resilience:
        timeout: 2s
        retry:
          max-attempts: 3
          initial-backoff: 50ms
          max-backoff: 500ms
        circuit-breaker:
          sliding-window-size: 20
          minimum-calls: 10
          failure-rate-threshold: 50
          wait-duration-in-open-state: 30s
          permitted-calls-in-half-open: 3
```

同一路由的 Nacos JSON 片段如下，必须放入完整配置的 `routes` 数组发布：

```json
{
  "route-id": "demo-http",
  "path-pattern": "/api/demo/**",
  "methods": ["GET", "POST"],
  "upstream-uri": "lb://demo-provider",
  "strip-prefix": 2,
  "auth-policy": "API_KEY",
  "resilience": {
    "timeout-ms": 2000,
    "retry": {
      "max-attempts": 3,
      "initial-backoff-ms": 50,
      "max-backoff-ms": 500
    },
    "circuit-breaker": {
      "sliding-window-size": 20,
      "minimum-calls": 10,
      "failure-rate-threshold": 50,
      "wait-duration-in-open-state-ms": 30000,
      "permitted-calls-in-half-open": 3
    }
  }
}
```

YAML 的定向严格绑定只覆盖 `argusgate.routes` 列表及其嵌套对象，不把整个应用改成严格模式。路由与容错字段只接受本文的 kebab-case 规范名；未知字段、重复字段、缺失必填字段、类型错误、越界和空策略对象都拒绝，`maxAttempts`、`max_attempts` 等 relaxed binding 字段别名也拒绝。嵌套写法、`argusgate.routes` 点分列表写法和 `argusgate.routes[0].resilience.retry.max-attempts` 完全平铺写法遵循相同类型与对象规则；整数不能写成带引号的 `'3'`，但允许使用解析后为合法整数的 Spring `${...}` 占位符。YAML anchor/alias 与 merge 继续支持，其他配置的 relaxed binding 保持原有行为。Nacos JSON 对嵌套对象执行相同严格校验；错误仅报告字段位置与安全原因。

真实启动在 Spring ConfigData 加载之后、配置属性绑定之前检查生效路由列表，遵循 Spring 的 profile 激活、文档优先级与列表整体替换规则；未激活或被高优先级路由列表覆盖的文档不会解析其路由占位符。所有 YAML 文档仍须满足 Spring 加载器的语法与重复键要求，即使文档未激活。YAML 加载阶段的错误仅保留安全原因与行列位置，不输出 SnakeYAML 原文片段或底层异常；路由整数类型错误和溢出在绑定前安全拒绝，不回显配置原值。

策略随完整候选原子发布，静态来源修订摘要包含容错字段，Nacos 摘要仍覆盖完整内容；`schemaVersion` 保持 `1`。请求超时与重试使用进入处理器时固定的快照。默认 `application.yml` 的 demo HTTP 路由不加入 `resilience`；`deploy/nacos/argusgate-gateway.json` 主示例仅给 `demo-dubbo-delay` 加入 100ms 超时用于展示 Dubbo 超时映射，不配置重试或熔断。

### 路由 gray 策略

`gray` 是可选路由字段。当前静态 YAML 模式未启用服务发现，以下 YAML 仅说明绑定格式。实际使用服务路由时启用 Nacos 并发布完整 JSON。灰度只适用于 `lb://` 服务目标或 Dubbo 目标：静态 `http`/`https` 目标携带 `gray` 时整份候选拒绝；未启用服务发现时同样拒绝。Nacos JSON 的 `schemaVersion` 保持 `1`，旧配置无需迁移。

| YAML / JSON 字段 | 类型 | 必填 | 规则 |
|---|---|---|---|
| `baseline-version` | string | 是 | 基线版本，长度 `1..128`，不得含空白或控制字符 |
| `candidate-version` | string | 是 | 候选版本，规则同上且必须与基线不同 |
| `candidate-basis-points` | int | 是 | `0..10000`；`500` 表示 5% |
| `key` | string | 是 | 严格使用 `API_KEY_ID`、`OWNER` 或 `HEADER` |
| `header-name` | string | 仅 `HEADER` | 长度 `1..64` 的 HTTP token。禁止使用 `X-Trace-Id`（忽略大小写），因为追踪标识会写入访问日志和错误响应。其他键携带此字段时拒绝 |
| `fallback` | string | 否（默认 `BASELINE`） | `BASELINE` 或 `FAIL` |

版本名不裁剪、不截断、不做大小写折叠，比较区分大小写。`API_KEY_ID` 和 `OWNER` 要求路由 `auth-policy=API_KEY`；`HEADER` 可用于 `NONE` 或 `API_KEY` 路由，但请求头仅用于分桶，不能作为授权、计费或安全隔离依据。一条路由最多一个基线版本和一个候选版本。

YAML 示例：

```yaml
argusgate:
  routes:
    - route-id: demo-http
      path-pattern: /api/demo/**
      methods: [GET, POST]
      upstream-uri: lb://demo-provider
      strip-prefix: 2
      auth-policy: API_KEY
      gray:
        baseline-version: v1
        candidate-version: v2
        candidate-basis-points: 500
        key: HEADER
        header-name: X-User-Id
        fallback: BASELINE
```

Nacos JSON 示例：

```json
{
  "route-id": "demo-http",
  "path-pattern": "/api/demo/**",
  "methods": ["GET", "POST"],
  "upstream-uri": "lb://demo-provider",
  "strip-prefix": 2,
  "auth-policy": "API_KEY",
  "gray": {
    "baseline-version": "v1",
    "candidate-version": "v2",
    "candidate-basis-points": 500,
    "key": "API_KEY_ID",
    "fallback": "BASELINE"
  }
}
```

运行语义：

- 灰度归属在鉴权与限流成功之后、第一次上游尝试之前决定一次，并固定在该逻辑请求内；鉴权或限流拒绝的请求不消耗候选流量。
- 分桶输入是算法标识、路由 ID、分流键类型和分流键值，使用长度前缀后计算 SHA-256，取前 4 字节无符号大端整数对 `10000` 取模。比例和版本名不参与哈希，因此调整比例或改名不会让已有键整体换桶；修改路由 ID 会改变分桶。
- `HEADER` 按 HTTP 原始字节严格解码 UTF-8，普通请求头的透传规则保持不变。缺失、为空、同名多值、超过 `1024` 字节、编码非法或含控制字符时归入基线。API Key ID 或 owner 缺失也归入基线。
- 命中候选后，重试只在该候选版本内选择实例，不会因单次失败跳到基线。候选实例全部不可用（不存在、未声明版本、版本非法、协议不匹配或不健康）时按 `fallback` 处理：`BASELINE` 仅在基线仍有可用实例时回退并记录回退；`FAIL` 返回 `503 SERVICE_UNAVAILABLE`。基线归属没有基线实例时也不会溢出到候选。
- 回退仍是同一轮容错执行中的一次普通尝试，受原总时限、`max-attempts`、方法和幂等限制约束，不额外增加重试次数。回退后后续重试继续留在基线。只有实际向基线派发才记录回退。基线已有真实调用但重试没有新实例时保留最后一次响应或错误。
- 下游通过既有 SDK 注解 `version` 注册为 Nacos 元数据 `argusgate.service.version`。元数据缺失或非法只影响灰度选择，不会把该实例从非灰度路由中移除；版本变化会退休该实例旧版本的被动健康状态和轮询权重。
- 灰度策略随完整候选原子发布。热更新只影响新请求；在途请求继续使用进入处理器时的快照和灰度归属。配置中心创建草稿、发布和回滚使用同一共享校验，不新增灰度专用发布通道。

### 超时、重试与熔断的运行语义

- 重试只允许 `GET`、`HEAD`、`OPTIONS`，且失败必须是连接失败/连接超时、响应超时或上游 `502`、`503`、`504`。其他 4xx/5xx（包括 `500`）、网关内部错误、无实例、熔断拒绝、路由/鉴权/限流失败和客户端取消均不重试。`POST`、`PUT`、`PATCH`、`DELETE` 及其他方法一律不自动重试，`Idempotency-Key` 不放宽此限制；字节能重发不代表业务能安全执行两次。
- 第 `i` 次重试前的基础退避为 `base_i = min(initial-backoff × 2^(i-1), max-backoff)`；实际使用等抖动，在 `[base_i / 2, base_i]` 内均匀取值，base 为 0 时等待为 0。
- 总时限从终端容错编排开始，以单调时钟计算，不含路由、鉴权和限流耗时：`timeout × max-attempts + Σ base_i`。例如 `2s`、3 次、50ms/500ms 的上界为 `6.15s`；不会把每次等待都按 `max-backoff` 重复放大。单次时限取 timeout 与剩余预算的较小值，退避计入预算；不足以退避并开始下一次尝试时返回最后一次失败。
- 静态目标重试同一地址；`lb://` 重试排除本次已尝试实例，从其余未摘除实例选择，恢复探测按实例健康规则优先。没有新实例时停止并返回最后一次失败。只返回最终响应，不拼接中间失败，也不暴露实例列表。
- 每次尝试重建 HTTP 请求，保留同一请求体、可信身份及 `X-Trace-Id`；鉴权和限流在终端前仅执行一次，重试不重复消耗令牌。超时取消当前 exchange，迟到响应不能覆盖已返回结果。客户端取消会停止当前调用及退避、不再重试、不计下游失败。
- 熔断按 `routeId` 隔离，每个逻辑请求最多记录一次：最终状态 `<500` 为成功（包括 4xx），最终 5xx、连接失败或响应超时为失败；取消、无实例、熔断拒绝、路由/鉴权/限流及内部配置错误不记录。中间重试失败只进入实例健康判断。
- 关闭状态保留最近窗口样本，达到最小样本数且失败率达到阈值时打开。打开时不选实例、不调用上游，返回 `503 CIRCUIT_OPEN`；`Retry-After` 是剩余打开秒数向上取整，至少为 1。拒绝不延长打开时间，也不计入窗口。
- 打开等待到期，由下一请求触发半开；最多放入配置许可数的逻辑探测请求。任一失败立即重新打开并重新计时，达到许可数的成功后关闭且清空窗口；超额拒绝仍为 `CIRCUIT_OPEN`，`Retry-After: 1` 只表示最小间隔。取消释放许可且不计结果；旧代次结果不改变新状态。
- 同一 `routeId` 热更新保留熔断状态与窗口，准入、记录和转换按当前已发布策略判断；窗口缩小时只保留最新样本。删除路由或禁用熔断会清理状态，在途迟到结果丢弃；再次启用从关闭开始。未经过熔断准入的旧请求不补记结果。熔断和健康状态都只在本进程维护，不写入 Redis 或 Nacos。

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

允许所有 Key 已禁用或已过期时启动或更新。请求处理时检查状态和到期时间，`expires-at` 时刻起视为过期；失效凭据仍返回 401。支持同一 owner 的多把有效 Key 并存，当前不提供自动轮换或凭据管理接口。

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
- `schemaVersion` 保持为 `1`；`rate-limit` 和 `resilience` 都是可选新增字段，旧 JSON 无需迁移并继续有效。时长字段按对应策略使用 `*-ms` 整数毫秒名，不接受 YAML Duration 字符串。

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
| 请求参数超出逻辑模型声明能力 | 400 | `INVALID_CAPABILITY` |
| Key 缺失、格式非法、不存在、禁用或过期 | 401 | `UNAUTHORIZED`；`WWW-Authenticate: ApiKey realm="ArgusGate"` |
| 身份有效，但无路由权限 | 403 | `FORBIDDEN` |
| 路由不存在 | 404 | `ROUTE_NOT_FOUND` |
| 方法不允许 | 405 | `METHOD_NOT_ALLOWED`；`Allow` |
| 请求体超限 | 413 | `PAYLOAD_TOO_LARGE` |
| 令牌不足 | 429 | `RATE_LIMITED`；`Retry-After` 与限流头 |
| 网关内部处理失败或重复执行下一步 | 500 | `INTERNAL_ERROR` |
| 连接超时、连接失败或其他上游调用异常 | 502 | `BAD_GATEWAY` |
| 服务目标首次尝试前没有可选实例、实例列表为空或全部被摘除 | 503 | `SERVICE_UNAVAILABLE`；不记熔断失败 |
| 路由熔断打开或半开许可已满 | 503 | `CIRCUIT_OPEN`；`Retry-After` 与 `X-Trace-Id` |
| Redis 故障且 `failure-mode=FAIL_CLOSED` | 503 | `RATE_LIMIT_UNAVAILABLE` |
| 上游未在本次尝试时限内返回完整响应，且重试未恢复 | 504 | `GATEWAY_TIMEOUT` |

所有 401 都不通过响应区分凭据状态。鉴权失败不调用上游。普通 HTTP 下游正常返回的 4xx、5xx 状态码和响应体原样透传。模型服务错误按 LLM 目标规则安全映射。

## 访问日志

按请求记录字段 `traceId`、`configVersion`、`method`、无查询参数的 `path`、`routeId`、`upstreamService`、`upstreamInstance`、`upstreamAttempts`、`circuitState`、`circuitOutcome`、`status`、`durationMs`、`apiKeyId`、`owner`、`errorCode`、`authFailure`、`rateLimitOutcome`、`rateLimitDimension`、`rateLimitRemaining`、`grayCohort`、`grayVersion`、`grayFallback` 和 `outcome`；缺失值使用 `-`。

容错字段约定：

| 字段 | 值 / 含义 |
|---|---|
| `upstreamAttempts` | 实际发起的上游尝试数；鉴权、限流、熔断拒绝或首次无实例为 `0` |
| `circuitState` | 小写 `disabled`、`closed`、`open`、`half_open`；未参与熔断为 `disabled`，参与时反映编排记录的熔断状态 |
| `circuitOutcome` | 小写 `not_applicable`、`success`、`failure`、`rejected`、`cancelled`；未参与或不应计数为 `not_applicable`，参与熔断的客户端取消为 `cancelled` |
| `upstreamInstance` | 最后一次实际发起尝试的实例稳定标识；静态目标或未实际选择调用实例时为 `-`，不输出尝试实例列表 |

熔断状态转换日志记录 `routeId`、`from`、`to`、`reason`、`nextProbeAt`，原因如 `failure_rate_threshold`、`wait_elapsed`、`probe_failed`、`probe_succeeded`、`policy_update`；初始化与移除另记安全状态日志。实例摘除/恢复日志记录 `service`、`instanceId`、`state=ejected|recovered`、`reason=failure_threshold|probe_failed|probe_succeeded` 和 `nextProbeAt`。这些日志在状态变化时产生，不按请求重复刷同一状态；无下次探测时间用 `-`。

限流字段约定：

- `rateLimitOutcome` 使用小写值 `not_applicable`、`allowed`、`rejected`、`degraded`；
- `rateLimitDimension` 使用枚举大写值 `ROUTE`、`API_KEY`、`OWNER`、`CLIENT_IP`，未配置限流或维度未知时为 `-`；
- `rateLimitRemaining` 记录向下取整后的剩余令牌，未配置限流或降级时为 `-`；
- `FAIL_OPEN` 放行和 `FAIL_CLOSED` 返回 503 都记录 `degraded`；`FAIL_CLOSED` 同时记录 `errorCode=RATE_LIMIT_UNAVAILABLE`；`rejected` 只表示令牌不足导致的 429，不把 Redis 故障混入超限口径；
- 降级时只要维度已知就记录维度，但不记录原始维度值、Redis Key、密码或完整脚本参数。静态目标或尚未选择实例时 `upstreamService`、`upstreamInstance` 为 `-`；已选择实例后即使连接失败也记录服务名与实例稳定标识。`upstreamInstance` 只写入 1～256 个字母、数字、点、下划线、连字符、冒号、`#` 或 `@` 组成的稳定实例标识（兼容 `service:cluster:ip:port` 回退标识与 Nacos 默认 `ip#port#cluster#group@@service` 标识）；不满足的实例在目录层被单独过滤，不参与选择，过滤日志只记录拒绝数量，以保证 `key=value` 日志字段可稳定解析。拒绝请求也经过同一日志过滤器。耗时以单调时钟计算，覆盖请求处理与上游响应接收，不包括响应写回完成后的网络耗时。

日志不记录完整上游 URL、请求头、查询参数、请求体、响应体、实例列表、API Key 或完整哈希。鉴权失败（包括 403）只记录失败类别，不记录 `apiKeyId`、`owner`；未认证时也不会记录客户端伪造的身份。失败类别仅为 `missing`、`invalid`、`disabled`、`expired`、`forbidden`。下游自身错误的 `errorCode` 为 `-`。

请求在处理期间取消时，访问日志以 `status=499` 标记取消（已提交 SSE 保留 `200`、未提交流为 `-`），不向客户端生成 HTTP 499 或 500 响应。`outcome` 按首次取消来源记录 `shutdown_cancelled`（优雅关闭超时取消）、`client_disconnected`（客户端断开或写出失败）或 `cancelled`（其他无法归类的取消）；取消来源首次确定后不被后续回调覆盖。请求指标同名标签 `outcome` 使用同一组值，既有按 `status=499` 或 `outcome="cancelled"` 的查询仍能匹配历史通用取消，但需区分两类来源时应使用新值；LLM `streamResult` 仍固定为 `cancelled`，配额与流终态仍只结算一次。

配置更新日志在成功时记录旧版本、新版本、路由数量和 Key 数量，Nacos 模式还记录来源和修订摘要短前缀；在失败时记录当前版本和安全的失败原因，不记录完整配置或凭据。服务发现日志只在连接状态变化、同步失败和恢复时记录，恢复日志包含脱敏实例数量 `instances`，避免按请求或按轮询刷屏；日志不含 Nacos 地址、凭据或完整实例列表。

## 已知边界与后续范围

主动健康探活、跨网关共享熔断、慢调用熔断、熔断管理 API、隔离舱和请求排队尚未实现。普通令牌桶按每逻辑请求消耗 1 个令牌，与 LLM Token 配额独立。暂不支持本地限流兜底、Dubbo Triple、Dubbo 流式调用及回调。配置中心接管后不提供重新导入、强制覆盖与自动漂移修复。普通 HTTP 上游响应体上限尚未实现，Dubbo 返回结果采用本文的 1 MiB 上限。

### 普通 HTTP 请求头边界

核对 ZhiMesh 的 TokenFilter、ExtApiAuthFilter、TraceFilter、IPAddressUtil、InternalKnowledgeHeaders 和 InternalServiceAuthFilter 后，按大小写无关的名字处理所有重复值。

- 保留业务 Authorization。清除外部 X-API-Key、X-Gateway-*、X-Route-Id，按认证结果生成 X-Gateway-Api-Key-Id 和 X-Gateway-Owner。路由名符合 `[A-Za-z0-9._-]+` 时写 X-Gateway-Route-Id。X-Trace-Id 只写网关校验或生成的单值。
- 清除 X-User-*（含 Id、Uuid）、X-Team、X-Team-*、X-Role、X-Role-*、X-Roles、X-Admin、X-Is-Admin。
- 清除 X-Caller-*（User-Id、User-Uuid、Admin）、X-Internal-*（Service-Token、Contract-Version）、X-Remaining-Budget-Ms、X-Operation-Id。
- 清除 Forwarded、Proxy-Client-IP、WL-Proxy-Client-IP、HTTP_CLIENT_IP，重新生成 X-Forwarded-For、X-Real-IP、X-Forwarded-Host 和 X-Forwarded-Proto。

### ZhiMesh 上传示例

```yaml
argusgate:
  server:
    large-request-budget: 128MB
  routes:
    - route-id: zhimesh-upload
      path-pattern: /api/upload/**
      methods: [POST]
      upstream-uri: http://core:9999
      strip-prefix: 1
      auth-policy: NONE
      max-request-size-bytes: 23068672
```

路径按 S1-B 实际控制器映射配置。22 MiB 为 20 MiB 整次请求额外预留 2 MiB 的 multipart 编码空间，业务仍按实际 multipart 限制整次 20 MiB、单文件 10 MiB。超出路由上限由网关直接拒绝；业务拒绝原样转发。发布含此字段的配置前先升级读取端，回滚先恢复旧配置。
