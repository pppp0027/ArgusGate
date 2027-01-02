# ArgusGate 架构

## 当前阶段

Netty 接收请求头时固定配置快照，依次执行访问日志、路由、鉴权、限流和可选的灰度归属决策。普通 HTTP 与 Dubbo 复用熔断、实例选择和有限重试。LLM 在独立执行器中处理 Token 配额、主备部署与 SSE。熔断状态留在进程内，Redis 承载共享限流桶和独立的每日 Token 配额。管理面提供健康检查、指标和只读配置快照。

默认使用静态 YAML，启用 Nacos 后使用远程完整 JSON。SDK 注册下游端点，配置中心使用 PostgreSQL 保存版本、发布状态、Outbox、审计和幂等记录，工作器通过 Nacos CAS 发布。网关独立复核候选并原子更新，在途请求继续使用原快照。

## 模块职责与依赖方向

| 模块或目录 | 职责 | 项目内直接依赖 |
|---|---|---|
| `gateway-model` | 跨上下文共享的完整配置候选、Route、鉴权/限流/容错策略、ApiKey 与可信身份契约，以及严格 JSON 编解码、规范输出和整份校验 | 无 |
| `gateway-core` | 流量治理；入口、配置快照、过滤器链、路由、鉴权、Redis 限流、超时重试、路由熔断、被动健康、日志、Nacos 配置与服务发现、平滑加权轮询、HTTP 转发、独立管理面与观测 | `gateway-model` |
| `gateway-center` | 配置管理、校验、版本、发布、回滚、审计与 Nacos CAS 发布工作器 | `gateway-model` |
| `gateway-sdk` | 下游注解扫描、端点编译校验、Nacos 批量注册与生命周期 | 无 |
| `demo-provider` | 使用 SDK 声明 HTTP 与可选 Dubbo 端点，提供回显与程序化 Dubbo 导出 | `gateway-sdk` |
| `deploy` | 部署文件，包含本地 Nacos、PostgreSQL、Redis、完整 Compose 与 Prometheus 抓取配置，不参与 Maven 模块聚合 | 无 |

项目内依赖方向固定为：

```text
gateway-core   -> gateway-model
gateway-center -> gateway-model
demo-provider  -> gateway-sdk
```

`gateway-core` 不依赖 `gateway-center`，`gateway-sdk` 不依赖 `gateway-core`。配置中心不参与请求转发。单模块使用的模型留在所属模块内，只有跨上下文共享的概念与契约才进入 `gateway-model`；不设置万能 `common` 模块。

## 三个限界上下文

### 流量治理上下文：gateway-core

负责请求进入后的匹配、访问控制、流量治理与上游调用。通过配置契约接收路由与策略，通过注册元数据识别可用上游实例，不调用配置管理上下文或服务注册上下文的内部类。

### 配置管理上下文：gateway-center

负责配置的有效性、版本发布、回滚与审计，通过公开配置契约向流量治理上下文提供配置。配置版本与发布过程可以用聚合和版本模型表达，配置中心不位于请求转发热路径。

配置中心拥有 PostgreSQL 中的版本、发布状态、Outbox、审计和幂等记录，并通过 Nacos CAS 发布；网关仍直接读取 Nacos，不依赖中心数据库。中心只发布完整配置，不生成路由，也不承诺网关实例已应用。详见“配置中心发布边界”。

### 服务注册上下文：gateway-sdk

负责下游 Spring Bean 的端点注解扫描、配置校验和 Nacos 临时实例注册。示例应用 `demo-provider` 是该 SDK 的使用方；它不再持有 Nacos 客户端，只声明 HTTP 与可选 Dubbo 端点并导出 Dubbo 服务。SDK 只注册实例，不扫描 Controller 路径、不生成或发布网关路由。

SDK 依赖 Spring Boot 自动配置、Spring Context、SLF4J 与 Nacos Client 3.3.0，不依赖 `gateway-model`、`gateway-core`、Dubbo、Netty、Redis 或 Spring Cloud。纯 Dubbo 端点应用不要求 Web 依赖，Dubbo 导出由应用负责。Nacos 类型只在 SDK 的基础设施适配层出现，不进入公开注解、注册端点定义或 demo。

上下文之间只通过配置契约、注册元数据和公开接口通信。网关继续消费原有服务目录与 `scheme` 元数据，不调用 SDK 内部类。

## 已落地的请求链路

```text
客户端
  -> NettyHttpServer（监听 argusgate.server.port）
  -> HttpServerCodec（HTTP/1.1 编解码）
  -> HttpObjectAggregator（请求体上限，超限返回 413）
  -> GatewayHttpHandler（协议适配、按连接排队、写回响应）
  -> GatewayRequestProcessor（读取并固定 GatewayConfigSnapshot、单次 RequestContext、traceId）
  -> AccessLogFilter（包围后续处理，记录最终状态、configVersion 与安全字段）
  -> RouteFilter -> snapshot.routes()（纯 Java 路由匹配、方法与路径裁剪）
  -> ApiKeyFilter -> snapshot.authenticator()（公开路由跳过认证，受保护路由验证凭据与权限）
  -> RateLimitFilter -> RateLimitChecker（无策略直接放行；异步检查令牌桶并设置 429/限流头或按失败模式降级）
  -> ResilientUpstreamExecutor（终端：熔断准入、总预算、每次尝试、退避与取消编排）
     -> CircuitBreakerRegistry（按 routeId 准入，最终按逻辑请求记录一次）
     -> UpstreamTargetResolver -> ServiceDirectory（每次尝试重新选择，排除已尝试/摘除实例）
     -> HttpUpstreamInvoker（单次异步 HTTP，时限覆盖聚合响应体或 SSE 首块）
     -> 上游（当前为 demo-provider 的 /echo/**）
     -> ServiceDirectory（按本次尝试结果更新被动健康）
     -> 可重试失败且方法/预算允许时，异步退避后回到实例选择
```

### 模块内部边界

`gateway-core` 按能力分包：

| 包 | 职责 |
|---|---|
| `config` | 启动配置绑定与转换、候选编译、不可变快照、原子存储与业务组件装配 |
| `config/nacos` | Nacos 配置客户端适配、启动引导、监听激活与运行时装配 |
| `lifecycle` | 进程阶段与在途请求登记，供业务服务器优雅关闭和健康检查使用 |
| `dependency` | Nacos 配置、Nacos 发现与 Redis 的依赖状态缓存，健康检查只读缓存 |
| `observability` | 中性指标契约与低基数标签归一化 |
| `observability/micrometer` | Micrometer 适配器、gauge 注册与路由/服务删除后的指标清理 |
| `management` | Actuator 管理面适配：liveness/readiness、只读配置快照与指标/健康装配 |
| `server` | Netty 服务端、Pipeline 和生命周期 |
| `handler` | Netty 请求与网关内部请求模型之间的适配 |
| `request` | 请求/响应模型、单次请求上下文及统一处理入口 |
| `filter` | 异步过滤器扩展点、显式链执行、访问日志 |
| `route` | 复用路由表与匹配规则，路由过滤器不依赖 Netty |
| `auth` | API Key 校验与鉴权过滤器，使用注入的 Clock |
| `ratelimit` | 限流过滤器、维度解析、结果与失败策略、无歧义 Redis Key 摘要 |
| `ratelimit/redis` | Lettuce 异步适配、Lua 脚本加载与执行、在途并发与生命周期 |
| `registry` | 服务目录、订阅协调、发现恢复退避、首次同步就绪视图、平滑加权轮询与实例被动健康 |
| `registry/nacos` | Nacos 命名服务适配与实例转换 |
| `resilience` | 重试资格、指数退避与等抖动、总预算、熔断状态机、计数滑动窗口与有界延迟调度 |
| `invoker` | 终端容错编排、每次尝试的目标解析、单次 HTTP 调用、故障分类适配和头策略 |
| `error` | 网关错误码、异常、统一 JSON 响应与上游错误映射 |

路由匹配只处理字符串路径和方法，可以用普通单元测试验证。Netty Handler 不实现路由算法或 HTTP 客户端细节。后续增加 Dubbo 调用时，只需在 `invoker` 增加实现，不改 Netty 入口。

### 过滤器链与编排

`GatewayConfiguration` 显式声明访问日志、路由、鉴权、限流的顺序。`GatewayRequestProcessor` 只接受 `ResilientUpstreamExecutor` 作为终端，由它组合单次 HTTP 调用与容错规则；测试也通过同一入口装配，不保留绕过容错与实例健康反馈的直连构造路径。顺序固定为 `AccessLog -> Route -> ApiKey -> RateLimit -> Terminal`：先路由才知道策略，先鉴权才有可信 `keyId`/`owner`，限流在终端前执行使超限请求不选择实例、不调用上游；401、403、404、405 不消耗令牌。`GatewayFilter` 只暴露请求上下文和一次性的下一步，返回 `CompletableFuture<GatewayResponse>`。过滤器可以短路或进行响应后处理；每个请求独立创建链执行状态，重复执行下一步会返回内部错误并取消尚未完成的下游处理，不会再次调用上游。

`GatewayErrors` 统一错误映射和序列化规则，在各步处理同步异常与异步失败，使外层日志看到已映射的最终状态。普通过滤器异常映射为 500，只有上游调用失败走 502/504 规则；下游实际返回的 4xx/5xx 不标记为网关错误。不保留第二套编排实现。

Netty 适配层产生的 400、413 以明确的拒绝原因与安全请求元数据进入同一链，在路由前结束，仍经过访问日志；无法解析的请求路径记作 `-`。访问日志只记录路径、traceId、路由、可信身份、最终状态、耗时及错误类别，不记录查询参数、请求头、请求体或凭据；鉴权失败时仅记录失败类别，不记录身份字段。取消中的请求使用日志状态 499，不产生 HTTP 499 响应。

### 鉴权与身份传递

先路由后鉴权，才能依据路由的 `NONE` / `API_KEY` 策略决定是否认证，并按 Route ID 校验权限。因此不提供 Key 也可能得到 404 或 405；这允许观察路由是否存在，是当前明确选择的行为。未声明路由策略时启动失败。

ApiKey 配置只保存 SHA-256 哈希，客户端提交单个、有界且格式合法的 Key。认证时以 `MessageDigest.isEqual` 比较固定长度摘要，再校验状态、请求处理时刻和路由权限。过期时间使用可注入的 `Clock`，到期时刻本身即失效。所有 Key 禁用或过期时允许应用启动，但受保护请求仍拒绝访问。

API Key 应由密码学安全随机源生成，具有足够熵；攻击者难以通过枚举恢复此类随机凭据，SHA-256 可以在请求热路径以较小成本完成验证。用户密码通常来自低熵的人类选择，需要慢哈希提高离线猜测成本；将这种策略直接用于每次随机 API Key 校验会增加热路径成本。SHA-256 本身不为弱口令提供保护，因此本地示例也生成随机 Key。

缺失、无效、禁用和过期的凭据统一返回相同 401 JSON 与认证挑战头，不对调用方区分原因；只有已认证但无路由权限才返回 403。认证失败不会调用上游。多个 Key 可属于同一 owner，支持轮换期间并存，不提供轮换管理接口。

`HttpHeaderPolicy` 在所有路由转发前移除 `X-API-Key` 和客户端身份头；认证成功后仅用可信 `ApiKeyIdentity` 重建 `X-Gateway-Api-Key-Id`、`X-Gateway-Owner`。公开路由不建立身份。身份字段限制字符与长度，避免将控制字符带入 HTTP 头或日志；ApiKey 的诊断字符串隐藏完整哈希，配置校验错误也不回显哈希。

### 线程与资源边界

