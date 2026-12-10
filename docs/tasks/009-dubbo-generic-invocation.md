# 任务 009：Dubbo 泛化调用

## 1. 背景与目标

任务 001～008 已完成并关闭 P0：ArgusGate 已具备 Netty HTTP 入口、动态路由、API Key 鉴权、Redis Lua 限流、Nacos 配置与服务发现、负载均衡、超时/重试/熔断、指标日志、健康检查和 Docker Compose 部署。

本任务进入 P1，实现 HTTP 到 Dubbo 的泛化调用：

```text
HTTP 请求
  -> 路由匹配 / 鉴权 / 限流
  -> 按 Dubbo 服务名从现有 ServiceDirectory 选择实例
  -> 有界业务线程池
  -> GenericService.$invoke(method, parameterTypes, args)
  -> JSON 响应
```

目标不是引入一整套 Dubbo 微服务框架，而是让同一网关同时治理 HTTP 与 Dubbo 两类下游，并证明以下能力：

- 网关不依赖下游接口 JAR，仅凭配置中的接口名、方法名和参数类型完成调用；
- Dubbo 调用复用现有鉴权、限流、负载均衡、实例健康、熔断、指标和访问日志；
- 同步阻塞的 Dubbo 调用不占用 Netty EventLoop；
- 参数转换、业务异常、RPC 故障、超时、取消和线程池过载都有确定行为；
- 配置热更新、实例下线和进程关闭时，Dubbo Reference 与线程池有明确生命周期。

## 2. 实施方式

1. 先列出拟创建和修改的文件，等待用户确认后再编码。
2. 建议拆为四个逻辑提交：
   - 路由模型、YAML/Nacos JSON 配置与严格校验；
   - Dubbo 参数转换、Reference 缓存、有界执行器与异常映射；
   - 容错编排接入、demo-provider Dubbo 服务与集成测试；
   - 配置、架构、部署和故障演练文档同步。
3. 除非用户明确要求，不由 Claude Code 自行提交或推送 Git。
4. 自动化测试不得依赖真实 Nacos、Redis、Prometheus、Docker、固定外部端口或公网；Dubbo 集成测试使用进程内 Provider 和随机端口。
5. 不改变已冻结的指标名称、标签、枚举、管理端点、健康语义和访问日志字段。配置快照只允许增加 Dubbo 目标的安全摘要字段。
6. 不做大规模包迁移，不提前实现 SDK 自动注册、配置中心、灰度路由或 LLM 网关。
7. 真实 Compose、服务器容器启动、Nacos 配置发布和实例注册演练需要用户当次明确批准；未批准或未执行的步骤必须如实记录，不能用本地集成测试冒充真实部署证据。

## 3. 关键设计决定

以下决定已经冻结，实施时不要重新发明另一套语义。如发现与 Dubbo 实际 API 冲突，先报告冲突和证据，再调整任务文档。

### 3.1 网关继续拥有服务选择与容错

本任务不使用 Dubbo 注册中心订阅、Dubbo Cluster 负载均衡或 Dubbo 自带重试。

原因：ArgusGate 已经有 Nacos 服务目录、平滑加权轮询、实例摘除、重试排除已尝试实例、熔断和指标口径。如果同时启用 Dubbo Cluster，会出现两套负载均衡、两套重试和无法对齐的实例健康状态。

因此：

- Dubbo Provider 作为普通命名服务实例注册到现有 Nacos 服务目录，实例端口为 Dubbo 协议端口；
- 网关按现有规则选择一个实例；
- 网关对该实例建立直连泛化 Reference；
- Dubbo Cluster 固定为 failfast，Dubbo 自带 retries 固定为 `0`；
- 是否重试、是否熔断、是否摘除实例，继续由 ArgusGate 决定。

文档必须记录这一取舍：本任务复用 Dubbo 协议与泛化调用，不复用 Dubbo 的注册发现和集群容错；后续若改用 Dubbo 原生发现，必须先重新定义与现有 ServiceDirectory、实例健康和指标的边界。

### 3.2 接口与方法只能来自路由配置

客户端不能通过路径、查询参数、请求头或请求体指定接口名、方法名、参数类型、group 或 version。

路由配置是唯一 allowlist。请求体只提供参数值。这样可以避免把网关变成任意 Dubbo 方法调用器。

