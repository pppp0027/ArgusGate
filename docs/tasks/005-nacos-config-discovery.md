# 任务 005：Nacos 配置与服务发现

## 目标

在任务 004 的不可变配置快照之上接入 Nacos：

1. 从 Nacos 读取并监听完整的路由与 API Key 配置，校验成功后原子发布；
2. 订阅 Nacos 服务实例，支持 `lb://service-name` 路由；
3. 在健康实例之间执行平滑加权轮询；
4. Nacos 配置非法、重复通知或实例上下线时，网关保持确定且可观测的行为。

完成后，修改 Nacos 中的网关配置不需要重启进程；`demo-provider` 实例上线、下线或权重变化后，后续请求能自动使用新的实例列表。

本任务使用 Nacos Java SDK 直接接入，不引入 Spring Cloud Alibaba。网关核心仍只依赖自己的配置候选、快照和服务目录边界，Nacos 类型不得进入 `gateway-model` 或请求处理模型。

## 前置条件

- 任务 004 已完成并通过审核，当前 `main` 测试通过。
- 先阅读根目录 `CLAUDE.md`、`docs/architecture.md`、`docs/config-reference.md` 和 `docs/roadmap.md`。
- 动手前列出将创建或修改的文件，等待用户确认后再实施。
- 不读取或复制任何教程项目代码。

## 固定技术基线

- Java 17、Spring Boot 3.5.16 保持不变。
- Nacos Java SDK 使用 `com.alibaba.nacos:nacos-client:3.3.0`，本地 Nacos Server 使用 `nacos/nacos-server:v3.3.0`。
- 只在实际需要连接 Nacos 的 `gateway-core` 与 `demo-provider` 中加入客户端依赖；`gateway-model`、`gateway-sdk`、`gateway-center` 不依赖 Nacos SDK。
- 不引入 Spring Cloud、Spring Cloud Alibaba、OpenFeign 或 Spring Cloud LoadBalancer。
- Nacos 3.3 默认开启客户端鉴权。用户名、密码、Token 签名密钥和服务端身份值只能通过环境变量注入，不得提交真实值或可直接使用的默认密钥。

## 配置来源与启动模式

新增启动配置，字段名可按现有风格微调，但语义必须明确：

```yaml
argusgate:
  nacos:
    enabled: ${ARGUSGATE_NACOS_ENABLED:false}
    server-addr: ${NACOS_SERVER_ADDR:127.0.0.1:8848}
    namespace: ${NACOS_NAMESPACE:public}
    username: ${NACOS_USERNAME:}
    password: ${NACOS_PASSWORD:}
    config:
      data-id: argusgate-gateway.json
      group: ARGUSGATE
      timeout: 5s
    discovery:
      group: DEFAULT_GROUP
```

行为要求：

- `enabled=false` 时不创建 Nacos 客户端，继续使用 `application.yml` 中的静态路由与 API Key，现有本地运行和测试方式保持兼容。
- `enabled=true` 时，Nacos 是路由与 API Key 的唯一来源。启动时必须读取指定 `dataId/group` 的完整配置，解析、校验并生成版本 `1` 的快照。
- 启用 Nacos 后，配置不存在、内容为空、解析失败、校验失败或读取超时都应使应用启动失败。不得静默回退到 YAML 静态配置，避免运维人员误以为 Nacos 配置已经生效。
- `server-addr`、`namespace`、`data-id`、`group` 和超时必须在启动时校验。启用鉴权所需的用户名和密码为空时启动失败，并给出不包含凭据值的错误信息。
- 监听端口、请求体上限、连接超时和响应超时仍是本地启动配置，不从 Nacos 热更新。

## Nacos 配置格式