- Netty EventLoop 只执行协议编解码、路由匹配、请求提交和响应写回，不做阻塞等待。
- 上游调用使用 JDK `HttpClient.sendAsync`；响应回调可能在客户端执行器线程运行，写回时切回连接的 EventLoop。过滤器链不调用 `join` / `get`，没有新增业务线程池或在 EventLoop 阻塞等待。
- 限流使用 Lettuce 异步命令，`RateLimitFilter` 返回 Future，Netty EventLoop 不等待 Redis。`max-in-flight` 限制同时执行的检查数，达到上限立即按失败模式处理，不无界排队；成功、失败、超时、取消都只释放一次许可。
- Redis 客户端只在启动配置启用时创建，随应用生命周期启动和关闭。关闭阶段先停止接收新的限流检查，再取消尚未完成的检查并关闭连接；Netty 停止后不会再创建客户端。
- 客户端断开时取消处理 Future；链执行状态显式取消过滤器阶段与下一步，最终传播至上游 exchange。不能依赖 `thenApply` 等派生 Future 自动向源 Future 传播取消。
- 同一客户端连接上的响应按请求顺序返回。处理中的请求最多 1 个，额外请求最多排队 8 个，队列满时关闭连接；排队期间暂停 `autoRead`，处理完成后恢复。
- 入站 `FullHttpRequest` 由 `SimpleChannelInboundHandler` 自动释放，包括格式非法、路由不存在等提前返回路径。普通响应体由处理器复制为字节数组，出站响应使用 Netty 管理的 `Unpooled.wrappedBuffer`；没有手动 `retain`。
- 停止时先关闭监听 Channel 和全部子连接，再在有限时间内关闭 EventLoopGroup。

### 错误映射

网关自身错误统一返回 JSON（`code`、`message`、`traceId`），并设置 `X-Trace-Id`：

| 场景 | 状态码 | code |
|---|---:|---|
| 请求格式非法 | 400 | `BAD_REQUEST` |
| Key 缺失、无效、禁用或过期 | 401 | `UNAUTHORIZED`，带 `WWW-Authenticate` |
| 身份有效但无路由权限 | 403 | `FORBIDDEN` |
| 路由不存在 | 404 | `ROUTE_NOT_FOUND` |
| 方法不允许 | 405 | `METHOD_NOT_ALLOWED`，带 `Allow` 头 |
| 请求体超过上限 | 413 | `PAYLOAD_TOO_LARGE` |
| 令牌桶剩余令牌不足 | 429 | `RATE_LIMITED`，带 `Retry-After` 与限流头 |
| 内部处理失败或重复执行下一步 | 500 | `INTERNAL_ERROR` |
| 下游连接超时、连接失败或响应异常 | 502 | `BAD_GATEWAY` |
| 服务目标首次尝试前没有可选实例、实例列表为空或全部摘除 | 503 | `SERVICE_UNAVAILABLE`，不记熔断失败 |
| 熔断打开或半开许可已满 | 503 | `CIRCUIT_OPEN`，带 `Retry-After` |
| Redis 故障且失败模式为 `FAIL_CLOSED` | 503 | `RATE_LIMIT_UNAVAILABLE` |
| 下游响应超时 | 504 | `GATEWAY_TIMEOUT` |

下游正常返回的 4xx、5xx 状态码和响应体原样透传。错误响应不包含堆栈、内部地址或敏感信息。

## 统一语言

| 术语 | 领域定义 |
|---|---|
| Route | 路由：描述哪些请求匹配该路由，以及匹配后对应的上游目标和治理策略。 |
| Policy | 治理策略：描述请求处理时应执行的访问控制或流量治理规则，可被路由引用。 |
| ApiKey | API 访问凭证：用于识别调用方并确定其访问权限的凭证。 |
| Quota | 配额：针对特定调用方或资源，在指定统计范围内允许消耗的额度。 |
| ConfigVersion | 配置版本：标识一份可发布配置快照，用于区分发布内容和确定回滚目标。 |
| UpstreamInstance | 上游实例：能够处理网关转发请求的一个下游服务运行实例。 |

新增领域概念先在本文定义，再进入代码。以上定义不预设具体字段、存储结构或业务算法。

鉴权与限流契约：Route 的鉴权策略为 `NONE`（公开）或 `API_KEY`（凭据认证），必须显式声明。ApiKey 保存稳定 keyId、owner、SHA-256 哈希、状态、可选到期时间及允许的 Route ID；`ApiKeyIdentity` 是凭据验证成功后的可信身份，仅包含 keyId 与 owner，不包含明文或哈希。请求上下文仅在单次请求中保存路由匹配结果、可信身份、限流结果、错误类别和计时信息，不作为跨请求状态存储。

RateLimitPolicy 属于 Route 的可选策略，由桶容量、周期补充令牌数、补充周期和维度组成；维度为 `ROUTE`、`API_KEY`、`OWNER` 或 `CLIENT_IP`。RateLimitDecision 是一次检查的已验证结果，至少包含是否放行、剩余令牌、重试等待毫秒数和桶恢复满额时间。Redis Key、Lua 脚本、Lettuce 类型和失败模式实现不属于领域模型。

ResiliencePolicy 是 Route 的可选容错策略，由单次尝试 timeout、RetryPolicy 与 CircuitBreakerPolicy 的至少一项组成。一次逻辑请求是一次通过路由、鉴权和限流后进入终端的调用，可以包含多次上游尝试；尝试是实际发起的一次 HTTP exchange。熔断器按 Route 对逻辑请求的最终可用性结果计数；实例被动健康按具体 UpstreamInstance 的每次尝试结果决定摘除与恢复。半开探测是熔断器限制放行的逻辑请求，恢复探测是摘除到期实例承接的一次真实尝试，两种许可各自管理。策略契约不包含 JDK HttpClient、Netty、Nacos 或 Redis 类型。

## 配置候选与运行时快照

配置候选（`GatewayConfigCandidate`）是一份完整的 Route 与 ApiKey 配置契约，属于 `gateway-model`，不携带运行时版本，也不包含 Spring、Netty 或 Nacos 类型。候选和领域模型防御性复制集合；提交者随后修改原始列表，不会改变候选或已经发布的配置。

运行时快照（`GatewayConfigSnapshot`）属于 `gateway-core`，将版本号、加载时间、编译后的 RouteTable、ApiKeyAuthenticator 及路由和 Key 数量组合为不可变对象。`GatewayConfigCompiler` 负责整份候选的冲突和引用校验，再排序路由、解析 Key 哈希；这些工作只在装配与更新时执行。单条 Route、ApiKey 的规则由领域模型负责，文本字段解析由来源适配器负责。

`GatewayConfigStore` 只提供进程内的完整配置更新入口。初始配置由 `GatewayProperties` 从现有 YAML 绑定后转换一次，经编译生成版本 1；初始配置非法则启动失败。更新先在独立的编译锁内从上一编译版本预留下一个版本号并编译，非法候选不消耗版本号，此时请求仍可读取旧快照；发布阶段再由发布票据保证已预留版本按序提交。提交顺序固定为 `onReconcile -> current.set(next) -> onPublish -> 更新日志/更新监听器`。熔断注册表使用 `onReconcile`，新请求只有在协调完成后才能取得新快照，避免新配置先于对应熔断状态被使用。服务订阅和普通观察者使用 `onPublish`，每个监听器按版本递增至多接收一次；初始快照在注册时同步送达，但同样在存储锁之外。监听器异常只记录安全日志，不撤销已经提交的发布，也不影响其他监听器。慢监听器可能延后下一次发布，但从不阻塞 `current()` 读取旧快照或已提交新快照。保留已验证的旧配置能避免配置输入错误中断现有服务。

路由与 API Key 必须同属一份快照：路由声明鉴权策略，Key 权限引用 Route ID。分别替换会产生未经校验的新旧组合，可能改变访问边界。一次原子替换使请求只会读取到完整的一份配置。

请求进入 `GatewayRequestProcessor` 时只读取一次快照，将引用固定在 `RequestContext` 中；路由和鉴权过滤器从该引用取得组件，终端调用继续使用该快照匹配出的路由与可信身份。若各过滤器分别读取最新配置，一次更新就可能使同一请求按旧路由匹配、按新权限鉴权。固定快照后，在途请求继续使用旧版本，后续进入处理器的请求使用新版本；连接上排队、尚未进入处理器的请求以进入处理器时为准。快照固定不冻结时间，Key 到期仍按实际鉴权时刻检查。

Netty 产生的 400、413 拒绝请求也在进入处理器时固定快照。访问日志使用上下文记录 `configVersion`，包括失败和取消路径；客户端错误响应不暴露版本。更新日志只记录版本、数量和安全原因，不输出配置内容、Key 明文或完整哈希。

本阶段热更新路由（含限流与容错策略）与 API Key。在途请求固定快照中的 timeout 与 retry；按路由共享的熔断状态独立保留，准入、结果记录和状态转换使用当前已发布策略。监听端口、请求体上限、全局连接与响应超时、实例健康参数以及 Redis 连接参数和 `failure-mode` 仍在启动时校验，需要重启才能修改。暂不暴露 HTTP 更新接口：当前没有管理端鉴权，直接开放会允许未授权修改路由与凭据。Nacos 适配器解析外部 JSON 后调用同一存储入口；历史版本、持久化、审计与回滚由独立配置中心负责。

## 配置来源与服务发现边界

Route 的上游目标区分静态 HTTP(S) 目标和服务目标（`lb://服务名/基础路径`）；服务目标只描述服务名与可选基础路径，不携带 Nacos 类型。实例目录保存 UpstreamInstance 的不可变列表，服务发现适配器负责把注册中心事件转换为列表。当前实例类型只被流量治理上下文消费，因此保留在 `gateway-core.registry`。

可选中实例的稳定标识必须为 1～256 个字母、数字、点、下划线、连字符、冒号、`#` 或 `@`，否则只过滤该实例，不让整个服务目录失效；冒号用于兼容无 SDK 实例 ID 时生成的 `service:cluster:ip:port` 回退标识（含 IPv6），`#` 与 `@` 用于兼容 Nacos 3.3.0 临时实例默认生成的 `ip#port#cluster#group@@service` 标识。标识不改写、不截断，过滤日志只记录拒绝数量，因此访问日志的 `upstreamInstance` 字段保持 `key=value` 可稳定解析。

配置来源修订标识（source revision）描述实际输入内容，与进程内 ConfigVersion 分开：来源、修订和编译结果在同一份快照中发布。Nacos 通知由有界单线程更新器串行处理，允许用最后通知替换未处理的中间内容。最近处理摘要用于抑制重复非法输入，当前生效摘要用于避免重复发布；A→非法B→A 保持版本，A→合法C→A 可以重新发布。去重发生在串行处理阶段，不能丢弃用于替换待处理B的最新A。

服务订阅协调根据成功发布快照中的服务集合异步执行。每次订阅尝试有独立代次，同代次实例事件有递增序号，用于拒绝取消后迟到的事件和较旧的首次获取结果。订阅恢复使用资源与间隔有界、总次数不限的指数退避和抖动；它与上游请求重试分开。平滑加权轮询按服务隔离状态，只在选择时使用服务级短临界区，存活实例保留平滑状态，新实例从零加入。

不使用 Spring Cloud Alibaba：它会引入第二套自动装配、配置刷新语义和版本耦合，而这里需要证明“首次远程读取与监听基线”“双摘要去重”“订阅代次隔离”和“退避单飞”的确定行为。直接使用固定版本 Nacos SDK，并用窄客户端接口隔开 SDK API，领域逻辑仍可脱离 Nacos 测试；这也符合上下文之间只通过配置契约与公开接口通信的规则。

Nacos 通知回调只做有界入队：回调线程属于 SDK，不能在其中解析、编译、发布配置或执行服务发现网络调用。更新器以单线程按到达顺序处理，单槽只保留最新待处理内容；这样既有明确的资源上界，也能让替换 A 后尚未处理的 B 不再产生过期发布。若在回调入口直接按“与生效内容相同”去重，会误丢用于覆盖 B 的最新 A，因此去重必须发生在串行处理阶段。

相同内容不新增版本：Nacos 会因重连、周期校验或重复发布再次投递相同内容，版本应表示配置内容的变化，而不是通知次数。因此维护“最近处理摘要”抑制重复非法输入，维护“当前生效摘要”抑制重复发布；A→非法 B→A 不增版，A→合法 C→A 增版。静态模式的进程内入口保留既有语义，同一候选提交仍递增版本，去重只属于外部来源更新器。

