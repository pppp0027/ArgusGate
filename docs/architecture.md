# ArgusGate 架构

## 当前阶段

最小 HTTP 转发链路已打通：客户端请求进入 `gateway-core` 的 Netty 服务端，按静态配置匹配路由，经异步 HTTP 客户端转发到 `demo-provider`，再将下游状态码、响应头和响应体返回客户端。鉴权、限流、熔断、动态配置、服务注册和 LLM 转发尚未实现。

## 模块职责与依赖方向

| 模块或目录 | 职责 | 项目内直接依赖 |
|---|---|---|
| `gateway-model` | 承载跨上下文共享的领域概念和契约，当前包含 `Route` 路由契约 | 无 |
| `gateway-core` | Netty 入口、过滤器链、路由、鉴权、限流、熔断和转发；当前已实现入口、路由与 HTTP 转发 | `gateway-model` |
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
  -> HttpForwardingService（traceId、路由、错误映射）
  -> RouteTable（纯 Java 匹配：精确/前缀、方法、路径裁剪）
  -> HttpUpstreamInvoker（JDK HttpClient 异步调用，连接与总响应超时）
  -> 上游（当前为 demo-provider 的 /echo/**）
```

### 模块内部边界

`gateway-core` 按能力分包：

| 包 | 职责 |
|---|---|
| `config` | 网关配置绑定与启动校验、组件装配 |
| `server` | Netty 服务端、Pipeline 和生命周期 |
| `handler` | Netty 请求与网关内部请求模型之间的适配 |
| `route` | 路由表与匹配规则，不依赖 Netty |
| `invoker` | HTTP 上游调用、请求/响应模型和头部策略 |
| `error` | 网关错误码与异常 |

路由匹配只处理字符串路径和方法，可以用普通单元测试验证。Netty Handler 不实现路由算法或 HTTP 客户端细节。后续增加 Dubbo 调用时，只需在 `invoker` 增加实现，不改 Netty 入口。

### 线程与资源边界

- Netty EventLoop 只执行协议编解码、路由匹配、请求提交和响应写回，不做阻塞等待。
- 上游调用使用 JDK `HttpClient.sendAsync`，其网络 I/O 在客户端自己的非阻塞选择器线程上执行；响应完成后回到对应连接的 EventLoop 写回。
- 同一客户端连接上的响应按请求顺序返回。处理中的请求最多 1 个，额外请求最多排队 8 个，队列满时关闭连接；排队期间暂停 `autoRead`，处理完成后恢复。
- 入站 `FullHttpRequest` 由 `SimpleChannelInboundHandler` 自动释放，包括格式非法、路由不存在等提前返回路径。普通响应体由处理器复制为字节数组，出站响应使用 Netty 管理的 `Unpooled.wrappedBuffer`；没有手动 `retain`。
- 停止时先关闭监听 Channel 和全部子连接，再在有限时间内关闭 EventLoopGroup。

### 错误映射

网关自身错误统一返回 JSON（`code`、`message`、`traceId`），并设置 `X-Trace-Id`：

| 场景 | 状态码 | code |
|---|---:|---|
| 请求格式非法 | 400 | `BAD_REQUEST` |
| 路由不存在 | 404 | `ROUTE_NOT_FOUND` |
| 方法不允许 | 405 | `METHOD_NOT_ALLOWED`，带 `Allow` 头 |
| 请求体超过上限 | 413 | `PAYLOAD_TOO_LARGE` |
| 下游连接失败或响应异常 | 502 | `BAD_GATEWAY` |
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

## 领域规则与基础设施

路由匹配规则当前以 `RouteTable` 表达，不依赖 Netty；配置校验由 `Route` 与 `GatewayProperties` 在启动时完成。后续接入 Nacos、Redis、Dubbo 时，领域规则仍保持独立，基础设施只做适配和执行。

模块内部按 `route`、`auth`、`ratelimit`、`circuit`、`invoker`、`registry` 等能力分包。网关请求热路径按实际需要组织，不强制引入聚合根、仓储或领域事件。每个新增抽象都应能明确隔离一条领域规则或一种基础设施变化。

Dubbo 等阻塞调用必须切换到有界业务线程池，不能占用 Netty EventLoop；ByteBuf 在正常及异常路径都需正确管理引用计数。密钥与 API Key 明文不进入代码、日志和仓库，日志中的敏感字段必须脱敏。