### 3.3 同步泛化调用进入有界业务线程池

`GenericService.$invoke` 是同步阻塞调用，禁止在 Netty EventLoop、Nacos 回调线程或配置发布线程中执行。

Dubbo 调用必须进入独立、有界、可观测、可关闭的业务线程池。线程池满时快速失败，不无界排队，不回退到 EventLoop 执行。

### 3.4 第一版只支持非流式、单返回值方法

本任务不支持：

- Triple 协议；
- Dubbo 流式调用；
- 回调、Future 业务语义透传；
- 泛化实现 Provider；
- 任意 Java 对象反序列化；
- 客户端自带接口 JAR 或动态加载类。

## 4. 依赖与模块边界

- Java 17、Spring Boot 3.5.16 基线不变。
- Dubbo 使用 3.3.x 线，实施时固定一个确切补丁版本，禁止浮动版本。选择版本时必须核对 Java 17、Spring Boot 3.5、现有 Nacos Client 3.3.0 的依赖树冲突，并在提交说明中记录最终版本。
- 只有 `gateway-core` 与 `demo-provider` 可以依赖 Dubbo。
- `gateway-model`、`gateway-center`、`gateway-sdk` 不得依赖 Dubbo 类型。
- Dubbo 类型只能出现在 `gateway-core` 的 Dubbo 基础设施适配层和 `demo-provider` 的示例服务层，不得进入路由领域模型、过滤器、熔断状态机或指标接口。
- 不引入 Spring Cloud、Spring Cloud Alibaba、OpenFeign 或 Spring Cloud LoadBalancer。
- 优先使用 Dubbo 核心 API 做程序化 Reference/Service 配置，避免为单个泛化调用引入整套注解扫描和自动配置。若实施证明必须使用 Spring Boot Starter，必须在任务交付说明中解释它新增的自动配置、注册行为和关闭顺序，并关闭与本任务冲突的 Dubbo 注册中心/集群重试行为。
- 不提交真实凭据、真实生产接口清单或可直接使用的默认密钥。

## 5. 路由配置契约

### 5.1 目标二选一

每条路由必须且只能声明一种上游目标：

- 现有 `upstream-uri`：静态 HTTP(S) 或 `lb://` 服务目标；
- 新增 `dubbo`：Dubbo 泛化调用目标。

同时声明、两者都缺失、或 `dubbo` 为空对象时，初始配置启动失败，热更新被拒绝且旧快照与版本号不变。

现有只声明 `upstream-uri` 的 YAML 与 Nacos JSON 必须继续有效，`schemaVersion` 保持 `1`。

### 5.2 Dubbo 目标字段

YAML 示例：

```yaml
argusgate:
  routes:
    - route-id: demo-dubbo-echo
      path-pattern: /api/dubbo/echo
      methods: [POST]
      strip-prefix: 0
      auth-policy: API_KEY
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
        circuit-breaker:
          sliding-window-size: 20
          minimum-calls: 10
          failure-rate-threshold: 50
          wait-duration-in-open-state: 30s
          permitted-calls-in-half-open: 3
```

字段规则：

| 字段 | 必填 | 规则 |
|---|---|---|
| `service` | 是 | 现有服务目录中的服务名；字符规则与 `lb://` 服务名一致 |
| `interface` | 是 | 合法 Java 全限定接口名；不允许空白、通配符或客户端注入片段 |
| `method` | 是 | 合法 Java 方法名；不允许 `$invoke` 等泛化入口自身方法 |
| `parameter-types` | 是 | 字符串数组，可为空数组表示无参方法；顺序即参数顺序 |
| `group` | 否 | 省略等价于空字符串；显式 `null` 非法 |
| `version` | 否 | 省略等价于空字符串；显式 `null` 非法 |
| `idempotent` | 否 | 省略等价于 `false`；只有显式 `true` 才允许进入现有重试判断 |

Nacos JSON 使用相同 kebab-case 字段名。YAML 与 JSON 都执行严格校验：未知字段、重复字段、缺失必填字段、类型错误、字段别名和越界值全部拒绝；错误只报告字段位置与安全原因，不回显完整配置。

### 5.3 与现有策略的关系