无实例返回 503、调用失败映射保持 502/504：没有可选实例表示网关在本地无法形成转发目标，请求尚未发出，属于服务整体不可用；连接失败或超时描述的是实际尝试结果。有限重试在这一映射上受方法、失败类别和总预算约束，未配置时仍只调用一次；后续没有未尝试实例时保留最后一次失败，不能伪装成首次无实例的 503。目录列表继续由注册中心事件与成功拉取更新，被动健康另决定列表中的实例是否参与选择，不发主动探活。

断连与陈旧目录是明确边界：Nacos 不可达时保留最后一次成功配置和实例列表，静态目标继续可用；断连期间停止的实例可能仍被选中，表现为 502/504，而不是 503。不能因为拉取失败就清空目录，否则会在注册中心短暂不可用时丢失仍健康的实例。订阅恢复采用每服务单飞、指数退避、最大间隔和抖动，单服务同时最多一个待执行重试，避免注册中心故障引发任务堆积与同时重连风暴；连接恢复只代表可以重试，不代表配置或实例数据已经同步。

发现通道恢复以注册中心推送事件为主路径。连接从断开恢复时，已有订阅进入待确认状态并发起一次实例拉取；若重连竞态期间拉取到空表而本地目录非空，不立即清空目录，前两次空结果仅延迟确认，第三次仍为空才发布空目录并继续保持待确认；非空结果或权威事件确认后清除待确认状态。连接已恢复但发现通道仍失败或待确认时视为降级：复用现有 `argusgate-discovery-control` 单线程调度器，在 `argusgate.nacos.discovery.reconcile-interval`（默认 15 秒，沿用 `discovery.jitter` 的 ±20% 抖动）到期后执行单飞兜底对账，单次拉取受 Nacos 客户端 3 秒超时约束，目录恢复确认后停止对账并取消待执行任务；断连或关闭使迟到对账任务失效。该对账只为兜底重连事件丢失，不替代事件路径，也不引入新线程或高频轮询。

## Redis 令牌桶边界

Route 新增可选的 `RateLimitPolicy(capacity, refillTokens, refillPeriod, dimension)`；缺失表示不限流，出现时四个字段都必须显式提供。策略与维度枚举属于 `gateway-model`，不依赖 Lettuce、Netty 或 Spring。`API_KEY`、`OWNER` 维度在 Route 构造时要求 `auth-policy: API_KEY`，公开路由不能等到请求时才发现没有可信身份。

`GatewayConfigCapabilities(serviceDiscovery, rateLimit, dubbo)` 表达配置编译所需能力，启动、静态更新、Nacos 启动和 Nacos 热更新共用同一个编译器。Redis 关闭时任何带 `rate-limit` 的候选都被拒绝，初始配置启动失败，进程内或 Nacos 更新保留旧快照且不消耗版本号。这样不会静默忽略策略，也不会把配置错误长期留到请求时返回 503。

限流检查在鉴权之后、实例选择之前执行。`RateLimitFilter` 只依赖 `RateLimitChecker` 和请求上下文，不拼 Redis Key、不执行 Lua；`RateLimitDimensionResolver` 从可信身份或连接远端地址取得维度值，`RateLimitBucketKey` 负责无歧义摘要。Redis 适配、Lua 加载、在途并发和连接生命周期都在 `ratelimit/redis`，可以用假实现替换，因此过滤器和故障语义不依赖真实 Redis。

令牌桶以 Redis 服务端时间计算连续补充量：新桶为满桶，每请求最多扣 1 个令牌，令牌不足不扣减；容量是突发上界，长期速率是 `refill-tokens / refill-period`。选择令牌桶而不是固定窗口，是因为固定窗口在窗口边界会允许接近两倍突发，且无法平滑表达补充速率；令牌桶用容量单独表达突发、用补充速率表达长期平均，和每请求固定成本 1 的限流语义一致。当前不实现滑动窗口、漏桶、排队或本地兜底。

补令牌、判断、扣减、策略变更检测和 TTL 刷新必须在同一份版本化 Lua 脚本中完成。Java 侧先 `GET` 再 `SET` 会让多个网关实例交错读取同一令牌，导致超发；拆成多次往返也会扩大竞态窗口。Lua 在 Redis 单线程执行，天然把整个读改写序列原子化。脚本保存分数令牌、上次更新时间、容量、补充速率和周期；策略变化时以当前服务端时间为新起点，避免把新速率追溯应用到变更前的 elapsed 时间，并先按新容量截断令牌。TTL 至少覆盖从空桶补满的时间并留余量，每次成功执行刷新。

使用 Redis 服务端时间，是因为多个网关实例的本地时钟可能不同步；用本地时间计算 elapsed 会让不同实例对同一桶得出不同的补充量。Java 只校验脚本返回的四元组类型、范围和一致性，非法返回按 Redis 故障处理，不把原始返回值或堆栈暴露给客户端。优先 `EVALSHA`，收到 `NOSCRIPT` 时加载脚本并只重试一次；命令超时后结果可能未知，脚本可能已经扣减，所以不自动重试同一请求，也不承诺退款。

Redis Key 对路由 ID、维度类型和维度值做长度前缀编码后计算 SHA-256，形如 `argusgate:ratelimit:v1:<digest>`。原始 `keyId`、`owner` 和 IP 不进入 Key 或日志；长度前缀避免字段拼接歧义；维度类型进入摘要，使相同字符串在 `API_KEY` 和 `OWNER` 下形成不同桶。Key 不包含配置版本，策略热更新或发布新版本不会通过换 Key 重置已有桶。

`OWNER` 与 `API_KEY` 分开，是因为两者保护的对象不同：`API_KEY` 按单把 Key 计数，适合 Key 级配额和问题定位；`OWNER` 按调用方聚合，同一 owner 轮换或新增 Key 不能绕过限流。两者都只使用鉴权成功后的可信身份，未认证请求不消耗令牌。

普通 HTTP 的 `CLIENT_IP` 以 TCP 对端为信任起点。`argusgate.server.trusted-proxies` 为启动时读取的地址或 CIDR 列表，默认空。例如 `["192.0.2.10", "2001:db8::/64"]`。只有可信对端才从右向左解析 X-Forwarded-For，取首个非可信地址。链内无候选时采用单个有效的 X-Real-IP，畸形链退回对端。限流和上游 X-Forwarded-For、X-Real-IP 共用解析结果。边缘反代应覆盖外部地址头。LLM 入口使用原连接地址。

`FAIL_OPEN` 优先保证可用性：Redis 故障、超时、非法返回或并发已满时放行，但不能保证故障期间的限流强度；`FAIL_CLOSED` 优先保护下游：同类故障返回 503，代价是 Redis 故障被放大为限流路由不可用。两种模式都把结果记为 `degraded`；`rejected` 只表示令牌不足的 429。未限流路由不受 Redis 故障影响，恢复后自动恢复判断，不需要重启。故障期间不实现 Redis 熔断器、本地令牌桶兜底、排队或自动重试。

限流检查全程异步，Netty EventLoop 不等待 Redis。`max-in-flight` 给同时在途的检查设硬上界，达到上限立即按失败模式处理；许可在成功、失败、超时和取消路径都只释放一次。客户端取消会取消尚未完成的限流 Future；如果脚本已经执行，取消不退款。应用关闭时先停止接收新检查，再取消有界在途检查并关闭 Lettuce 客户端，关闭后到达的请求不会重新创建连接。

访问日志记录 `rateLimitOutcome`、`rateLimitDimension` 和向下取整的 `rateLimitRemaining`，不记录原始维度值、Redis Key 或脚本参数。连接状态日志只在 UP/DOWN 变化时输出，并带最后一次成功检查时间，避免每个请求刷相同错误。自动化测试固定使用假 `RedisScriptExecutor` 和测试参考模型验证参数、返回解析、`NOSCRIPT`、并发、超时、取消和故障语义；真实 Lua 语义以本地 Redis 手动演练记录为证据，不引入 Lua 解释器、Testcontainers 或嵌入式 Redis。

## 终端容错与并发边界

### 编排与时间预算

`ResilientUpstreamExecutor` 是终端容错编排边界，组合熔断准入、目标解析、单次 HTTP 调用、尝试级健康反馈、延迟重试和最终逻辑结果。`GatewayRequestProcessor` 仍只负责请求边界，`HttpUpstreamInvoker` 只构造并发送一次请求、处理头与完整响应超时。`RetryDecision`、`BackoffCalculator`、`SlidingWindow` 和 `CircuitBreaker` 不依赖 Netty、Nacos、Redis 或 JDK HTTP 类型；`UpstreamFailureClassifier` 在适配层把客户端异常转为规则可识别的故障类别。

连接超时沿用全局配置并映射为 502；路由 timeout 约束从发起尝试到聚合响应体或 SSE 首块接收，响应超时映射为 504。终端开始时以单调时钟固定总预算 `timeout × max-attempts + Σ min(initial-backoff × 2^(i-1), max-backoff)`，每次尝试使用 timeout 与剩余时间的较小值。实际退避在 `[base/2, base]` 中等抖动，base 为 0 则不等待；退避也消耗总预算。剩余时间不足以退避并开始新尝试时保留最后一次失败，超时取消对应 exchange，迟到响应不能覆盖已经完成的结果。

重试资格同时要求安全方法和可重试失败：只允许 `GET`、`HEAD`、`OPTIONS`；只处理连接失败/连接超时、响应超时、上游 502/503/504。其他方法即使带 `Idempotency-Key` 也不重试；其他状态码（包括 500）、内部错误、无实例、熔断拒绝、路由/鉴权/限流失败和取消也不重试。每次重建请求，沿用同一请求体、可信身份和 traceId，原始 Key 仍被移除。鉴权与限流在终端前执行一次，因此重试不重复扣令牌。

静态目标继续访问同一地址；服务目标每次选择都排除本次已尝试实例和仍被摘除实例，并维持正常健康候选的平滑加权轮询。没有新候选时返回最后一次响应或错误；客户端只看到最终结果，不拼接中间失败体。

### 路由熔断状态机

| 当前状态 | 准入与结果 | 下一状态 |
|---|---|---|
| `closed` | 最近计数窗口达到 minimum-calls 且失败率达到阈值 | `open`，固定下一次可探测时间 |
| `open` | 等待未到期，拒绝且不记录、不延长等待 | 保持 `open` |
| `open` | 等待到期后的下一次请求到达 | `half_open`，请求触发转换 |
| `half_open` | 许可数内接受逻辑请求，任一探测最终失败 | 立即 `open` 并重新计时 |
| `half_open` | 成功探测达到许可数 | `closed` 并清空滑动窗口 |

熔断按 `routeId` 隔离，同一路由的所有静态/服务目标尝试共用状态。逻辑最终状态 `<500` 为成功，最终 5xx 或连接/响应失败为失败；取消、无实例、熔断拒绝、路由/鉴权/限流与内部配置错误不记录。滑动窗口淘汰时扣减旧计数，不保存请求体、身份或 URL。打开和半开超额都返回 503 `CIRCUIT_OPEN`，不选实例、不调用上游；打开的 `Retry-After` 为剩余秒数向上取整、最小 1，半开超额固定为 1，不承诺一秒后一定有许可。

状态机在短同步临界区内完成准入、窗口计数、状态转换和半开许可分配，不在锁内做 I/O 或延迟等待。注册表全局锁只保护生命周期协调与弱快照关联查找；取得路由熔断器后即释放全局锁，再执行该路由准入和状态日志，避免单路由日志拖住其他路由的准入。准入票据绑定状态机实例与代次，每次状态转换递增代次，旧状态的在途结果不能修改新状态；取消与不记录结果释放当前代次的半开许可。普通策略发布保留状态，更新当前策略并在窗口缩小时保留最近样本；删除或禁用会退休并移除状态，迟到票据不能重新创建它，也不能影响后来同名路由的新状态。

`CircuitBreakerRegistry` 还以弱引用键将每份已发布快照绑定到当时的路由熔断器生命周期；请求按固定快照准入，同一生命周期内仍使用熔断器当前策略。旧快照即使在禁用、重新启用之后才走到终端，也只关联已经退休的旧熔断器，不能接入同名路由新建的熔断器。重复协调不会重绑旧快照；绑定值不反向持有快照，请求结束且快照不再被引用后可被回收。未受熔断准入的在途请求不向新启用的状态机补记结果。

### 实例被动健康与生命周期