Nacos 中保存一份完整 JSON 配置，不做增量合并。格式固定为：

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
      "key-hash": "<64位小写十六进制SHA-256哈希>",
      "status": "ACTIVE",
      "allowed-routes": ["demo-http"]
    }
  ]
}
```

解析要求：

- `schemaVersion` 必须存在且只接受当前支持的版本 `1`；未知版本拒绝更新并保留旧快照。
- `routes` 与 `api-keys` 必须存在。字段语义和校验规则与任务 003、004 保持一致。
- 严格拒绝未知字段、字段类型错误、重复 JSON 字段和尾随内容，避免拼写错误被静默忽略。
- 配置内容设置明确的大小上限，建议 1 MiB；超限时拒绝更新并保留旧快照。
- 解析器只把 JSON 转换为 `GatewayConfigCandidate`，整份配置的冲突、引用和权限校验继续复用任务 004 的编译器。
- 解析和校验错误只记录字段位置与安全原因，不记录完整配置、API Key 明文或完整哈希。
- 在 `deploy/nacos/` 提供可复制的示例配置。示例中的 Key 哈希只能是明确占位符，并说明发布前必须替换为本地生成的哈希。

## 配置监听、去重与版本映射

- 使用 Nacos `ConfigService` 读取初始配置并注册监听器。应用关闭时移除监听器并关闭客户端。
- 监听回调只做轻量工作：计算内容摘要、记录待处理内容并唤醒有界的单线程更新执行器。不得在 Nacos 推送线程中直接解析、编译和发布配置。
- 更新执行器串行处理配置。短时间内连续收到多份内容时，可以合并尚未开始处理的中间版本，但最后一份内容必须被处理，配置最终收敛到 Nacos 的最新内容。
- 以完整内容的 SHA-256 摘要识别重复通知。摘要与上一次已处理内容相同时直接忽略，不重复解析、不生成新进程内版本。
- 非法内容也要记录其摘要，避免同一非法内容被重复通知时反复解析和刷日志；内容发生变化后重新处理。
- 每次成功发布时，日志同时记录进程内 `configVersion`、配置来源、内容摘要的短前缀、路由数量和 Key 数量。摘要短前缀只用于关联版本，不记录完整配置。
- 快照应保存配置来源与来源修订标识。静态来源和 Nacos 来源必须可区分；重启后进程内版本重新从 `1` 开始时，仍能通过来源修订标识判断实际配置内容。
- 配置更新失败保留旧快照且不消耗进程内版本号，沿用任务 004 的规则。
- 更新执行器必须有界并在应用关闭时停止。关闭后到达的回调不得再发布配置。

## 服务发现路由

扩展路由上游目标，保留现有静态地址并新增服务名地址：

```text
http://localhost:8082
https://example.internal/base
lb://demo-provider
lb://demo-provider/base
```

要求：

- `http`、`https` 继续表示静态上游，现有行为不回归。
- `lb` 表示通过服务发现选择实例，URI host 部分是服务名，path 部分是可选基础路径。
- `lb` URI 不得包含端口、用户名密码、查询参数或片段。服务名必须非空并限制为安全字符，建议只允许字母、数字、点、下划线和连字符。
- 路由模型应明确区分静态目标与服务目标。不要用字符串前缀判断散落在调用代码中；解析和校验集中在模型或明确的转换组件中。
- 终端调用先根据路由目标得到实际 HTTP(S) 基础地址，再复用现有路径改写、请求头策略、超时和错误映射。
- 静态路由不依赖 Nacos。即使启用了 Nacos，静态路由也应继续工作。

## 实例目录与订阅管理

在 `gateway-core` 中建立与 Nacos SDK 解耦的服务目录边界。目录中保存不可变的实例快照，实例至少包含：

- 服务名；
- 稳定实例标识；
- host、port；
- 权重；
- 健康状态；
- 是否启用；
- 协议，默认 `http`，可由 Nacos 元数据 `scheme` 指定为 `http` 或 `https`。

行为要求：

- 根据当前配置快照中引用的全部 `lb` 服务名维护订阅。初始配置和每次成功配置更新后都要协调订阅集合：新增服务开始订阅，移除的服务取消订阅。
- 订阅协调不得阻塞请求线程。首次订阅后应主动获取当前实例列表，不能只等待下一次变更事件。
- Nacos 实例事件到达后，整表替换该服务的不可变实例列表。请求读取实例列表不加锁。
- 只选择 `healthy=true`、`enabled=true`、权重为有限正数且 host/port 合法的实例。
- 单个非法实例只过滤该实例并记录安全日志，不得让整个服务目录失效。日志不得输出实例元数据中的敏感值。
- 实例列表按稳定标识排序，保证负载均衡和测试结果确定。
- 订阅或首次获取失败时记录错误并保留该服务上一次成功获得的实例列表；从未成功获得时列表为空。后续配置更新或有界重试应能恢复订阅，不得无限创建线程或无界重试。
- 应用关闭时取消全部订阅并关闭 `NamingService`。
- 本任务只消费 Nacos 的健康状态，不实现主动健康检查、失败实例摘除、熔断或重试；这些属于任务 007。

## 负载均衡与错误行为

- 对同一服务的健康实例执行平滑加权轮询。权重相等时退化为普通轮询；权重不同时，长期选择比例应接近权重比例，且选择顺序尽量平滑。
- 负载均衡状态按服务隔离，并发选择必须正确。实例上下线或权重变化后，保留仍存在实例的平滑状态，移除已下线实例状态，新实例从中性状态加入。
- 每个请求只选择一个实例。本任务不做失败后换实例重试。
- 服务不存在、没有健康实例或实例列表尚未就绪时，返回统一 JSON 错误：
  - HTTP 状态码 `503`
  - code `SERVICE_UNAVAILABLE`
  - 带 `X-Trace-Id`
- 已选中实例但连接失败或响应超时，继续分别返回 `502` 和 `504`。
- 访问日志增加上游服务名和实例标识字段；静态路由使用明确占位。日志不记录完整上游 URL、查询参数或凭据。
- 客户端错误响应不暴露 Nacos 地址、实例列表或内部拓扑细节。

## demo-provider 注册

为完成端到端验证，`demo-provider` 增加可选的 Nacos 注册：

- 默认不注册，保持现有本地启动方式。
- 通过环境变量启用后，使用配置的服务名、实例 IP、实际监听端口和权重注册为临时实例。
- 实例 IP、端口和权重必须可配置，以支持同一台机器启动两个实例。权重必须为有限正数。
- 注册元数据至少包含 `scheme=http`，不得写入密码或其他敏感信息。
- 应用关闭时主动注销实例并关闭 Nacos 客户端。
- 本任务只为 demo 做最小注册，不实现 `gateway-sdk` 的注解扫描和自动配置；SDK 自动注册仍属于任务 010。

## 本地 Nacos 环境

在 `deploy/nacos/` 提供 Docker Compose 和说明：

- 固定 `nacos/nacos-server:v3.3.0`，单机模式。
- 映射客户端端口 `8848`、gRPC 端口 `9848`；控制台映射到本机 `18080`，避免与网关 `8080` 冲突。
- 开启鉴权。`NACOS_AUTH_TOKEN`、`NACOS_AUTH_IDENTITY_KEY`、`NACOS_AUTH_IDENTITY_VALUE` 必须由本地环境变量提供，仓库中不写真实值。
- README 说明如何生成本地密钥、首次初始化管理员密码、创建或发布 `argusgate-gateway.json`、启动网关和两个 demo 实例。
- 文档明确 Nacos 只能运行在可信内网，本地 Compose 不可直接用于生产。

## 结构要求

建议边界如下，类名可根据实现需要微调：

```text
gateway-model/
  route/                 # Route 与静态/服务目标契约
  registry/              # UpstreamInstance 等跨上下文注册元数据
  config/                # GatewayConfigCandidate