- `auth-policy`、`rate-limit` 的语义不变。
- `strip-prefix` 对 Dubbo 路由不参与目标路径拼接；为避免误解，Dubbo 路由的 `strip-prefix` 必须为 `0` 或省略，非零值拒绝配置。
- Dubbo 路由要求启用现有 Nacos 服务发现。Nacos 关闭时，任何 Dubbo 路由都会使初始配置启动失败、热更新被拒绝，行为与现有 `lb://` 一致。
- `resilience.timeout` 表示单次 Dubbo 尝试时限；省略时使用全局 `argusgate.upstream.response-timeout`。
- Dubbo 路由只有同时满足以下条件才可重试：
  - 路由声明了 `resilience.retry`；
  - HTTP 方法属于现有可重试集合 `GET`、`HEAD`、`OPTIONS`；
  - `dubbo.idempotent=true`。
- 配置了 retry 但 `idempotent=false` 时不拒绝整份配置，但运行时不得重试，并在配置文档中明确说明。字节可重发不等于 Dubbo 方法可安全执行两次。
- 熔断、实例健康、总时限、退避和取消语义复用任务 007 已冻结规则。

## 6. HTTP 请求与参数转换

### 6.1 请求体格式

Dubbo 路由的请求体必须是 JSON 数组，数组元素与 `parameter-types` 一一对应。

例如：

```http
POST /api/dubbo/echo
Content-Type: application/json

["hello"]
```

规则：

- `parameter-types` 为空时，请求体必须为空或 `[]`；
- 参数个数不一致返回 `400 BAD_REQUEST`，不选择实例、不调用 Dubbo；
- 请求体不是 JSON 数组、JSON 非法或 `Content-Type` 不是 JSON 时返回 `400 BAD_REQUEST`；
- 查询参数不参与 Dubbo 参数绑定，避免同一参数出现两个来源；
- 请求体大小继续受现有 `max-request-size` 限制；
- 参数转换失败不消耗重试次数、不记录熔断失败、不记录实例失败。

### 6.2 支持的参数类型

第一版只支持以下类型：

- `boolean` / `java.lang.Boolean`
- `byte` / `java.lang.Byte`
- `short` / `java.lang.Short`
- `int` / `java.lang.Integer`
- `long` / `java.lang.Long`
- `float` / `java.lang.Float`
- `double` / `java.lang.Double`
- `java.math.BigDecimal`
- `java.lang.String`
- `java.util.List`
- `java.util.Map`
- 以 Map 形式表示的 POJO 参数，Map 必须包含字符串键 `class`，且其值必须与配置声明的参数类型一致

转换要求：

- 数值必须做范围校验，禁止静默截断或溢出；
- 字符串不得被隐式解析成数字或布尔值；
- 基本类型参数不接受 JSON `null`，包装类型和引用类型可以接受 `null`；
- `List`、`Map` 必须深拷贝为不可变或与请求解析结果隔离的结构，避免重试时共享可变参数；
- POJO Map 只做结构校验和深拷贝，不在网关内按客户端提供的类名反射加载或实例化任意类；
- 不支持的参数类型在配置编译阶段拒绝，不能等到请求到达后才失败；
- 参数值、完整请求体和 POJO 内容不得写入日志或指标标签。

### 6.3 上下文传递

Dubbo 调用只允许传递以下网关可信上下文：

- `traceId`
- 认证成功后的 `apiKeyId`
- 认证成功后的 `owner`

禁止传递原始 `X-API-Key`、Authorization、客户端伪造的身份头或任意客户端请求头。公开路由不设置身份上下文。

上下文必须按单次尝试隔离；重试、并发请求和线程池复用不得串话。调用结束后必须清理 Dubbo 上下文，避免线程池线程残留上一请求身份。

## 7. 响应与异常映射

### 7.1 成功响应

- Dubbo 返回值统一序列化为 JSON，HTTP 状态码为 `200`；
- 返回 `null` 或 `void` 方法成功时，响应体为 JSON `null`；
- 响应 `Content-Type` 为 `application/json`；
- 序列化结果超过 1 MiB 时返回 `502 BAD_GATEWAY`，不把超大结果完整写回客户端；
- 返回值中的 Map、List、基本类型、字符串和 POJO Map 按 Jackson 规则序列化；
- 序列化失败返回 `502 BAD_GATEWAY`，日志只记录安全错误类别，不记录返回值内容。

### 7.2 失败映射