目录先过滤 Nacos 不健康、禁用或非法实例，再按服务名、实例 ID、scheme、host、port、版本状态与服务版本维护本地健康状态。每次尝试的连接失败、响应超时和任意 5xx 递增连续失败；`<500` 清零。达到启动阈值后摘除，到期后恢复探测优先于普通轮询；多个实例到期时先探测最早到期者，每个逻辑请求最多承担一个恢复探测。每个实例同时最多一个真实请求探测，探测不推进正常轮询状态；其他请求选择其余健康实例，没有候选时返回 503 `SERVICE_UNAVAILABLE`。

探测成功清零连续失败和退避，失败后摘除时长翻倍并封顶；客户端取消释放探测许可且不记失败。服务级临界区协调列表替换、选择与探测领取，实例状态在短临界区内更新，健康事件日志在退出 `ConcurrentHashMap.computeIfPresent` 后记录，不拖住同服务或无关服务的目录操作。删除实例、服务或变更具体端点时退休旧状态，迟到结果不得复活它；状态表随当前目录清理，不积累历史端点。熔断是逻辑请求口径，而这一层保留每次实际尝试的故障证据，即使重试最终恢复成功，坏实例仍可被摘除。

延迟调度使用有界执行器与待执行许可，不在 EventLoop 中 sleep；时钟、随机源与调度器可注入，测试可确定推进时序。处理器返回的 Future 与终端使用同一个 `RequestContext` 监视器协调状态判定、所有权转移、尝试派发与尝试级健康反馈；取消或最终完成在锁内通过 `SettlementState`（`ACTIVE` / `SETTLED` / `CANCELLED`）取得唯一结算权，随后在锁外执行熔断记账/许可释放、在途操作取消、`CompletableFuture` 结果传播、过滤器链收尾与访问日志。取消先取得结算权时，标记取消并在锁外终止在途调用与未执行退避，不提交后续失败统计；最终完成先取得结算权时，并发取消在锁内看到已结算并立即返回 `false`，不回溯改写结果。关闭时拒绝新重试、取消待执行退避并关闭执行器，关闭后不重建。访问日志补充 `upstreamAttempts`、`circuitState` 和 `circuitOutcome`，最后实例只记录最后一次真实尝试；熔断转换与实例摘除/恢复只记状态变化，字段和枚举见 [配置参考](config-reference.md)。

### 锁与回调边界

| 组件 | 锁范围与保护的不变量 | 锁内禁止事项与慢回调边界 |
|---|---|---|
| `GatewayConfigStore` | `current()` 无锁读取 `AtomicReference`；编译锁保护版本预留与编译，发布锁/条件票据保护提交顺序，保证预留版本单调提交及 `reconcile -> current.set(next) -> publish` 顺序 | 初始快照回调在注册时于存储锁外送达；发布监听器按版本递增调用且不持有存储锁；慢协调、慢监听器和发布日志均不阻塞 `current()` 读取旧快照或已提交新快照 |
| `CircuitBreakerRegistry` | 全局锁仅保护 observer 安装、生命周期协调与弱快照映射查找；单个 `CircuitBreaker` 锁保护计数窗口与状态转换 | observer 是单槽：安装后旧句柄失效；状态视图携带路由生命周期与状态代次，过期事件不能覆盖新状态；`reconcile` 先在锁外构建目标策略映射，锁内完成状态更新与快照绑定，日志与 observer 通知在锁外执行；`admit`/`record` 取得实例并释放全局锁后再执行准入与通知 |
| `ServiceDirectory` | 生命周期锁保护 observer 安装与服务 Entry 的创建/删除；`ConcurrentHashMap.compute*` 与服务级 `Entry` 锁保护实例列表替换、SWRR 与被动健康状态 | observer 是单槽：安装时返回当前服务生命周期快照，旧句柄不能移除新 observer；替换/删除通知在生命周期锁外执行；健康事件日志在退出 `computeIfPresent` 后输出，慢回调不阻塞同服务或无关服务的替换与选择 |
| `RequestContext` / `GatewayRequestProcessor` / `ResilientUpstreamExecutor` | `RequestContext` 监视器保护单次请求的 `SettlementState` 所有权转移、尝试派发（`invoker.invoke`）与尝试级健康更新，防止取消滑入派发窗口或与完成重复结算 | 熔断 `admit`/`record`/`release`、在途 Future 取消、监听注册、`output.complete`/`cancel`、过滤器链与 `AccessLogFilter` 均在锁外执行 |

### 路由 YAML 定向严格校验

`GatewayYamlPropertySourceLoader` 仅负责接管 YAML 加载阶段并对 SnakeYAML 解析异常做错误脱敏（只报告安全资源标识与行列号，不泄露源文本、凭据或原始 cause，且不把无关配置段的语法错误误归因到 `argusgate.routes`）。

路由字段的语义与结构严格校验则由单权威入口 `GatewayConfiguration.gatewayRouteConfigValidator()`（静态 `BeanFactoryPostProcessor`）统一触发：它在 `ConfigData`、`@SpringBootTest` / `ApplicationContextInitializer` / `ApplicationContextRunner` 覆写全部生效之后、且在 `ConfigurationPropertiesBindingPostProcessor` 绑定 `GatewayProperties` 之前执行，既消除了 `EnvironmentPostProcessor` 与 `gatewayConfigStore` 的重复校验与双次解析，也能阻止 Spring `Binder` 在类型转换失败时回显敏感值。

之所以仍保留面向 `argusgate.routes` 的 SnakeYAML AST 校验、而不完全依赖 Spring Boot 默认 relaxed binding，是因为 Spring 的属性平铺与宽松绑定会抹平空对象（如 `resilience: {}`）、重复键、原生标量类型标签（如 `'3'` 与 `3`），并静默接受拼写别名（如 `maxAttempts`、`max_attempts`）或未知字段。校验器拆分为四个单一职责协作类，同时保持其余配置段继续使用 Spring 默认宽松绑定：

- `GatewayRouteYamlValidator`：薄入口，按 Spring 列表覆盖优先级定位最高优先级的 `argusgate.routes` `PropertySource`，执行平铺属性名与空对象检查，并通过 `OriginLookup` 找到来源 YAML 资源。
- `RouteYamlSchema`：集中定义规范路由字段白名单、对象路径、平铺属性语法解析与脱敏异常构造。
- `RouteYamlTree`：基于 SnakeYAML AST 仅提取生效文档行范围内的路由节点，通过 `MappingScope`（`ROOT` / `ARGUSGATE` / `STRICT`）实现定向严格边界、YAML `<<` 合并/环检测/重复键校验，以及保留标量标签的平铺路由还原。
- `RouteYamlNodeValidator`：校验路由列表、嵌套对象、必填策略字段和原生标量类型，整数与时长占位符复用 Spring `ApplicationConversionService` 与 `DurationStyle`。

### 七个设计取舍

1. **为什么只重试 GET、HEAD、OPTIONS？** 网关只能看到 HTTP 方法、字节和头，不能验证下游是否把 PUT、DELETE 或带 Idempotency-Key 的 POST 实现为业务幂等。重新发送同样的请求体只证明内存里保留了字节，不能证明第一次调用没有扣款、创建记录或发送消息。因此只采用明确的安全方法白名单，不用请求体可重放替代业务判断。
2. **为什么熔断按逻辑请求计数？** 调用方关心一次调用最终能否成功。若一次调用重试三次就贡献三个样本，同一路由只改 max-attempts 就会改变熔断统计权重；成功恢复的请求也会被前两次失败夸大。一次逻辑请求只结算最终结果，实例健康另保留每次失败，分别保护路由与实例。
3. **为什么 4xx 记为熔断成功？** 4xx 表明下游仍能接收请求并返回确定响应，通常需要调用方修正参数或权限。当前熔断衡量下游可用性，不衡量业务成功率；把 404、409 等算成不可用会让正常响应的服务被错误阻断。5xx 则计为可用性失败，即使其中的 500 不允许重试。
4. **为什么半开需要许可与代次？** 打开等待结束后若全部流量同时探测，刚恢复的服务可能再次被打垮。许可给探测流量设上限；代次让“旧探测迟到成功”和“新状态已经重新打开”有确定先后，旧结果不能意外关闭新状态。取消归还许可，使客户端离开不会耗尽恢复机会。
5. **为什么采用被动摘除？** 当前目标是验证真实调用链路，不额外定义健康检查 URL、协议和探活调度。被动方式不产生额外请求，观察的是实际业务路径；代价是需要真实流量才能发现失败与恢复，低流量恢复较慢。到期探测优先选取缓解低权重实例难以重新进入流量的问题，但不等于主动探活。
6. **为什么重试、熔断和摘除不能互相替代？** 重试在单次逻辑调用中恢复瞬时故障，消耗有限时间和额外上游调用；熔断根据整条路由的最终可用性暂时阻断流量；摘除只隔离服务中的坏端点，让好端点继续承接。只重试可能持续放大故障负载，只熔断可能连好实例一起阻断，只摘除无法约束静态目标故障，也不能为单次请求恢复结果。首次无实例不记熔断失败，因为这时没有真实调用证据，实例恢复不应再被无实例样本拖延。
7. **总时限为什么能约束尾延迟？** 限制尝试次数仍可能把每次超时和退避逐项累加，必须在终端一开始固定整体截止预算，并在每次调度与调用前按单调时间扣减。`2s × 3 + 50ms + 100ms = 6.15s` 是示例的明确上界；等抖动不超过基础退避，单次实际时限再由剩余预算收紧，调度延迟也不能换来额外完整超时。路由、鉴权和限流耗时单独存在，不被误称为这个终端预算的一部分。

当前不实现主动探活、跨网关共享熔断、慢调用熔断、隔离舱、熔断查询/管理 API、非安全方法自动重试或配置回滚。

## 管理面、观测与生命周期边界

### 管理面与业务面分离

Netty 仍是唯一业务入口；Spring Boot 的内嵌 Tomcat 只承载管理面。`server.port=-1` 关闭主 Web 服务器，`management.server.port`（默认 `18081`）与 `management.server.address`（默认 `127.0.0.1`）创建独立管理上下文。只暴露 `health`、`prometheus`、`configsnapshot` 三个只读端点；业务 Netty 端口不注册 Actuator 路由，管理面也不加载业务路由。管理面没有账号体系，安全边界是本机或受控内网，端口分离不是鉴权方案。

`ConfigSnapshotEndpoint` 只读取一次当前 `GatewayConfigSnapshot`，返回进程内版本、来源、12 位来源修订、带时区加载时间、路由/Key 数量和安全路由摘要。静态目标不返回 URL，所有目标不返回 Key、哈希、owner 或凭据。它不是配置管理入口，配置发布仍属于后续配置中心上下文。

### 指标埋点边界

Micrometer 类型不进入路由、鉴权、限流、熔断状态机等领域规则。`GatewayMetrics` 只保留热路径的四组记录方法：逻辑请求、上游尝试、重试与限流判断；状态 gauge 与状态事件 counter 不再经过该接口。`MicrometerGatewayMetrics` 是唯一门面，把热路径记录、状态指标协调（`StateMetrics`）和四类状态适配器（`CircuitMetrics`、`ServiceMetrics`、`ConfigMetrics`、`DependencyMetrics`）分开；记录方法自行隔离异常，指标系统故障不会改变响应或状态转换。`GatewayMetrics` 不声明关闭方法，`NOOP` 也不承担关闭职责；管理装配以独立的生命周期类型持有可选 Micrometer 适配器，有注册表时关闭门面并注销 observer，无注册表时关闭为空操作，重复关闭安全。门面构造中途失败会回滚已经安装的观测者。

`CircuitBreakerRegistry.Observer`、`ServiceDirectory.Observer`、`GatewayConfigStore.UpdateListener` 和 `DependencyStateRegistry.onEvent` 提供单向观测：领域组件只通知自定义事件，不依赖 MeterRegistry。注册表用 observer 输出状态 gauge、转换/拒绝 counter、实例数量和实例健康事件；配置存储用 update listener 记录成功/失败更新，JSON 解析在进入存储前失败时由更新器显式报告；依赖注册表只在状态转换时发事件，并由适配器维护禁用依赖的 gauge。

