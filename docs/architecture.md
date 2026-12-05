# ArgusGate 架构

## 当前阶段

已实现最小 HTTP 转发、异步过滤器链、API Key 鉴权、配置快照原子更新及访问日志。请求经 Netty 适配后固定配置快照，依次执行访问日志、路由匹配、路由鉴权和 HTTP 上游调用。配置更新仅提供进程内入口，尚未接入外部配置来源；限流、熔断、服务注册和 LLM 转发尚未实现。

## 模块职责与依赖方向

| 模块或目录 | 职责 | 项目内直接依赖 |
|---|---|---|
| `gateway-model` | 跨上下文共享的完整配置候选、Route、鉴权策略、ApiKey 与可信身份契约 | 无 |
| `gateway-core` | 流量治理；当前实现入口、配置快照与原子更新、过滤器链、路由、API Key 鉴权、访问日志与 HTTP 转发 | `gateway-model` |
| `gateway-center` | 配置管理、校验、版本发布、回滚和审计（后续任务实现） | `gateway-model` |
| `gateway-sdk` | 下游注解扫描、注册元数据生成与自动注册（后续任务实现） | 无 |
| `demo-provider` | 使用 SDK 的示例下游应用，当前提供回显接口用于验证转发 | `gateway-sdk` |
| `deploy` | 部署文件，不参与 Maven 模块聚合 | 无 |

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

### 服务注册上下文：gateway-sdk

负责下游服务的注解扫描和自动注册，以注册元数据与公开接口描述上游能力。示例应用 `demo-provider` 是该 SDK 的使用方。