| 场景 | HTTP 状态 | code | 是否重试 | 熔断/实例健康 |
|---|---:|---|---|---|
| 参数个数、类型或 JSON 格式错误 | 400 | `BAD_REQUEST` | 否 | 不记录 |
| 服务目录无可选实例 | 503 | `SERVICE_UNAVAILABLE` | 否 | 不记录熔断失败 |
| 线程池队列已满 | 503 | `SERVICE_UNAVAILABLE` | 否 | 不记录下游失败 |
| 连接失败、Provider 不可达 | 502 | `BAD_GATEWAY` | 满足幂等条件时可重试 | 记录失败 |
| 接口、方法或参数签名不存在 | 502 | `BAD_GATEWAY` | 否 | 记录失败 |
| Provider 业务异常 | 502 | `BAD_GATEWAY` | 否 | 记录失败 |
| Dubbo 调用超时 | 504 | `GATEWAY_TIMEOUT` | 满足幂等条件时可重试 | 记录失败 |
| 熔断打开或半开许可已满 | 503 | `CIRCUIT_OPEN` | 否 | 按现有规则 |
| 客户端取消 | 无响应 | 无 | 否 | 不记录下游失败 |

补充规则：

- Provider 业务异常的类名、消息和堆栈不得直接返回客户端，也不得完整写入访问日志；只记录安全类别，避免泄露内部实现和敏感数据。
- 接口或方法不存在属于配置与部署不一致，不能伪装成客户端 404。
- 线程池过载是网关自身容量问题，不能记成下游实例失败，也不能触发实例摘除。
- 同一逻辑请求仍只记录一次熔断结果；中间尝试只进入实例健康与尝试指标。

## 8. Reference 缓存与生命周期

Dubbo Reference 是重量级对象，必须缓存复用，不能每请求创建。

缓存键至少包含：

```text
service + interface + group + version + instance host + instance port + attempt timeout
```

要求：

- 缓存有明确上限，启动配置可调；达到上限时不得无界增长。淘汰策略必须先关闭被淘汰 Reference，再移除缓存条目。
- 同一缓存键并发首次访问时只创建一个 Reference，其他请求等待同一创建结果或快速失败，不能重复创建后泄漏。
- Reference 创建失败不缓存失败结果，后续请求可以重新尝试；失败原因映射为 `502 BAD_GATEWAY`。
- 配置热更新删除 Dubbo 路由、修改接口/方法/group/version，或服务实例从目录消失后，对应 Reference 必须最终关闭；关闭动作不得阻塞配置发布线程或 Nacos 回调线程。
- 在途请求已经取得的 Reference 被关闭时，结果只能是成功、确定失败或取消之一，不能让请求永久挂起，也不能把迟到结果覆盖已返回响应。
- 进程关闭顺序：先让 readiness 非 UP 并停止接受新业务连接，再等待在途请求至现有优雅关闭时限，随后取消剩余 Dubbo Future、关闭 Reference 缓存和业务线程池，最后关闭 Nacos、Redis 与 Netty 资源。
- 关闭操作幂等；关闭后不得重新创建 Reference、线程池或 Dubbo 客户端。
- 缓存命中、创建、淘汰和关闭不得把接口名、方法名、实例地址写入指标标签。

## 9. 有界业务线程池

新增启动配置 `argusgate.dubbo`，不随路由配置热更新：

| 配置项 | 默认值 | 范围 / 说明 |
|---|---:|---|
| `enabled` | `true` | 是否创建 Dubbo 执行基础设施；关闭时任何 Dubbo 路由都拒绝配置 |
| `core-threads` | `8` | `1`～`256` |
| `max-threads` | `32` | 不小于 core，且不超过 `512` |
| `queue-capacity` | `128` | `0`～`10000`；`0` 表示不排队 |
| `max-references` | `256` | `1`～`10000` |
| `connect-timeout` | `2s` | `1ms`～`30s` |

要求：

- 线程名可识别，例如 `argusgate-dubbo-*`；
- 线程池拒绝时立即返回 `503 SERVICE_UNAVAILABLE`，不排队等待、不在 EventLoop 补执行；
- 单次尝试同时受路由 timeout、总时限剩余预算和 Dubbo 自身 timeout 约束；
- Future 超时或客户端取消后，迟到结果必须丢弃；即使底层阻塞调用暂时不能中断，也不能阻塞 EventLoop 或其他请求的响应写回；
- 线程池关闭有界等待，超时后强制中断并记录安全日志；
- 配置非法时启动失败，错误不回显凭据或完整配置。