逻辑请求指标在 `GatewayRequestProcessor` 的单一请求边界记录一次：最终状态码 `< 400` 为 `success`，`>= 400` 为 `failure`，取消为 `outcome="cancelled"`、`status="-"`。`ResilientUpstreamExecutor` 在每次真实调用后记录尝试结果与耗时，在真正重新发起尝试时记录重试原因；重试不会重复记录逻辑请求。取消的尝试在 `RequestContext` 监视器内取得唯一所有权后，于锁外记录。`RateLimitFilter` 只记录实际执行的限流判断，未配置限流不伪造序列。

标签只来自固定枚举或安全归一化函数：未匹配路由为 `unmatched`，未知方法为 `OTHER`，路由/服务名去除不安全字符并限长。路径、traceId、Key、owner、IP、实例 ID、完整 URL 和配置修订都不进入标签。路由或服务删除时移除对应 gauge；counter 保留到进程重启。`ServiceMetrics` 为每个服务条目分别保存配置引用、目录生命周期/墓碑，并以全局配置版本水位拒绝旧快照；meter 是否存在只由 `configured || liveDirectory` 推导，meter 引用仅作注册结果缓存。配置引用但尚未同步的服务（包括墓碑后重新加入配置、尚未再次同步的服务）保留零值 available/ejected placeholder gauge；配置快照按版本对账，旧版本整份忽略，同版本重复对账幂等，服务不再被引用且目录不存活时删除 gauge，重新引用时重建。配置对账只写配置引用，不清除墓碑、不接管目录状态；目录替换/删除通知只写生命周期与墓碑，不修改配置引用。迟到、重复或被墓碑拒绝的通知仍按当前状态重新对账，因此任意顺序交错都收敛到同一 meter 状态。

### 观测者注册与初始状态一致性

所有 observer 注册返回可关闭的 `ObservationHandle`。关闭句柄只移除自己的注册，重复关闭无副作用；持有旧句柄不会移除后来安装的 observer。`CircuitBreakerRegistry` 与 `ServiceDirectory` 使用单槽 observer：新注册原子替换旧 observer 并使旧句柄失效；`GatewayConfigStore` 与 `DependencyStateRegistry` 使用多监听器，每个句柄独立注销且监听器异常互不影响。

单槽注册在所有者锁内先安装 observer，再读取当前状态快照，并随注册结果返回该快照；因此注册与并发状态变化之间不存在“先扫描、后安装”的丢失窗口。适配器先应用快照再处理通知，或把迟到通知与快照按代次比较：

- 熔断状态事件携带路由生命周期（新建路由递增）和状态代次（每次转换递增）。适配器只在代次不旧于已应用状态时更新 gauge；路由删除后保留生命周期墓碑，旧生命周期的迟到事件既不能重建 gauge，也不能删除新生命周期的 gauge。同一路由重新创建会获得更大生命周期并替换整组 meter，而不是叠加。
- 服务事件携带服务生命周期。替换、删除与重新创建使用单调递增的生命周期；删除后保留墓碑，旧生命周期的迟到替换不能复活 gauge，旧生命周期的迟到删除也不能影响新服务。服务适配器把配置引用、目录生命周期/墓碑和全局配置版本水位分开保存，meter 存在性由 `configured || liveDirectory` 推导；配置事件只写配置引用，目录事件只写生命周期/墓碑，双方都不清除对方状态。从未同步且未被配置引用、无墓碑的条目随配置对账删除；带墓碑条目保留。placeholder 由配置引用推导，不额外保留墓碑；配置引用期间即使目录无实例或已形成墓碑，也保留零值 gauge，新生命周期建立后在同一组 meter 上接管，不重复注册。关闭与状态转换在同一临界区内线性化，关闭返回后不再创建或恢复 meter。
- `DependencyStateRegistry` 在单个 `ConcurrentHashMap.compute` 内完成状态读取、转换判定、`lastSuccess` 单调推进（取较新值）与新状态发布；只有真正发生连接形态转换时才分配事件票据。每个依赖的事件票据门保证监听器按提交顺序接收转换事件，状态发布不等待慢监听器，监听器在门与状态锁之外执行。禁用依赖忽略运行期更新，监听器异常只记录安全日志。

### 健康状态与依赖缓存

`GatewayLifecycleState` 将进程阶段固定为 `STARTING`、`RUNNING`、`STOPPING`、`STOPPED`，业务服务器负责转换，进入关闭后不可回到运行。`DependencyStateRegistry` 缓存 `nacos_config`、`nacos_discovery`、`redis` 的状态；状态由连接、订阅和启动检查的所有者更新，健康检查只读缓存，不发起网络调用。未启用依赖保持 `disabled`。

Liveness 只反映进程阶段，依赖故障不触发重启。Readiness 要求业务服务器已运行、初始配置已发布、启用的 Nacos 初始配置与订阅首次同步尝试已完成、启用的 Redis 启动检查已成功；运行期依赖降级保留 `UP`，只在组件详情标记 `degraded` 与最后成功时间。关闭时 readiness 先转非 `UP`，`GatewayLivenessHealthIndicator` 也随业务服务器停止报告 `DOWN`。

### Dubbo 泛化调用与资源所有权

`Route` 的目标新增 `UpstreamTarget.Dubbo`：配置中的服务、接口、方法、参数类型、group、version 与幂等声明组成允许调用的契约。客户端只能提供值，不能指定接口或方法；`gateway-model` 不依赖 Dubbo。已有静态 HTTP 与 `lb://` 目标保持兼容。实例的 `scheme` 扩展接受 `dubbo`，旧实例缺省仍为 HTTP，普通选择与恢复探测都先按协议过滤。

请求继续执行 `AccessLog → Route → ApiKey → RateLimit → Terminal`。终端调用 `UpstreamInvoker.prepare` 完成参数校验，然后熔断准入和实例选择；参数错误在取得熔断许可或选择实例之前返回。`ResilientUpstreamExecutor` 只编排调用计划、预算、重试和结算；适配器负责参数、协议上下文和安全故障映射。每次尝试同时携带固定单次尝试超时与本次剩余总预算：HTTP 上游超时和 Dubbo 线程池任务截止时间取两者较小值，Dubbo Reference 缓存键与 `ReferenceConfig.timeout` 只使用固定单次尝试超时，因此排队和重试导致的预算变化不会反复重建 Reference；固定超时转毫秒时向上取整、至少 1ms、超出 int 范围封顶，同一超时始终得到同一键。执行接纳与实际开始 RPC 分开，线程池拒绝及排队取消不会增加 attempts、最后实例或 retry。业务异常和部署签名错误属于下游失败，但不可重试；Dubbo 重试还要求配置显式 `idempotent=true` 及 HTTP 安全方法。

Dubbo 版本固定为 `3.3.7`，通过核心 API 程序化构造 Reference/Service，没有引入 Starter 自动配置。Java 17、Boot 3.5.16、Nacos Client 3.3.0 的依赖树已核对，统一解析 Netty 4.1.135.Final、Jackson 2.21.4、Spring 6.2.19 与 SLF4J 2.0.18。Provider 由现有 Nacos 命名服务独立注册；网关自己选择实例，再创建直连泛化 Reference。Dubbo 注册中心订阅关闭，Cluster 固定 `failfast`、`retries=0`，避免两套负载均衡、重试和实例健康。后续切换到 Dubbo 原生发现，必须先重新定义目录与容错边界。

资源按变化原因分离：

- `DubboArgumentConverter` 负责类型和结构校验、数值范围与参数副本；不加载业务类。
- `DubboCallExecutor` 拥有有界池、排队和在途任务，负责拒绝、截止时间、取消桥接与有界关闭。排队、Reference 获取、同步 `$invoke` 和有界 JSON 序列化都受外层时限控制。
- `DubboReferenceCache` 拥有条目状态、单飞创建、租约计数、退役标记、LRU 淘汰、容量上限和物理关闭线性化。调用方只能通过 `acquire(key, snapshotVersion)` 取得可关闭租约；等待者加入创建时先计入引用计数，物理关闭只在锁外执行且每个代次只发生一次。配置退役按失效配置版本设置截止：更早快照的在途请求仍可取得租约，新快照请求被拒绝；实例消失不改变配置版本，已经选出的目标对该次尝试是权威的，缓存不得再用当前目录拒绝。退役或淘汰条目在最后一个租约释放后关闭；正在关闭的旧代次与退役等待租约的条目都计入容量上限。创建失败不缓存结果，缓存关闭后不再创建 Reference。
- `DubboReferenceLifecycle` 拥有当前配置/目录有效性判断、订阅句柄及后台退役唤醒。配置变化使用现有 `onPublish`；目录变化使用专用多订阅失效通知，不占用指标 observer。发布与回调线程只唤醒 worker，不等待 Reference 创建或关闭；worker 逐条读取当前有效性并标记退役或恢复，恢复有效且尚未开始关闭的条目可重新复用。`GatewayConfigStore` 不新增 Dubbo 缓存、租约或关闭职责。

可信 Dubbo attachments 仅包含 traceId、认证成功的 apiKeyId 与 owner，每次 worker 调用在 `finally` 中清理上下文。公开路由不设置身份。网关只输出安全错误类别，不透传业务异常消息或堆栈。响应使用 1 MiB 有界序列化，超限或序列化失败返回 502 且不记下游失败；Provider 已返回后序列化超过尝试时限，同样按网关侧超时处理。

### 有界优雅关闭

`InFlightRequests` 是请求准入与关闭共用的登记表：`tryEnter()` 在关闭开始后立即返回空，处理器用 503 拒绝且不进入过滤器链、执行器或客户端；已登记请求在输出 Future 完成或取消后关闭登记。Netty 停止顺序为：

1. `lifecycle.stopping()`，readiness/liveness 变为非正常；
2. `beginShutdown()` 拒绝新逻辑请求；
3. 关闭监听 Channel，停止接受新连接；
4. 在 `shutdown-timeout` 内等待登记表归零；
5. 超时后取消所有剩余 Future，再等待最多 1 秒；
6. `DubboShutdownLifecycle` 取消剩余 Dubbo 任务、注销清理订阅并关闭 Reference 与业务池（启用时）；
7. 关闭 Nacos、Redis 运行时；
8. `GatewayShutdownLifecycle` 最后释放连接与 Netty EventLoop，随后 Bean 销毁关闭延迟调度器。

Spring 中业务服务器使用延迟 transport 释放模式；最终释放生命周期通过延迟查找取得服务器，避免 Bean 依赖关系覆盖 phase 顺序。直接构造的服务器仍支持一次 `stop()` 完成测试资源清理，启动失败路径立即释放 transport。

等待有界，订阅控制线程或迟到的上游响应都不能让进程无限挂起；关闭后不会再创建已关闭的执行器或客户端。

关闭超时取消在途请求时，客户端以连接直接关闭、无 HTTP 响应观察取消，不写 503 或 500，避免与退出竞态并让非幂等请求的“结果未知”语义保持准确；已开始写出的响应或已提交 SSE 事件同样直接关闭，不拼接或伪造完整响应。`RequestContext` 继续拥有唯一结算状态，`ResponseStream` 继续拥有唯一流终态并冻结首次取消来源（`CancellationSource`）：停机取消为 `shutdown_cancelled`，客户端主动断开或写出失败为 `client_disconnected`，其他无法归类的取消保持 `cancelled`。配额结算、上游取消和资源释放沿用唯一终态，只发生一次。

### 访问日志与部署

访问日志保持单行 `key=value`，在 `grayFallback` 后固定追加 `outcome` 字段；进入日志前把空白与控制字符归一为 `_`，避免恶意路由、traceId 或上游标识伪造字段或拆行。日志取消仍使用 `status=499`（已提交 SSE 保留 `status=200`、未提交为 `-`），指标取消使用 `status="-"`，两者通过 `outcome` 区分 `shutdown_cancelled`、`client_disconnected` 与既有 `cancelled`，不伪造 HTTP 500/499 响应。

Dockerfile 使用多阶段构建和固定 Java 运行时，最终镜像以非 root 用户运行、只含运行时 jar，并通过管理面 readiness 做健康检查。Compose 固定 Nacos、Redis、Prometheus 版本，全部宿主机端口绑定回环，密码与哈希由未提交的 `.env` 注入；服务依赖使用健康检查而非 `sleep`。自动化测试只做文件静态校验，不依赖 Docker daemon；本地 Compose 演练需单独执行并记录。