上下文之间只通过配置契约、注册元数据和公开接口通信。具体存储、发现或通信组件在对应后续任务中实现。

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
  -> HttpUpstreamInvoker（复用 JDK HttpClient 异步调用、连接与总响应超时）
  -> 上游（当前为 demo-provider 的 /echo/**）
```

### 模块内部边界

`gateway-core` 按能力分包：

| 包 | 职责 |
|---|---|
| `config` | 启动配置绑定与转换、候选编译、不可变快照、原子存储与组件装配 |
| `server` | Netty 服务端、Pipeline 和生命周期 |
| `handler` | Netty 请求与网关内部请求模型之间的适配 |
| `request` | 请求/响应模型、单次请求上下文及统一处理入口 |
| `filter` | 异步过滤器扩展点、显式链执行、访问日志 |
| `route` | 复用路由表与匹配规则，路由过滤器不依赖 Netty |
| `auth` | API Key 校验与鉴权过滤器，使用注入的 Clock |
| `invoker` | HTTP 上游调用及请求/响应头策略 |
| `error` | 网关错误码、异常、统一 JSON 响应与上游错误映射 |

路由匹配只处理字符串路径和方法，可以用普通单元测试验证。Netty Handler 不实现路由算法或 HTTP 客户端细节。后续增加 Dubbo 调用时，只需在 `invoker` 增加实现，不改 Netty 入口。

### 过滤器链与编排

`GatewayConfiguration` 显式声明访问日志、路由、鉴权的顺序，终端动作调用现有 `HttpUpstreamInvoker`。`GatewayFilter` 只暴露请求上下文和一次性的下一步，返回 `CompletableFuture<GatewayResponse>`。过滤器可以短路或进行响应后处理；每个请求独立创建链执行状态，重复执行下一步会返回内部错误并取消尚未完成的下游处理，不会再次调用上游。

`GatewayErrors` 复用任务 002 的错误映射和序列化规则，在各步处理同步异常与异步失败，使外层日志看到已映射的最终状态。普通过滤器异常映射为 500，只有上游调用失败走 502/504 规则；下游实际返回的 4xx/5xx 不标记为网关错误。原 `HttpForwardingService` 被替换，不保留第二套编排实现。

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
| 内部处理失败或重复执行下一步 | 500 | `INTERNAL_ERROR` |
| 下游连接超时、连接失败或响应异常 | 502 | `BAD_GATEWAY` |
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

任务 003 的契约细化：Route 的鉴权策略为 `NONE`（公开）或 `API_KEY`（凭据认证），必须显式声明。ApiKey 保存稳定 keyId、owner、SHA-256 哈希、状态、可选到期时间及允许的 Route ID；`ApiKeyIdentity` 是凭据验证成功后的可信身份，仅包含 keyId 与 owner，不包含明文或哈希。请求上下文仅在单次请求中保存路由匹配结果、可信身份、错误类别和计时信息，不作为跨请求状态存储。

## 配置候选与运行时快照

配置候选（`GatewayConfigCandidate`）是一份完整的 Route 与 ApiKey 配置契约，属于 `gateway-model`，不携带运行时版本，也不包含 Spring、Netty 或 Nacos 类型。候选和领域模型防御性复制集合；提交者随后修改原始列表，不会改变候选或已经发布的配置。

运行时快照（`GatewayConfigSnapshot`）属于 `gateway-core`，将版本号、加载时间、编译后的 RouteTable、ApiKeyAuthenticator 及路由和 Key 数量组合为不可变对象。`GatewayConfigCompiler` 负责整份候选的冲突和引用校验，再排序路由、解析 Key 哈希；这些工作只在装配与更新时执行。单条 Route、ApiKey 的规则由领域模型负责，文本字段解析由来源适配器负责。

`GatewayConfigStore` 只提供进程内的完整配置更新入口。初始配置由 `GatewayProperties` 从现有 YAML 绑定后转换一次，经编译生成版本 1；初始配置非法则启动失败。存储使用原子引用发布快照，请求读取不加锁；更新线程串行执行校验、编译、版本分配和替换，保证成功发布的版本在单进程内依次递增。失败不消耗版本号，也不替换当前快照。旧配置已经验证可用，保留它能避免配置输入错误中断现有服务。

路由与 API Key 必须同属一份快照：路由声明鉴权策略，Key 权限引用 Route ID。分别替换会产生未经校验的新旧组合，可能改变访问边界。一次原子替换使请求只会读取到完整的一份配置。

请求进入 `GatewayRequestProcessor` 时只读取一次快照，将引用固定在 `RequestContext` 中；路由和鉴权过滤器从该引用取得组件，终端调用继续使用该快照匹配出的路由与可信身份。若各过滤器分别读取最新配置，一次更新就可能使同一请求按旧路由匹配、按新权限鉴权。固定快照后，在途请求继续使用旧版本，后续进入处理器的请求使用新版本；连接上排队、尚未进入处理器的请求以进入处理器时为准。快照固定不冻结时间，Key 到期仍按实际鉴权时刻检查。

Netty 产生的 400、413 拒绝请求也在进入处理器时固定快照。访问日志使用上下文记录 `configVersion`，包括失败和取消路径；客户端错误响应不暴露版本。更新日志只记录版本、数量和安全原因，不输出配置内容、Key 明文或完整哈希。

本阶段只热更新路由与 API Key。监听端口、请求体上限以及连接与响应超时仍在启动时校验，需要重启才能修改。暂不暴露 HTTP 更新接口：当前没有管理端鉴权，直接开放会允许未授权修改路由与凭据。任务 005 的 Nacos 适配器将解析外部文本，并调用同一进程内入口；历史版本、持久化、审计与回滚属于后续配置管理任务。

## 领域规则与基础设施

路由匹配规则以 `RouteTable` 表达，不依赖 Netty；`Route` 与 `ApiKey` 校验单项领域规则，`GatewayProperties` 负责启动参数与字段转换，`GatewayConfigCompiler` 在启动和更新时统一校验整份配置。后续接入 Nacos、Redis、Dubbo 时，领域规则仍保持独立，基础设施只做适配和执行。

模块内部按 `route`、`auth`、`ratelimit`、`circuit`、`invoker`、`registry` 等能力分包。网关请求热路径按实际需要组织，不强制引入聚合根、仓储或领域事件。每个新增抽象都应能明确隔离一条领域规则或一种基础设施变化。

Dubbo 等阻塞调用必须切换到有界业务线程池，不能占用 Netty EventLoop；ByteBuf 在正常及异常路径都需正确管理引用计数。密钥与 API Key 明文不进入代码、日志和仓库，日志中的敏感字段必须脱敏。