## 10. demo-provider Dubbo 示例

`demo-provider` 增加一个仅供演示和集成测试的 Dubbo 服务。接口定义只存在于 `demo-provider`，`gateway-core` 不得编译依赖该接口。

示例接口至少包含：

- `echo(String)`：返回可验证的确定结果；
- `add(int, int)`：验证基本类型转换；
- `fail()`：抛出业务异常；
- `delay(long)`：验证超时与取消。

要求：

- Dubbo 协议端口可配置，测试使用随机端口，Compose 使用固定容器内端口；
- Provider 启用 Dubbo 时，以独立服务名注册到现有 Nacos 服务目录，实例端口为 Dubbo 协议端口；不得与 HTTP `demo-provider` 实例混在同一服务名下；
- 注册元数据至少能区分协议为 Dubbo，避免 HTTP 路由误选 Dubbo 端口、Dubbo 路由误选 HTTP 端口；
- Dubbo 路由选择实例时只接受协议匹配的实例；协议不匹配的实例不参与选择，也不记为下游失败；
- Provider 关闭时先注销实例，再关闭 Dubbo Service；
- 示例服务不包含真实业务数据，不提供任意类加载、任意方法反射或脚本执行能力。

如果现有 `UpstreamInstance` 尚无协议元数据，本任务可以增加最小元数据字段，但必须保持 HTTP 服务发现、实例健康、指标和日志契约不变，并为旧实例数据定义明确的兼容规则。

## 11. 可观测性与配置快照

- 逻辑请求指标仍只记录一次；每次真实 Dubbo 尝试记录一次 upstream attempt；真正重新发起尝试时记录 retry。
- 不新增以接口名、方法名、group、version、实例地址为标签的指标。
- 访问日志继续使用现有字段：`upstreamService` 为 Dubbo 服务名，`upstreamInstance` 为最后一次实际尝试的实例稳定标识，`upstreamAttempts` 为真实尝试数。
- 参数错误、线程池过载、无实例和熔断拒绝的 `upstreamAttempts` 必须与实际调用次数一致。
- `/actuator/configsnapshot` 可以增加 Dubbo 目标的安全摘要，例如目标类型、服务名、接口名和方法名；不得输出参数值、凭据、完整实例列表或完整配置。
- 健康检查不主动调用 Dubbo Provider。没有 Dubbo Provider 实例时，readiness 仍按现有规则判断；单个 Dubbo 服务无实例只影响对应路由请求，不把整个网关打成非就绪。
- 日志不得记录请求参数、返回值、业务异常消息、原始 API Key 或完整 Dubbo URL。

## 12. 结构影响说明

按任务 008.2 的复杂度护栏，本任务结构影响如下：

- 新增状态所有者：
  - Dubbo Reference 缓存：拥有 Reference 创建、复用、淘汰和关闭；
  - Dubbo 业务线程池：拥有阻塞调用执行、拒绝和关闭；
  - 如需协议元数据，实例协议信息仍由现有服务目录拥有，不新建第二套服务目录。
- 新增外部客户端：Dubbo 泛化调用客户端。Dubbo 类型只进入基础设施适配层。
- 新增锁与并发协调：Reference 缓存的单飞创建、淘汰和关闭线性化；不得把锁协议塞进 `GatewayConfigStore` 或熔断状态机。
- 预计修改的职责：
  - `gateway-model` 路由模型增加 Dubbo 目标值对象，只表达配置契约，不依赖 Dubbo；
  - 配置解析与编译层增加 Dubbo 目标严格校验；
  - `invoker` 包内区分 HTTP 调用与 Dubbo 调用，容错编排继续只负责超时、重试、熔断和实例选择顺序；
  - Spring 装配类只组装 Dubbo 执行器、Reference 缓存和生命周期，不承载参数转换或异常映射规则。
- 停止线判断：
  - `ResilientUpstreamExecutor` 已承担容错编排，若同时塞入 Dubbo 参数转换、Reference 缓存和异常分类，将触发拆分停止线；本任务必须把协议适配拆到独立类型；
  - `GatewayConfigStore` 不得新增 Dubbo 客户端、Reference 缓存或线程池职责；
  - 不新建通用事件总线，不做大规模包迁移。