## SDK 自动注册边界

### 注册概念与职责

`EndpointDefinition` 是注解占位符已解析、尚未合并默认值与实际 HTTP 端口的不可变声明；`ServiceEndpoint` 是校验、默认值继承、元数据合并及去重后的不可变注册端点，包含服务、协议、分组、IP、实际端口、权重与元数据。二者均属于 SDK 服务注册上下文的内部注册概念，虽由注册接口使用，也不成为跨上下文共享模型，不放入 `gateway-model`。`gateway-core.registry.UpstreamInstance` 继续描述网关消费的可选实例，不与注册端点强行合并。

| SDK 能力 | 唯一职责 |
|---|---|
| `annotation` | `@ArgusGateService`、重复注解容器与协议枚举，只声明端点身份 |
| `scan.AnnotatedEndpointScanner` | 根据 Bean 类型与注解元数据扫描，支持直接、重复、元注解、父类、接口及代理目标类型，不为扫描提前实例化懒加载 Bean |
| `config` 与 `registration.EndpointCompiler` | 校验启动配置、编译有效端点、合并元数据、拒绝实例冲突，不创建客户端 |
| `registration.DefaultServiceRegistrar` | 唯一拥有注册状态、一个客户端、在途操作和清理记录，协调一次注册与唯一清理执行者 |
| `nacos` | 创建固定版本 Nacos 客户端，将端点批次转换为临时实例调用，隔离外部异常 |
| `lifecycle.SdkApplicationLifecycle` | 适配主上下文端口、Ready、启动失败与 Spring 停止事件，不承担注册并发协议 |
| `autoconfigure` | 根据 enabled 条件选择默认实现并装配依赖；用户提供注册器或客户端工厂时退让 |

SDK 默认禁用，禁用时不创建扫描器、注册器或客户端。启用后先校验配置与注解，捕获主 Web Server 的实际端口，在主上下文 `ApplicationReadyEvent` 后才创建客户端。HTTP/HTTPS 无主 Web Server、显式端口不等于实际端口、端点为空或冲突均在客户端创建前失败；仅有 Dubbo 端点时不需要 Web Server。管理子上下文端口不覆盖主端口。

demo 的 `DemoEchoServiceImpl` 只在 Dubbo 启用时作为 Bean 存在；导出适配器注入该实现，`DemoDubboLifecycle` 仅管理导出与取消导出，phase 为 `0`。它要求 SDK 已启用、HTTP/Dubbo 服务名不同、实际 Dubbo 端口为 `1..65535`；注解与导出读取同一组生效 Spring 属性，不支持随机端口回填。现有环境变量经 `application.yml` 映射到 `argusgate.sdk`、`argusgate.demo.http` 与 `argusgate.demo.dubbo`，默认本地 HTTP 启动不连接 Nacos。

### 批量注册与失败组

编译结果按服务、协议、分组与端口排序。注册器再按 `service/group` 分组，以服务、分组顺序对同一客户端调用一次 `batchRegisterInstance` 注册整组端点，组内按协议与端口排序。Nacos 的同服务临时实例批量语义要求一次提交同组的全部端口，避免逐个注册覆盖前一个端口；不同服务或分组使用独立批次。demo 的 HTTP 与 Dubbo 服务名不同，因此是共享一个客户端的两组注册。

默认 `fail-fast=true`：失败批次即使抛异常也可能已被远端接受，先对该组全部端点尽力注销，再按成功组的逆序回滚，最后关闭客户端并抛固定安全启动异常。未尝试组不清理。`fail-fast=false` 以组为单位继续：失败整组清理且不计为成功，成功组保留；全部失败或创建客户端失败时允许应用继续启动，并关闭已取得且不再使用的客户端。不增加 SDK 后台重试，应用健康不代表网关目录中已有可用实例。

正常关闭按成功组逆序清理，组内端点也逆序注销；单个注销失败不阻断剩余清理，最后关闭客户端。清理调用是尽力保证：响应丢失、注销失败或客户端关闭失败时，不能保证远端立即零残留；临时实例最终移除还依赖会话终止或心跳过期。best-effort 保留成功组时，失败组的远端残留也可能持续到会话终止。

### 并发与停止完成

状态流转为 `NEW -> REGISTERING -> REGISTERED/PARTIAL -> CLOSING -> CLOSED`，创建失败或全部注册失败也可直接进入清理。注册器锁只保护状态判定、在途操作认领和清理所有权转移，客户端创建、注册、注销与关闭都在锁外执行。重复 Ready、并发注册、重复关闭与失败回滚共享同一所有权协议，不重复创建或清理，关闭后的迟到 Ready 不复活客户端。

关闭遇到在途创建或注册时，先进入 `CLOSING` 并停止认领后续操作；已认领调用返回后，其迟到客户端或注册结果必须交给唯一清理执行者。只有在途调用结束、全部清理均已尝试后才进入 `CLOSED`，同步关闭才返回，异步停止回调才执行。`CLOSED` 表示本地清理尝试完成，不表示远端已确认移除。

SDK `SmartLifecycle` 停止 phase 为 `Integer.MAX_VALUE`，高于 Web Server 优雅关闭与 demo Dubbo 导出的 phase；先注销并关闭注册客户端，再允许其它生命周期停止。严格顺序以清理在 Spring 的停止阶段超时（`spring.lifecycle.timeout-per-shutdown-phase`）前完成为前提：若底层调用尚未返回或框架阶段超时，不能提前标记 `CLOSED` 或调用完成回调，框架也可能继续关闭其它生命周期。SDK 不增加专用超时或后台重试配置。

SDK 日志仅记录安全服务身份、协议、地址、权重与结果，不输出元数据全文、账号密码、Token、完整连接串或外部异常文本/cause/堆栈；固定启动异常也不携带 SDK 原因。demo 继续在 main 启动前禁用 Nacos 默认文件日志，并保留控制台敏感值替换。

## 配置中心发布边界

### 状态所有权

| 状态 | 所有者 | 说明 |
|---|---|---|
| 规范配置内容与摘要 | `gateway-center` 的不可变版本表 | 创建后不更新；回滚复制内容创建新版本 |
| 期望版本、期望任务与 `stateRevision` | `publication_state` 单行 | 只在管理请求的短事务中变更，以修订号做并发控制 |
| 已确认版本与远端原文 MD5 | `publication_state` 单行 | 只由工作器在服务端回读确认后更新；与确认版本同时出现或同时为空 |
| 执行位置、租约凭证与写入意图 | `publish_outbox` 单行 + `active_outbox_id` | 同一 Nacos 目标同一时刻只有一个有效租约；旧凭证不能提交结果 |
| 网关运行时快照 | `gateway-core` 的 `GatewayConfigStore` | 中心不拥有、不修改；网关只从 Nacos 读取 |

规范内容 SHA-256 用于判断语义是否相同；远端原文 MD5 是 Nacos CAS 的实际条件，二者不能互相代替。导入保存远端原文 MD5，不回写 Nacos；后续覆盖必须使用写入前重新读取并核对的原文 MD5。

### 期望、确认与应用的边界

- 发布请求成功表示“中心已接受并持久化新的期望”，HTTP 返回 `202`，不等同于 Nacos 已更新；
- 工作器在 Nacos 创建或 CAS 后必须再次服务端回读，规范摘要与目标一致才标记 `PUBLISHED`；CAS 返回值本身不是确认；
- Nacos 已确认只表示远端配置值已更新，不表示任何网关实例已加载；网关是否应用仍由它自己的 Nacos 监听与快照版本决定；
- 本地 failover、磁盘 snapshot 或缓存回退内容不能作为服务端确认。

### 并发与恢复

- 管理请求在同一短事务内锁定 `publication_state`、校验 `expectedRevision`、递增修订号、写 Outbox、审计与幂等结果；同一修订号只有一个请求成功；
- 工作器领取任务时也锁定状态行，协调执行位置与租约；领取生成新的 `lease_token`，任务状态、确认结果和执行位置更新都以任务 ID、修订号与有效凭证为条件；
- 当前期望身份同时核对 Outbox ID、状态修订号和版本 ID，并在持久化写入意图的授权事务内以锁定后的状态再次核对；同版本重发也会使旧任务失去主动写入资格。已经授权的前序写入仍可恢复并确认其自身事实，不把其成功展示为当前任务完成；
- 幂等摘要绑定操作、明确的目标存在标记及目标版本、原始请求体，按长度编码避免字段边界歧义；拒绝审计在完整独立事务外隔离失败，保留原安全业务响应，成功审计继续与业务同事务提交；
- 新期望提交时，尚无写入意图的旧任务可被取代为 `SUPERSEDED`；已有写入意图的旧任务保留执行位置，先回读判断“目标已出现 / 仍是基线 / 未知内容 / 暂时无法读取”，再推进最新期望；
- Nacos 读取失败是基础设施错误，不判定漂移；确定的外部语义漂移、非法内容或确认后删除进入 `CONFLICT`，不自动覆盖；
- 达到尝试上限仍无法确认写入结果时，任务进入 `FAILED` 并保留 `recovery_required`、写入意图与执行位置；管理接口显示阻塞原因，显式重新发布只触发有界只读恢复；
- 回滚创建新版本并走同一条发布流水线，同样受漂移保护；接管后不提供重新导入或强制覆盖接口，人工恢复已确认基线后再发布或回滚；
- 管理 API 的数据库与事务基础设施异常由 `ApiExceptionHandler` 集中映射为 503 `INFRASTRUCTURE_UNAVAILABLE` 安全响应：仅限资源不可用类 `DataAccessResourceFailureException`（含资源故障子类）、事务创建失败 `CannotCreateTransactionException`、事务超时 `TransactionTimedOutException`，以及原因或应用异常确认为上述基础设施异常的 `TransactionSystemException`；无法确认原因的 `TransactionSystemException` 保留 500 并记录异常类名。完整性冲突、数据校验与 SQL/映射类 `DataAccessException` 不映射 503，按既有冲突口径或 500 `INTERNAL_ERROR` 返回并继续脱敏；读路径同样遵循该口径。校验、修订冲突、鉴权与安全业务错误保持原状态，写路径仍由既有事务与幂等边界保证失败无半写入、恢复后不重复发布。

### 模块内部边界

`gateway-center` 按能力分包：`version`（版本与共享校验）、`publication`（发布状态、仓储、工作器与远端端口）、`audit`、`api`、`config` 与 `publication.nacos`。Spring 配置类只装配依赖；工作器不承载 HTTP 响应组装；管理 API 不直接写 Outbox；Nacos 适配器只负责读取、创建、CAS 与安全错误分类。



以下停止线用于后续扩展的职责审查：触发时必须先说明拆分方案，或说明为何本次不拆。

### 单一职责与停止线

每个生产类在新增职责前，必须能用一句话说明其唯一职责。出现以下任一信号时，不能直接继续叠加职责：

- 同一类同时承担状态所有权、并发协调、外部系统适配、指标记录和 Spring 装配中的三类以上职责；
- 新增功能需要同时修改同一类的锁协议、监听器协议和外部契约；
- 公开方法开始服务于互不相关的调用方，或接口方法只为某一类调用方存在；
- 构造器参数持续增长，且参数分属不同变化原因；
- 测试必须同时搭建多个无关子系统才能验证一个局部行为；
- 文件行数或方法数量明显增长只作为触发审查的信号，不以行数作为拆分标准，也不为凑行数机械拆文件。

### GatewayConfigStore 的职责边界

`GatewayConfigStore` 只负责完整配置候选的编译协调、版本分配与单进程内有序发布、当前不可变快照的原子读取，以及 reconcile、publish、update 三类已定义通知的顺序与隔离。它不得新增外部系统客户端逻辑（Nacos、Redis、Dubbo、LLM），指标 gauge/counter 的创建、删除或标签拼装，路由转发、鉴权、限流、熔断或服务选择决策，管理端点响应组装，以及通用事件总线、异步消息管道或跨模块工作流编排。