gateway-core/
  config/                # 快照、配置存储、Nacos 配置适配与 JSON 解析
  registry/              # 服务目录、订阅协调、负载均衡
  invoker/               # 目标解析后的 HTTP 上游调用
  request/               # 请求上下文与统一处理入口
  filter/                # 过滤器链与访问日志
demo-provider/
  demo/                  # 回显接口与可选 Nacos 注册
deploy/nacos/            # 本地 Nacos Compose、示例配置与说明
```

具体要求：

- Nacos SDK 类型只能出现在基础设施适配层。路由、鉴权、负载均衡算法和请求上下文不依赖 Nacos 类型。
- 配置解析、服务目录和负载均衡应能脱离真实 Nacos 用普通单元测试验证。
- 不把 Nacos 回调、JSON 解析、订阅管理和负载均衡全部塞进 `GatewayConfiguration` 或 `GatewayConfigStore`。
- 不新增万能 `common` 包，不为只有一个实现且没有边界价值的内部组件机械抽接口；为隔离 Nacos SDK 而建立的适配边界应说明其价值。

## 测试要求

自动化测试不得依赖真实 Nacos、固定外部端口或公网。至少包含：

1. **配置解析**
   - 合法 JSON 能转换为完整候选；
   - 未知 `schemaVersion`、未知字段、重复字段、类型错误、超限内容被拒绝；
   - 错误信息和日志不包含完整 Key 哈希。

2. **配置监听**
   - 初始配置生成版本 `1`；
   - 内容变化后发布新版本；
   - 相同内容重复通知不生成新版本；
   - 非法内容保留旧快照且不消耗版本号；
   - 连续快速通知最终收敛到最后一份内容；
   - 监听回调不直接执行解析和发布；
   - 关闭后不再发布配置。

3. **启动模式**
   - Nacos 禁用时不创建客户端，静态配置正常工作；
   - Nacos 启用但配置不存在、非法或读取失败时启动失败；
   - 鉴权信息缺失时启动失败且不泄露凭据。

4. **服务目标与实例目录**
   - 静态 `http/https` 目标保持兼容；
   - 合法 `lb://service/base` 能解析，非法服务名、端口、查询参数和片段被拒绝；
   - 实例事件整表替换目录；
   - 不健康、禁用、权重非法和地址非法的实例不参与选择；
   - 配置新增或移除服务后，订阅集合正确协调；
   - 订阅失败保留上一次成功实例列表。