- 保持不变的外部契约：
  - 现有 HTTP 路由配置与转发行为；
  - 指标名称、标签和枚举；
  - 访问日志字段；
  - 健康与管理端点语义；
  - Nacos JSON `schemaVersion=1`。

### 12.1 本次实施边界细化

- 协议适配采用 `UpstreamInvoker`：先准备参数，再接纳执行，只有适配器声明实际开始尝试时才记录 attempts、最后实例及 retry。安全失败结果分别表达下游失败与重试资格；不向领域层传播 Dubbo 类型。
- Reference 创建/复用/关闭由缓存拥有；业务任务与有界池由执行器拥有；配置/实例派生的失效状态与监听句柄由 Reference 生命周期协调器拥有；三者不合并为万能 runtime。
- 目录实例变化增加窄的多订阅 `onInstancesChanged` 边界，保留既有单槽指标 observer。订阅登记与变更登记由目录生命周期锁协调，注册后提供一次初始唤醒；通知不携带可能迟到的实例列表，消费者始终重读权威目录。通知在锁外执行，回调只合并清理工作，异常逐个隔离；注销幂等，已取得的在途回调允许完成，消费者关闭标志阻止后续任务与资源重建。
- 配置变化复用 `onPublish`，不修改 `GatewayConfigStore` 职责。实例协议复用已有 `scheme`，缺省仍为 HTTP；协议过滤同时作用于普通选择与恢复探测。
- Netty 停止接受/排空和最终 transport 释放分阶段执行；新增窄的关闭生命周期只协调顺序，不承担协议、并发状态或指标规则。
- 本次固定 Dubbo `3.3.7`（Maven Central 元数据核对），最终以依赖树、Java 17 编译及进程内随机端口测试核验兼容性；不引入 Starter 或 Dubbo 注册发现。

### 12.2 审查后收敛（P1）

- 序列化失败、1 MiB 上限和序列化后的截止时间属于网关侧失败，`downstreamFailure=false`，不进入实例健康与熔断失败计数；RPC、连接、业务与签名失败仍按第 7 节记账。
- Reference 淘汰/退役在缓存锁内只摘除条目并计入 `closing`，实际 `close` 在锁外执行；`entries + closing` 维持上限，替代创建等待被淘汰 Reference 关闭完成，慢销毁不再阻塞其他 key 的 `get`。生命周期 worker 仍唯一负责退役扫描。
- 客户端连接超时使用 `RpcException -> RemotingException(cause=null)` 的直接 cause 形状分类为 `CONNECT_TIMEOUT` 可重试；provider 签名错误经 `ExecutionException` 包装、连接拒绝带 Netty/IO cause，均保持原有分类，不读取 provider 文本。
- Reference 缓存键收敛为 service + interface + group + version + host + port + attempt timeout，移除 method。Reference 是接口级对象；method 仍受路由 allowlist 与 `$invoke` 参数约束，但仅修改 method 不重建 Reference。

## 13. 自动化测试

至少覆盖以下场景：

### 配置与模型

- 现有 HTTP YAML/JSON 配置继续有效；
- Dubbo YAML/JSON 配置可编译并进入同一快照；
- `upstream-uri` 与 `dubbo` 同时声明或同时缺失时拒绝；
- 未知字段、重复字段、字段别名、显式 `null`、非法接口名、非法方法名、不支持的参数类型被拒绝；
- Nacos 关闭或 Dubbo 基础设施关闭时，Dubbo 路由被拒绝且旧快照不变；
- Dubbo 路由 `strip-prefix` 非零被拒绝；
- 热更新修改或删除 Dubbo 路由后，新请求使用新快照，在途请求保持旧快照。

### 参数转换

- 无参、字符串、基本类型、包装类型、BigDecimal、List、Map、POJO Map；
- 参数个数不一致、JSON 非数组、字符串冒充数字、数值溢出、基本类型 `null`；
- POJO Map 的 `class` 与配置不一致；
- 参数转换失败不选实例、不调用 Dubbo、不记熔断和实例失败；
- 重试时参数深拷贝，第一次尝试修改参数不污染第二次尝试。

### 调用与异常