如果后续功能需要新的配置派生状态，应由状态所有者通过现有 reconcile/publish 边界消费快照；如果现有边界不足，先定义新的窄接口和所有权，再编码，不得把新状态直接塞进 `GatewayConfigStore` 作为捷径。

### 装配类与观测适配器边界

- Spring 配置类只负责选择实现、组装依赖和声明生命周期，不承载业务规则、并发协议或指标计算。
- `MicrometerGatewayMetrics` 保持门面职责；请求记录、状态 gauge、observer 生命周期不得重新合并回门面。`GatewayMetrics` 热路径契约不声明关闭方法，`NOOP` 不承担关闭职责；可选适配器的关闭由管理装配的独立生命周期类型承担。
- 状态所有者只发布自身状态变化，不依赖 Micrometer 类型；指标适配器只消费事件和快照，不反向控制状态所有者。
- 新增 observer/listener 前必须说明所有者、单槽或多监听器语义、初始状态一致性、关闭语义和异常隔离；不得为单个指标临时发明一套新协议。
- 不引入通用事件总线、反射扫描或注解驱动发布订阅来掩盖职责边界不清。

### 墓碑与 placeholder 的内存取舍

熔断状态墓碑和服务墓碑按曾经出现过的路由名、服务名保留，不随当前配置删除而回收，用于拒绝旧生命周期的迟到通知。该取舍的适用前提是路由名、服务名集合相对稳定；如果后续配置允许高频生成大量新名称，墓碑会随历史名称无界增长，必须先设计有界墓碑或代次回收方案，不能直接沿用。placeholder gauge 由配置引用状态推导，配置移除且目录不存活时删除；从未同步、未被配置引用且无墓碑的条目随之删除，带墓碑条目保留。meter 删除失败时保留缓存引用与条目以便后续事件重试，不静默丢失墓碑状态。placeholder 与目录墓碑分开保存：placeholder 恢复不清除墓碑，墓碑存在也不阻止 placeholder 恢复。

## 灰度路由边界

### 状态所有权

- `gray` 策略是 `gateway-model` 的路由配置契约，只表达基线版本、候选版本、候选基点、分流键类型、可选请求头名和回退策略；不依赖 Netty、Nacos、Redis、Dubbo 或 Spring。
- `ServiceDirectory` 继续拥有实例选择与被动健康状态。实例版本来自既有 SDK 元数据 `argusgate.service.version`，只在目录内保留已校验的版本值；非法原文和全量元数据不进入实例模型、日志或指标。目录去重仍按实例 ID，健康身份增加版本状态与合法版本值，因此同一 ID 切换到新版本会退休旧健康状态。
- `UpstreamTargetResolver` 拥有“某一次尝试在哪个版本集合内选实例”的规则：先按协议过滤，再按当前归属版本精确匹配。它不计算灰度归属，也不拥有重试或熔断状态。
- `GrayRoutingFilter` 只拥有一次逻辑请求的灰度归属决定：读取可信身份或请求头、计算稳定桶、写入请求上下文并记录决定指标。它不选择实例、不调用上游、不读取配置中心。
- `ResilientUpstreamExecutor` 继续拥有尝试次数、已尝试实例、恢复探测、总时限与回退时机。版本回退是同一轮执行中的下一次普通尝试，不递归启动第二次执行，不新增尝试预算。
- 访问日志、Micrometer 和配置快照只消费请求上下文或当前快照，不反向控制灰度决策。

### 稳定分桶

分桶输入为算法标识 `argusgate-gray-v1`、路由 ID、分流键类型和分流键值，每段先写 4 字节大端长度再接 UTF-8 内容，整体计算 SHA-256，取前 4 字节无符号大端整数对 `10000` 取模。比例和版本名不参与哈希；修改路由 ID 会改变桶号，调整比例只移动阈值边界。`GrayBucketTest` 用固定向量锁定算法。

`API_KEY_ID` 和 `OWNER` 只使用鉴权成功后的可信身份；`HEADER` 只使用配置指定请求头，缺失、空值、多值、超过 1024 个 UTF-8 字节或含控制字符时归入基线。灰度字段不记录分流键、完整哈希、请求头值或分桶号。保留既有认证日志字段，禁止选用会写入日志和错误响应的 `X-Trace-Id` 作为分流头。

### 版本选择与回退

- 候选归属请求先在候选版本实例集合内选择；候选实例全部不可用时，`fallback=BASELINE` 才尝试基线，`fallback=FAIL` 返回 `503 SERVICE_UNAVAILABLE`。基线归属请求没有基线实例时不会溢出到候选。
- 候选已经实际尝试并失败后，重试仍留在候选版本；只有候选集合耗尽且策略允许时才回退。回退后的尝试仍受原 `max-attempts`、总时限、方法和幂等限制约束，不额外增加调用次数。
- 实例已被调用但失败时，健康状态记录到实际实例；灰度不可用本身不是下游失败。路由熔断仍按逻辑请求记录一次最终结果，不按版本拆成两套熔断器。
- 每个服务在同一个目录锁内完成候选选择和可选的基线回退，避免两次读到不同代次。普通路由与灰度路由各自维护轮询分数，灰度路由只推进匹配协议和精确版本的实例。两张表共用实例列表和权重，分数随实例删除而清理，版本或协议族变化时只重置该实例。被动健康和恢复探测许可仍按实例共享。
- 目标解析只提出本次选择。传输层确认派发时，执行器同时写入实例、实际版本和回退标记。尝试结束或取消时在锁外记录回退指标。基线重试无新实例时保留最后一次实际响应或异常。候选按策略以无可用实例结束时返回 503，熔断结果为 `NOT_RECORDED`，之前真实失败仍计入对应实例的健康状态。

### 观测与配置

- 请求指标增加固定低基数 `cohort`（`none`/`baseline`/`candidate`）和 `fallback`；上游尝试指标增加 `cohort`，尝试计数器额外通过 `initial` 和 `http_5xx` 区分首次派发和真实 5xx。新增 `argusgate.gray.decisions` 与 `argusgate.gray.outcomes`，标签只使用固定原因枚举，不使用版本名、实例 ID、API Key ID、owner 或分流键值。
- 访问日志在既有字段末尾追加 `grayCohort`、`grayVersion`、`grayFallback`。`grayVersion` 是最后一次实际派发的版本，不记录配置中未命中的另一个版本或分桶输入。既有 `apiKeyId`、`owner` 字段及其脱敏规则保持不变。
- 配置快照只展示灰度摘要，不展示请求头名/值、分流键值、分桶结果或身份。灰度策略随完整候选原子发布；热更新只影响新请求，在途请求保持原快照、原比例和原归属。

## LLM 领域语言

LLM 网关对外提供独立、通用的双层契约：L1 标准兼容层覆盖 `GET /v1/models`、`POST /v1/chat/completions`、`POST /v1/embeddings`、`POST /v1/rerank` 与 `POST /v1/images/generations`；L2 能力目录扩展层由 ArgusGate 定义逻辑模型的 `display_name`、`model_type`、`status`、`capabilities`（含 `thinking`，统一使用 `none`/`low`/`medium`/`high`）与 `spec`。逻辑模型（Logical Model）是在 Route 内由请求 `model` 选择的公开名称，共享 Route 的 ApiKey 授权；同一 API Key 授权集合内不允许跨路由重名。部署（Deployment）由 provider ID 和真实模型名确定，按 primary、fallback 顺序调用。Provider 是进程启动时固定的调用目标，地址、方言、思考预算、响应上限、单价和凭据留在 `gateway-core`，配置中心只校验允许引用的 provider ID。

Token Quota 是按 UTC 日、Route、逻辑模型和可信身份划分的额度（生图模型以张数为单位）。Reservation 是一个逻辑请求在原窗口拥有的一次预扣，切换部署不重新预扣。Usage 为上游报告的输入、输出与可选思考用量；OpenAI 系规范中 `completion_tokens` 已包含 `reasoning_tokens`，因此总额与费用绝不重复计费，成本以整数 microunits 向上取整。额度结算与 provider 最终账单允许存在差异。

流式请求区分响应就绪、提交和终止。首个有界 SSE 事件就绪后才交给下游提交，写入失败也不再切换。一次请求只有一个终态，涵盖最后写出、取消、超时或异常，终态驱动配额、观测和在途注销。

### 部署与请求生命周期

LLM 终端采用单职责拆分，避免上帝类：`LlmExecutor` 作为薄门面委托给 `LlmDispatcher`；`LlmCatalogResponder` 无锁响应 `GET /v1/models`，仅读固定配置快照与 `CircuitBreakerRegistry.stateOf`；`LlmExecutionSupport` 封装跨 4 类推理端点的统一运行状态机，通过窄接口 `LlmOperation` 回调具体协议（`ChatCompletions`、`EmbeddingsOperation`、`RerankOperation`、`ImageGenerationsOperation`）。

`ReasoningProtocolTranslator` 在每次部署发送阶段按 `ProviderDialect`（`OPENAI`、`DEEPSEEK`、`DASHSCOPE`、`OPENROUTER`、`OLLAMA`、`VLLM`）翻译统一 `reasoning_effort` 与多轮 `messages[].reasoning_content`，支持异构主备切换；`SseEventNormalizer` 为原生输出 `delta.reasoning_content` 的方言提供零开销直通（`SseFrameTransform.IDENTITY`），仅为输出 `delta.reasoning` 的方言改写单帧数据。`ChatCompletions` 校验多模态 `data:image/*;base64,...` 输入并在估算预扣时剔除 Base64 载荷按单图有界 Token 计算。注册表固定在启动进程内，请求头由网关重建并透传经校验的 `X-Trace-Id`，provider 只收到注册表凭据。`GatewayConfigStore` 沿用原发布边界零改动。

`LlmExecutionSupport` 为一个逻辑请求维护一次预扣、一次路由熔断准入和共同截止时间。预算从请求进入处理器起算，取主部署 `max-duration` 和可选路由 `timeout` 的较小值。普通 `retry` 对模型无效。连接失败、首字节超时、首个完整事件或非流式正文前断连，以及允许的错误状态可触发一次备用请求。剩余预算和备用部署时长都须至少容纳 `min(100ms, 备用首字节超时)`，备用请求不能延长原预算。已知有正用量的错误禁止切换。主备切换只记录一次最终可用性，客户端取消释放熔断许可，`400 BAD_REQUEST` 与 `400 INVALID_CAPABILITY` 均不消耗配额、不记熔断失败。

`ProviderExchange` 通过 JDK HTTP 的有界订阅预取首个完整事件，单事件上限 256 KiB，单次网络批次上限 64 KiB，非流式响应上限遵循 provider 的 `max-response-bytes`（默认 4 MiB，最高 32 MiB）。`ProviderEventStream` 排空当前批次后才按需读取下一批。`StreamWriter` 在 Netty 通道可写且前一写入已完成时请求一个事件。保留原始 `data:` 和注释心跳，支持 LF、CRLF 与分片。`[DONE]` 后以最后一次写成功为完成条件，随后关闭连接，丢弃排队的后续请求。空闲和总时长计时覆盖下游停读。

`ResponseStream` 只接受一个正文订阅者。它在锁内决定唯一终态，在锁外取消上游、调用结算并完成通知。失败回调相互隔离。`InFlightRequests` 把取消入口从响应 Future 移交给流，重放并发停机请求。终止时先发起配额校正，再完成日志、指标和注销。停机先关监听，等待 `shutdown-timeout`，超时取消剩余流。

### Token 配额与费用

`RedisTokenQuota` 将路由 ID、逻辑模型、维度、可信身份和 UTC 窗口起点按长度前缀编码，再取 SHA-256。`argusgate:llm-quota:{摘要}` 保存窗口与待结算记录，同槽 `:expiry` 有序集合索引到期时间。Lua 每次最多回收 64 条过期记录，再单独检查本次结算目标。积压部分暂占额度。删除待结算字段后，后续重复释放或结算都无效。准入计算限制在 Lua 精确整数范围内，累计真实用量用十进制加法避免多笔超大用量溢出。

每次预扣的有效期为请求总预算加 1 分钟，窗口数据保留至次日 UTC 01:01，允许跨日回到原键结算。降额保留历史已用量与预扣。路由或逻辑模型改名、维度更换都会形成新键。进程崩溃时，预扣在到期前占用额度，到期后由后续调用或键 TTL 回收。