5. **负载均衡**
   - 等权重时轮询全部实例；
   - 不等权重时长周期比例接近权重且顺序平滑；
   - 并发选择不丢失或重复破坏状态；
   - 实例上下线和权重变化后只选择当前健康实例；
   - 无健康实例返回 `503 SERVICE_UNAVAILABLE`；
   - 选中实例连接失败仍返回 `502`，响应超时仍返回 `504`。

6. **回归与日志**
   - 现有转发、401、403、404、405、413、502、504 行为不回归；
   - 访问日志包含 `configVersion`、上游服务和实例标识；
   - 日志不包含 Nacos 密码、API Key 明文或完整哈希。

## 手动验证

使用 `deploy/nacos/` 的 Compose 启动 Nacos，并完成：

1. 发布包含 `lb://demo-provider` 路由的配置；
2. 启动网关和两个不同端口、不同权重的 `demo-provider` 实例；
3. 带有效 Key 多次请求，确认请求按权重分布到两个实例；
4. 停止一个 demo 实例，确认后续请求只到达剩余实例；
5. 修改 Nacos 中的路由或 Key 配置，确认不重启网关即可生效；
6. 发布一份非法配置，确认网关继续使用旧版本；
7. 再次发布相同配置，确认进程内版本不重复递增；
8. 停止全部 demo 实例，确认返回 `503 SERVICE_UNAVAILABLE`。

手动验证记录命令、关键日志和结果，但不得记录真实密码、Token 或 API Key。

## 文档更新

- 更新 `README.md`：当前状态、Nacos 启用方式、本地验证入口和未实现能力。
- 更新 `docs/config-reference.md`：Nacos 启动参数、JSON 配置格式、`lb://` 目标、503 错误和日志字段。
- 更新 `docs/architecture.md`：配置监听与去重、来源修订标识、订阅协调、实例目录、平滑加权轮询和失败保留策略。
- 在架构文档中用自己的话说明：
  - 为什么不直接使用 Spring Cloud Alibaba 的自动配置；
  - 为什么监听回调只入队、不直接发布；
  - 为什么相同内容不生成新版本；
  - 为什么无健康实例返回 503，而已选实例连接失败返回 502；
  - 为什么本任务不做失败重试和主动健康检查。

## 明确不做

- 不引入 Spring Cloud Alibaba、Sentinel、Redis、Dubbo 或 Kubernetes。
- 不实现配置中心管理端、配置发布 API、历史版本、审计和回滚。
- 不实现 SDK 注解扫描与自动注册；demo 只做最小可选注册。
- 不实现主动健康检查、失败实例摘除、熔断、重试和限流。
- 不实现灰度路由、一致性哈希或基于请求内容的负载均衡。
- 不提交真实 Nacos 密码、Token、API Key 或可用哈希。
- 不提交 Git，除非用户明确要求。

## 验收

依次运行并报告结果：

```bash
mvn test
git status --short
```

验收标准：

1. `mvn test` 全部通过，且不依赖真实 Nacos。
2. Nacos 配置变化能热更新，重复和非法内容不破坏当前版本。
3. `lb://` 路由能根据实例上下线和权重选择健康实例。
4. 无健康实例返回 503，已选实例的连接与超时错误仍为 502/504。
5. 静态路由和 Nacos 禁用模式保持兼容。
6. 本地 Compose 能完成配置热更新、双实例分流和单实例下线验证。
7. 文档能说明 Nacos 适配边界、版本去重、订阅协调和负载均衡取舍。
8. 汇报改动文件、测试结果、手动验证结果和未完成项。