- 进程内 Dubbo Provider 随机端口集成测试：`echo`、`add` 成功；
- 业务异常、接口不存在、方法不存在、Provider 不可达映射为 `502`；
- Provider 延迟超过单次时限映射为 `504`；
- 无可选实例、协议不匹配实例、线程池队列已满映射为 `503`；
- 返回 `null`、void、Map、List 和超大结果；
- 客户端取消后迟到结果不覆盖响应、不记下游失败；
- Dubbo 调用不在 Netty EventLoop 线程执行。

### 容错与生命周期

- `idempotent=false` 时即使配置 retry 也不重试；
- `idempotent=true` 且 HTTP 方法可重试时，连接失败或超时可重试并排除已尝试实例；
- 熔断按逻辑请求记录一次，中间尝试只记实例健康；
- 同一 Reference 并发首次访问只创建一个实例；
- Reference 缓存达到上限时淘汰并关闭旧 Reference；
- 配置删除路由、实例下线和进程关闭后 Reference 与线程池被关闭，重复关闭安全；
- 关闭后新请求不能重新创建 Reference 或线程池。

### 契约回归

- HTTP 转发、鉴权、限流、Nacos 发现、Redis 限流、熔断、指标、日志、健康、配置快照和优雅关闭回归通过；
- Prometheus 文本不新增高基数 Dubbo 标签；
- 访问日志不包含参数值、返回值、业务异常消息或原始 API Key；
- 任务 001～008 相关回归测试全部通过。

## 14. 文档与演练

必须同步更新：

- `README.md`：说明网关同时支持 HTTP 与 Dubbo 下游，并给出最小调用示例；
- `docs/roadmap.md`：任务 009 完成状态与后续任务顺序；
- `docs/architecture.md`：Dubbo 调用链、线程模型、Reference 生命周期，以及不使用 Dubbo Cluster 的取舍；
- `docs/config-reference.md`：Dubbo 路由字段、YAML/JSON 示例、参数格式、异常映射和线程池配置；
- `docs/observability.md`：仅在配置快照摘要或错误类别需要补充时更新，不改变冻结指标契约；
- `deploy/` 相关说明：Dubbo Provider 端口、服务名和本地演练步骤。

真实演练在用户批准后至少验证：

1. Compose 中网关、Nacos、Redis、Prometheus、HTTP demo 与 Dubbo demo 正常启动；
2. 通过网关调用 Dubbo `echo` 与 `add` 成功；
3. 参数错误返回 400，业务异常返回 502，延迟超时返回 504；
4. 停止一个 Dubbo Provider 后请求切到剩余实例或返回确定错误；
5. 热更新删除或修改 Dubbo 路由后新请求行为符合新快照；
6. 网关优雅停止后端口释放，项目容器、网络和卷按演练范围清理。

未获批准或未执行真实演练时，文档必须明确写明未执行，不能宣称已完成真实部署验证。

## 15. 明确不做

- SDK 自动注册与注解扫描；
- 配置中心发布、审计和回滚；
- 灰度路由；
- LLM 路由、Token 配额、成本计量和 SSE；
- Triple、Dubbo 流式调用和回调；
- Dubbo 注册中心订阅、Dubbo Cluster 负载均衡和 Dubbo 自带重试；
- 任意接口、任意方法或任意类名的客户端动态调用；
- 管理端前端、Kubernetes、WebSocket；
- 大规模包迁移或无关重构。

## 16. 验收标准

- 同一网关可同时转发 HTTP 与 Dubbo 下游，现有 HTTP 行为不回归；
- 网关不依赖 demo Dubbo 接口 JAR，泛化调用只由路由配置决定；
- Dubbo 调用复用鉴权、限流、服务选择、实例健康、熔断、指标和访问日志；
- 同步 Dubbo 调用只在有界业务线程池执行，EventLoop 不被阻塞；
- 参数转换、业务异常、RPC 故障、超时、无实例、线程池过载和取消都有确定映射与测试；
- Reference 缓存有界、单飞创建、可淘汰、可关闭，配置更新和进程关闭不泄漏；
- 配置快照、日志和指标不泄露参数、返回值、凭据或高基数标签；
- 文档记录 Dubbo 版本、配置契约、线程模型和不使用 Dubbo Cluster 的取舍；
- 全量 `mvn test` 通过，提交说明记录实际测试总数；
- `git diff --check` 通过；
- 真实 Compose 演练状态如实记录；未执行时任务只能标记为代码与本地集成测试完成，不能宣称真实部署已验证。