`LlmAccounting` 处理结算。确认未发送或明确拒绝且无用量时释放。已发出但计费未知、取消或 `[DONE]` 缺用量时按预扣量保守结算。收到有效用量后按输入与输出之和结算，允许超过上限。主部署计费不明且备用成功时记录 `usage_unknown=true`，只按备用已知用量结算。结算失败在 50 ms 和 100 ms 后各重试一次，最终失败告警并依赖到期回收，客户端结果不受影响。配额用于准入，精确对账以 provider 账单为准。

`TokenUsage` 独立计算 `ceil(输入量 × 输入单价 / 1000000) + ceil(输出量 × 输出单价 / 1000000)`。整数乘加溢出时饱和到 `Long.MAX_VALUE` 并记录异常。无有效用量时费用未知。价格取自启动配置，在途请求不受路由更新影响。

## 领域规则与基础设施

路由匹配规则以 `RouteTable` 表达，不依赖 Netty；`Route` 与 `ApiKey` 校验单项领域规则，`GatewayProperties` 负责启动参数与字段转换，`GatewayConfigCompiler` 在启动和更新时统一校验整份配置。Nacos 只作为配置与注册中心的适配层；后续接入 Redis、Dubbo 或更多注册中心能力时，领域规则仍保持独立，基础设施只做适配和执行。

模块内部按 `route`、`auth`、`ratelimit`、`circuit`、`invoker`、`registry` 等能力分包。网关请求热路径按实际需要组织，不强制引入聚合根、仓储或领域事件。每个新增抽象都应能明确隔离一条领域规则或一种基础设施变化。

Dubbo 等阻塞调用必须切换到有界业务线程池，不能占用 Netty EventLoop；ByteBuf 在正常及异常路径都需正确管理引用计数。密钥与 API Key 明文不进入代码、日志和仓库，日志中的敏感字段必须脱敏。

## 与成熟网关的定位差异

ArgusGate 的目标是把网关核心机制做成可讲清、可测试、可排障的 Java 实现，
不追求替代 Spring Cloud Gateway、Kong 或 APISIX，也不宣称生产级高可用。

| 项目 | 重心与取舍 | ArgusGate 的差异 |
|---|---|---|
| Spring Cloud Gateway | Spring 生态的响应式网关框架，谓词/过滤器与 Spring 发现、配置体系结合紧密，生态和扩展面广 | 固定 Netty + 显式过滤器链，配置候选由自身编译器整份校验并原子发布；额外实现 Dubbo 泛化、独立配置中心 CAS 发布和 LLM 网关；不兼容其谓词/过滤器 SPI |
| Kong | OpenResty/Lua 插件生态，承担生产入口、插件治理与 API 管理 | 纯 Java 单进程实现；没有插件市场和完整网关产品能力；配置、快照、灰度、限流和 LLM 配额都服务于本项目可验证链路 |
| APISIX | etcd 驱动的高性能动态配置与丰富插件体系 | 使用 Nacos 配置/发现与 PostgreSQL 版本中心；范围更窄，重点在状态所有权、并发边界、故障恢复和证据链，而非插件数量或大规模生产运维 |

## 关键链路与状态所有权

### 关键链路

1. **普通 HTTP 请求**：`GatewayHttpHandler` 适配 Netty → `GatewayRequestProcessor`
   固定不可变 `GatewayConfigSnapshot` 与单次请求上下文 → `AccessLogFilter` 包围
   `RouteFilter` → `ApiKeyFilter` → `RateLimitFilter` → `ResilientUpstreamExecutor`
   按路由熔断、实例选择、单次 HTTP 尝试、退避与重试 → 响应写回并在所有路径释放
   ByteBuf/取消资源。代码见
   [`GatewayRequestProcessor`](../gateway-core/src/main/java/com/pppp/argusgate/core/request/GatewayRequestProcessor.java)、
   [`ResilientUpstreamExecutor`](../gateway-core/src/main/java/com/pppp/argusgate/core/invoker/ResilientUpstreamExecutor.java)；
   测试见 `HttpForwardingIntegrationTest`、`RequestCancellationIntegrationTest`、
   `ResilienceIntegrationTest`、`GracefulShutdownIntegrationTest`。
2. **Dubbo 泛化链路**：配置只保存服务接口、方法、参数类型与 JSON 参数数组，网关无需下游
   接口 JAR；`DubboArgumentConverter` 做严格类型转换，`DubboCallExecutor` 在有界业务线程池
   执行，`DubboReferenceCache`/`DubboReferenceLifecycle` 以固定单次超时缓存直连 Reference，
   每次调用持租约，配置退役或实例移除在最后租约释放后关闭。代码见
   [`DubboUpstreamInvoker`](../gateway-core/src/main/java/com/pppp/argusgate/core/invoker/dubbo/DubboUpstreamInvoker.java)、
   [`DubboReferenceLifecycle`](../gateway-core/src/main/java/com/pppp/argusgate/core/invoker/dubbo/DubboReferenceLifecycle.java)；
   测试见 `DubboGenericInvocationIntegrationTest`、`DubboReferenceCacheTest`、`DubboGovernanceTest`。
3. **配置中心发布到网关应用**：中心把不可变版本、期望/确认状态、Outbox、审计与幂等记录
   保存在 PostgreSQL；`PublicationWorker` 通过租约和 Nacos 原文 MD5 CAS 发布并回读确认；
   网关仍直接读 Nacos，独立校验完整候选后原子替换快照，在途请求固定旧快照。代码见
   [`GatewayConfigStore`](../gateway-core/src/main/java/com/pppp/argusgate/core/config/GatewayConfigStore.java)、
   [`PublicationWorker`](../gateway-center/src/main/java/com/pppp/argusgate/center/publication/PublicationWorker.java)、
   [`NacosRemoteConfigPort`](../gateway-center/src/main/java/com/pppp/argusgate/center/publication/nacos/NacosRemoteConfigPort.java)；
   测试见 `GatewayConfigStoreTest`、`ConfigUpdateIntegrationTest`、中心版本/发布/审计测试。
4. **灰度分桶与版本选择**：`GrayRoutingFilter` 在鉴权、限流后只决定一次归属；`GrayBucket`
   使用带长度前缀的 SHA-256 稳定分桶，比例只移动阈值；`GrayRoutingFilter` 不选实例，
   `UpstreamTargetResolver` 按协议与版本过滤，`ResilientUpstreamExecutor` 在原尝试预算内做
   `BASELINE` 回退或 `FAIL`，基线不溢出候选。代码见
   [`GrayRoutingFilter`](../gateway-core/src/main/java/com/pppp/argusgate/core/gray/GrayRoutingFilter.java)、
   [`GrayBucket`](../gateway-core/src/main/java/com/pppp/argusgate/core/gray/GrayBucket.java)、
   [`UpstreamTargetResolver`](../gateway-core/src/main/java/com/pppp/argusgate/core/invoker/UpstreamTargetResolver.java)；
   测试见 `GrayBucketTest`、`GrayRoutingFilterTest`、`GrayRoutingResilienceTest`。
5. **LLM 配额、主备切换与 SSE**：`LlmExecutor` 为一次逻辑请求建立一次配额预扣、共同截止
   时间和一次熔断准入；`RedisTokenQuota` 以 Lua 原子预扣/结算/释放/过期回收；首个完整
   SSE 事件前的主部署失败可切换 fallback 一次，已输出或已有 usage 的错误不再生成；
   `ResponseStream` 只允许一个终态，终态在锁外取消上游、结算并释放活动流；`StreamWriter`
   按可写状态请求事件形成背压。代码见
   [`LlmExecutor`](../gateway-core/src/main/java/com/pppp/argusgate/core/llm/LlmExecutor.java)、
   [`RedisTokenQuota`](../gateway-core/src/main/java/com/pppp/argusgate/core/llm/quota/RedisTokenQuota.java)、
   [`ProviderExchange`](../gateway-core/src/main/java/com/pppp/argusgate/core/llm/transport/ProviderExchange.java)、
   [`StreamWriter`](../gateway-core/src/main/java/com/pppp/argusgate/core/handler/StreamWriter.java)；
   测试见 `LlmGatewayIntegrationTest`、`LlmProtocolTest`、`LlmRedisQuotaTest`、`LlmTransportTest`、
   `LlmStreamWriterTest` 与 `gateway-core/src/test/lua/token-quota-contract.lua`。

### 状态所有者、并发边界与资源释放

| 状态所有者 | 拥有的状态与并发协议 | 释放/失败边界 |
|---|---|---|
| `GatewayConfigStore` | 编译协调、版本分配、单进程有序发布、不可变快照原子读取、reconcile/publish/update 通知顺序 | 非法候选保留旧快照且不消耗版本号；不持有外部客户端或指标 gauge；在途请求固定旧快照 |
| `ServiceDirectory` | 实例目录、订阅代次、锁内选择/被动健康、恢复探测与墓碑 | 重试排除已尝试实例；全部无实例返回 503 且不记熔断失败；删除/退休只影响新请求 |
| `CircuitBreakerRegistry` | 按路由的三态状态机与滑动窗口 | 逻辑请求只记一次最终结果；无实例与取消不误记失败；半开许可有界 |
| Redis 限流与 Token 配额 | 分布式令牌桶/每日配额在 Redis Lua 中原子执行；适配器有界在途请求 | 超时、取消、失败都释放许可；Fail-open/Fail-closed 明确；配额终态唯一并在失败时保守结算或依赖到期回收 |
| `LlmExecutor` / `ResponseStream` | 每请求一次预扣、一次熔断准入、单一终态；事件批量预取有界 | 首个完整事件前可切换一次；已输出不拼接；取消上游并释放流、配额与在途登记 |
| `PublicationWorker` / PostgreSQL | 期望/确认状态、Outbox、租约、审计、幂等与 Nacos CAS 发布 | 租约凭证防止旧执行者提交；漂移进入 CONFLICT 不强制覆盖；不承诺网关已应用 |
| `gateway-sdk` | 端点扫描、批量注册、共享客户端、有序注销 | 失败组尽量清理并逆序回滚；注销为尽力保证；只注册实例不发布路由 |
| 生命周期与资源 | `GatewayShutdownLifecycle`、`InFlightRequests`、Netty EventLoop、有界 Dubbo 线程池、ByteBuf 引用 | 停机先停止接收、readiness 降级、有界等待后取消；阻塞调用不占 EventLoop；入站请求自动释放，出站响应按引用计数写回 |

### 普通 HTTP SSE

可带正文的 2xx 事件流使用 JDK BodySubscriber 预读一个非空投递批次，首块前失败沿用 HTTP 重试资格和单次时限。错误状态沿用原状态码与响应体处理。交接后，ResponseStream 与 StreamWriter 负责写出、取消和终态。按字节转发，每次写成功且通道可写才请求下一批，单批拷贝上限 64 KiB，异常大批次终止连接。每次等待上游数据启动独立空闲计时，下游背压期间暂停拉取。流中异常关闭连接，由现有请求指标和访问日志记录终态。尝试与熔断在交接时结算，逻辑请求在流结束时结算。

### HTTP 请求体准入

Netty 解码后、聚合前按方法与原始路径匹配同一份配置快照。Content-Length 在 100 Continue 前校验，分块正文逐块扣减。单个监听器的 RequestBodyBudget 由所有连接共享，锁内仅做预留与归还。大于默认上限的请求按声明长度预留，分块请求按路由上限预留。每条连接按 HTTP/1 顺序排队，最终响应头写出时释放一项，断连归还剩余项。该预算计量逻辑正文；聚合缓冲、转发拷贝、JDK 客户端、Netty 池和 JVM 本身另占内存。

### 路由指标窗口

ConsoleMetricsSampler 每个采样周期仅读取一次现有 Meter 的增量。按 route 标签合并不同 method、status、outcome 序列，保留有变化的路由和全局累计。ConsoleMetricsWindow 用同一时间轴计算全局与选定路由的 QPS 和延迟，空闲区间也计入分母。ConsoleEndpoint 从当前配置派生可查询路由，查询只读采样结果。
