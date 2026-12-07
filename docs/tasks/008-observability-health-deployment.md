# 任务 008：指标、健康检查与部署

## 1. 背景与目标

任务 001～007 已完成网关核心链路：Netty HTTP 入口、动态路由、API Key 鉴权、Nacos 配置与服务发现、Redis Lua 限流、负载均衡、超时、重试、熔断和实例被动健康治理。

本任务完成 P0 的可观测性与部署闭环，并冻结供 ArgusTriage 002B 使用的遥测契约。完成后应能回答：

- 网关进程是否存活、是否就绪、当前实际加载了哪一版配置；
- 每条路由的请求量、状态分布、错误类型和延迟如何；
- 限流、重试、熔断、实例摘除和配置更新是否发生、发生多少次；
- Nacos、Redis 依赖是正常、降级还是不可用；
- 如何在 Linux / Docker Compose 中可重复启动网关、demo、Nacos、Redis 和 Prometheus；
- 故障发生时如何用指标、健康端点、配置快照和访问日志定位，而不是只看异常堆栈。

本任务的深度不在于堆指标数量，而在于指标语义、低基数标签、健康状态判定、管理面安全边界、生命周期和真实部署验证。

## 2. 实施前置与协作方式

1. 先列出拟创建和修改的文件，等待用户确认后再编码。
2. 按可独立审查的逻辑拆分提交，建议顺序：
   - 管理面与健康检查；
   - 指标模型与埋点；
   - 配置快照只读契约与日志契约；
   - Docker / Compose / Prometheus 部署；
   - 文档与真实演练记录。
3. 不把全部改动塞入一个超大提交。
4. 除非用户明确要求，不由 Claude Code 自行提交或推送 Git。
5. 自动化测试不得依赖真实 Nacos、Redis、Prometheus、Docker、固定外部端口或公网。
6. 真实 Compose 演练涉及容器、配置发布和实例注册写操作时，必须先取得用户当次明确批准；未批准的步骤如实记录为未完成，不能用预期结果冒充实测。

## 3. 技术基线与范围边界

- Java 17、Spring Boot 3.5.16 保持不变。
- `gateway-core` 引入 `spring-boot-starter-web`、Spring Boot Actuator 与 Micrometer Prometheus registry。内嵌 Tomcat 只承载管理面：`server.port=-1` 禁用主 Web 服务器，管理面监听 `127.0.0.1:18081`；不得把业务流量改造成 Spring MVC / WebFlux 网关。
- Netty 仍是业务流量入口；过滤器链、路由、鉴权、限流和容错语义不变。
- `gateway-model` 不依赖 Actuator、Micrometer、Netty、Nacos 或 Redis。
- 指标埋点通过窄边界进入核心链路，不能把 Micrometer 类型散布到路由、熔断状态机、限流策略等领域规则中。
- 不引入 Spring Cloud Gateway、Sentinel、Resilience4j、OpenTelemetry Collector、Grafana、Kubernetes 或完整管理后台。
- 不提前实现 Dubbo、SDK 自动注册、配置中心、灰度路由或 LLM 网关。
- 不提交真实密码、Token、API Key、可用哈希或生产地址。

## 4. 管理面

### 4.1 独立管理端口

- 业务端口继续使用现有网关端口，默认 `8080`。
- 管理面使用独立端口，默认 `18081`，通过启动配置可调整。
- 管理面默认只绑定 `127.0.0.1`；Docker Compose 中如需让 Prometheus 容器抓取，可在容器网络内绑定 `0.0.0.0`，但宿主机端口只能映射到 `127.0.0.1`。
- 管理端点不得通过业务路由转发，也不得因为路由配置把 `/actuator/**` 暴露给普通业务调用方。
- 只暴露完成本任务所需的端点：
  - `GET /actuator/health`
  - `GET /actuator/health/liveness`
  - `GET /actuator/health/readiness`
  - `GET /actuator/prometheus`
  - `GET /actuator/configsnapshot`，见第 7 节。
- 明确关闭或不暴露 `env`、`configprops`、`beans`、`loggers`、`heapdump`、`threaddump`、`mappings` 等敏感或无关端点。
- 管理面当前不新增账号体系；文档必须明确它依赖本机或受控内网边界，不能直接暴露公网。不得把“无鉴权但端口不同”描述成完整安全方案。
- 管理端口被占用、配置非法或绑定失败时启动应失败并给出安全错误，不回显凭据。

### 4.2 健康状态语义

区分 liveness 与 readiness：

#### Liveness

- 只表示进程和核心事件循环仍能工作。
- Nacos、Redis 或下游故障不得让 liveness 失败，避免依赖故障触发无意义重启。
- 进程正在关闭或核心服务器已停止时，liveness 不再报告正常。

#### Readiness

- 只有在以下条件满足时才报告就绪：
  - 初始配置快照已成功编译并发布；
  - Netty 业务服务器已开始接受连接；
  - 启用 Nacos 时，初始配置已从服务端成功读取，所需服务订阅已建立或已完成首次同步尝试并有明确状态；
  - 启用 Redis 限流时，启动连通性检查已成功；
  - 进程未进入关闭流程。
- 运行期 Nacos 断连但仍保留旧配置和旧实例目录时，网关仍可服务，readiness 保持 `UP`，但组件详情必须标记为降级，并记录最后成功同步时间或等价新鲜度信息。
- 运行期 Redis 断连时：
  - `FAIL_OPEN` 下网关仍可服务，readiness 保持 `UP` 并标记限流依赖降级；
  - `FAIL_CLOSED` 下受限流保护的路由不可用，但无限流路由仍可服务；readiness 仍以“进程能否接受并处理请求”为准保持 `UP` 并标记降级，不因单个依赖故障把全部流量摘除。
- 初始配置未加载、业务服务器未启动或正在关闭时 readiness 必须为非 `UP`。
- 健康详情只包含组件状态、是否启用、降级原因类别和最后成功时间等安全信息；不包含密码、Token、API Key、完整连接串、实例列表或完整配置。
- 健康检查本身不得发起无界网络调用，不得因频繁探活放大 Nacos、Redis 或下游压力。依赖状态应来自已有连接、订阅和检查结果的缓存状态。

## 5. 指标契约

指标名称、类型、标签和语义在本任务冻结。后续 ArgusTriage 002B 以本节和 `docs/observability.md` 为准，不再猜测指标名。

### 5.1 标签与基数规则

- 允许的低基数标签：`route`、`method`、`status`、`error_code`、`outcome`、`dimension`、`service`、`state`、`from_state`、`to_state`、`reason`、`source`、`result`。
- 禁止标签：原始路径、查询参数、traceId、API Key、owner、客户端 IP、实例 ID、完整上游 URL、配置修订摘要、请求头和响应体。
- 未匹配路由统一使用 `route="unmatched"`；不得用原始路径填充。
- HTTP method 只保留常见方法，异常或未知方法归一为 `OTHER`。
- `status` 使用三位状态码字符串；取消等没有最终 HTTP 响应的情况使用明确的 `outcome="cancelled"`，不得伪造状态码。
- 路由或服务被删除后，应清理或停止更新对应 gauge，避免陈旧状态长期冒充当前状态；counter 历史序列可以保留到进程重启，但文档要说明。
- 指标记录失败不得改变业务响应，不得把指标系统异常抛回请求热路径。

### 5.2 请求指标

至少提供：

| Micrometer 名称 | Prometheus 名称 | 类型 | 标签 | 语义 |
|---|---|---|---|---|
| `argusgate.http.requests` | `argusgate_http_requests_total` | Counter | `route`, `method`, `status`, `error_code`, `outcome` | 逻辑请求最终结果；重试多次只记一次 |
| `argusgate.http.request.duration` | `argusgate_http_request_duration_seconds` | Timer / Histogram | `route`, `method`, `status`, `outcome` | 逻辑请求总耗时，包含重试和退避 |
| `argusgate.http.upstream.attempts` | `argusgate_http_upstream_attempts_total` | Counter | `route`, `result` | 实际尝试上游的次数 |
| `argusgate.http.upstream.duration` | `argusgate_http_upstream_duration_seconds` | Timer / Histogram | `route`, `result` | 单次上游尝试耗时 |
| `argusgate.http.retries` | `argusgate_http_retries_total` | Counter | `route`, `reason` | 实际发生的重试次数，不含首次尝试 |

要求：

- 401、403、404、405、413、429、502、503、504 和取消都有确定记录口径。
- 逻辑请求 `outcome` 固定为 `success`、`failure`、`cancelled`：最终状态码小于 400 为 `success`，大于等于 400 为 `failure`；取消时 `outcome="cancelled"`、`status="-"`，不伪造 HTTP 状态码。
- 单次上游尝试 `result` 固定为 `success`、`failure`、`cancelled`：收到状态码小于 500 的响应为 `success`；5xx、连接失败、连接超时、响应超时或内部失败为 `failure`；尝试被取消为 `cancelled`。
- 重试 `reason` 固定为 `status_502`、`status_503`、`status_504`、`connect_failure`、`connect_timeout`、`response_timeout`，不得把异常类名或原始错误文本写入标签。
- `error_code` 对下游自身错误使用 `none`，不把下游响应体当错误码；取消使用固定值 `CANCELLED`。
- Timer 必须能计算 p50、p95、p99；使用 Prometheus histogram bucket 或等价可聚合分位数方案，并在文档中给出查询示例。不能只提供不可跨实例聚合的本地 percentile 后宣称可做全局 p95。
- 请求指标与访问日志中的 `upstreamAttempts`、最终状态和错误码口径一致。

### 5.3 限流、熔断与实例健康指标

至少提供：

| Micrometer 名称 | Prometheus 名称 | 类型 | 标签 | 语义 |
|---|---|---|---|---|
| `argusgate.rate.limit.decisions` | `argusgate_rate_limit_decisions_total` | Counter | `route`, `dimension`, `outcome` | `allowed`、`rejected`、`degraded` 等限流判断 |
| `argusgate.circuit.state` | `argusgate_circuit_state` | Gauge | `route`, `state` | 当前熔断状态，当前状态为 1，其余为 0 |
| `argusgate.circuit.transitions` | `argusgate_circuit_transitions_total` | Counter | `route`, `from_state`, `to_state`, `reason` | 熔断状态转换 |
| `argusgate.circuit.rejections` | `argusgate_circuit_rejections_total` | Counter | `route`, `state` | 熔断打开或半开许可耗尽导致的拒绝 |
| `argusgate.instance.health.events` | `argusgate_instance_health_events_total` | Counter | `service`, `event`, `reason` | 实例摘除、恢复探测失败、恢复成功 |
| `argusgate.service.instances` | `argusgate_service_instances` | Gauge | `service`, `state` | 当前目录中可选、被摘除等状态的实例数量 |

要求：

- 限流未配置的请求不伪造限流判断指标。
- 熔断未启用的路由不伪造熔断状态。
- 实例指标不使用实例 ID 标签；具体实例定位依靠访问日志和健康事件日志。
- 状态 gauge 在路由删除、熔断禁用、服务取消订阅后必须清理或归零。

### 5.4 配置与依赖指标

至少提供：

| Micrometer 名称 | Prometheus 名称 | 类型 | 标签 | 语义 |
|---|---|---|---|---|
| `argusgate.config.version` | `argusgate_config_version` | Gauge | `source` | 当前进程实际加载的配置版本 |
| `argusgate.config.routes` | `argusgate_config_routes` | Gauge | 无 | 当前快照路由数量 |
| `argusgate.config.api.keys` | `argusgate_config_api_keys` | Gauge | 无 | 当前快照 API Key 数量，不暴露 Key 内容 |
| `argusgate.config.updates` | `argusgate_config_updates_total` | Counter | `source`, `result` | 配置更新成功或失败 |
| `argusgate.config.last.success.timestamp` | `argusgate_config_last_success_timestamp_seconds` | Gauge | `source` | 最近一次成功加载配置的 Unix 秒 |
| `argusgate.dependency.state` | `argusgate_dependency_state` | Gauge | `dependency`, `state` | Nacos 配置、Nacos 发现、Redis 等依赖的当前状态 |
| `argusgate.dependency.events` | `argusgate_dependency_events_total` | Counter | `dependency`, `event`, `result` | 依赖断连、恢复、订阅失败、重试等事件 |

要求：

- `configVersion` 是进程内单调版本，重启后可重置；不得把它描述成全局配置版本。
- `sourceRevision` 不做指标标签，只通过配置快照端点和日志提供。
- 未启用的依赖不报告为故障；使用明确的禁用状态或不创建对应序列，并在文档中固定口径。
- JVM、进程、GC、线程等基础指标可由 Micrometer / Actuator 提供，但不得替代上述业务指标。

## 6. 访问日志契约

- 保持现有单行 `key=value` 访问日志，不在本任务无理由改成另一套格式，避免破坏 ArgusTriage 002A 已规划的日志聚合。
- 在 `docs/observability.md` 冻结字段清单、字段顺序、类型、缺失值和枚举：
  - 时间戳；
  - `traceId`；
  - `method`；
  - 不含查询参数的 `path`；
  - `routeId`；
  - `status`；
  - `durationMs`；
  - `apiKeyId`；
  - `errorCode`；
  - `configVersion`；
  - `upstreamService`；
  - `upstreamInstance`；
  - `upstreamAttempts`；
  - `rateLimitOutcome`；
  - `rateLimitDimension`；
  - `rateLimitRemaining`；
  - `circuitState`；
  - `circuitOutcome`。
- 如当前字段名与上表不完全一致，以代码实际字段为准完成文档冻结；如需改名，必须同步测试和文档，并说明兼容影响。
- 缺失值统一使用 `-`；枚举大小写固定；路径和标识符必须保证单行可解析，不能让换行或空格破坏日志结构。
- 日志继续禁止记录查询参数、请求体、响应体、API Key、Authorization、完整哈希、Redis Key、完整上游 URL 和凭据。
- 文档说明日志输出位置、容器日志查看方式、轮转责任边界；本任务不引入日志采集平台。

## 7. 配置快照只读契约

提供只读管理端点，让 ArgusTriage 能区分“Nacos 期望配置”和“网关进程实际加载配置”。

使用独立只读 Actuator 端点 `GET /actuator/configsnapshot`，不复用 `/actuator/info`，避免与 build、git 等 InfoContributor 的顶层字段合并后产生结构漂移。路径和 JSON 结构在 `docs/observability.md` 冻结。

响应至少包含：

```json
{
  "configVersion": 3,
  "source": "NACOS",
  "sourceRevision": "2e57d905b1f0",
  "loadedAt": "2026-12-07T12:00:00+08:00",
  "routeCount": 4,
  "apiKeyCount": 1,
  "routes": [
    {
      "routeId": "demo-http",
      "authPolicy": "API_KEY",
      "targetKind": "SERVICE",
      "serviceName": "demo-provider",
      "rateLimitEnabled": true,
      "resilienceEnabled": true
    }
  ]
}
```

要求：

- `loadedAt` 使用带时区的 ISO-8601 时间。
- 路由摘要只提供诊断所需的低敏字段；不返回 API Key、哈希、owner 明细、完整上游 URL、凭据或完整配置原文。
- 静态目标只报告 `targetKind="STATIC"` 和 `serviceName=null` 或省略该字段，口径固定；不得为了方便把完整静态 URL 暴露出来。
- 配置热更新后，端点必须反映新快照；非法更新失败时仍反映旧快照。
- 并发读取只能看到完整旧快照或完整新快照，不能看到混合版本。
- 该端点只读，不提供配置发布、回滚、删除或修改能力；配置中心仍属于任务 011。

## 8. 生命周期与优雅关闭

- 明确启动顺序：加载初始配置、初始化依赖、发布初始快照、启动业务服务器、管理面进入就绪状态。
- 明确关闭顺序：readiness 先转为非就绪、停止接受新业务连接、在有界时间内等待在途请求、取消剩余退避和上游调用、关闭 Nacos / Redis / 延迟调度器 / Netty 资源。
- 优雅关闭等待时间可配置且有上下限；超时后强制关闭，不无限等待。
- 关闭期间新请求不得进入已关闭的执行器或重新创建已关闭客户端。
- 订阅控制线程阻塞时，关闭清理必须有界，不能让进程无限挂起；这是任务 005.1 遗留到 008 评估的生命周期问题。
- 指标和健康状态在关闭期间应能反映正在关闭，而不是继续报告完全就绪。
- 本任务不要求实现 Kubernetes preStop、连接排空协议或跨实例流量迁移。

## 9. Docker 与 Compose 部署

### 9.1 镜像

- 为 `gateway-core` 和 `demo-provider` 提供可重复构建的 Dockerfile，或等价的明确镜像构建方式。
- 固定 Java 运行时版本，不使用 `latest`。
- 容器以非 root 用户运行。
- 镜像不包含真实密钥、本地配置、测试数据或构建缓存中的凭据。
- JVM 参数可通过环境变量调整，并设置适合容器内存限制的默认值。
- 容器健康检查使用管理面 readiness 或等价本地端点；健康检查不得依赖公网。

### 9.2 Compose

在 `deploy/` 下提供可重复启动的本地 Compose 环境，至少包含：

- `gateway-core`；
- 两个 `demo-provider` 实例，或一个可扩容的 demo 服务加明确的双实例启动方式；
- Nacos；
- Redis；
- Prometheus。

要求：

- 固定 Nacos、Redis、Prometheus 镜像版本，不使用 `latest`。
- 所有密码、Token、API Key 哈希通过本地环境变量或未提交的 `.env` 注入；仓库只提供 `.env.example` 占位说明。
- 业务端口、管理端口、Nacos、Redis、Prometheus 的宿主机映射默认只绑定 `127.0.0.1`，除非文档明确说明风险。
- Prometheus 抓取配置指向 gateway 管理面 `/actuator/prometheus`，抓取间隔和超时有明确值。
- 服务依赖和健康检查不能只靠固定 `sleep`；应使用健康状态、重试上限和明确失败信息。
- Compose 启动后能完成：发布或加载演示配置、注册 demo、发送带 API Key 的请求、查看指标、查看 readiness、查看配置快照。
- 文档说明停止、清理容器和数据卷的命令，并区分只停止服务与删除数据。
- 本地 Compose 不是生产部署方案；文档明确其鉴权、持久化、备份、TLS 和高可用边界。

## 10. 文档

新增或更新：

- `docs/observability.md`
  - 管理端点、端口和安全边界；
  - liveness / readiness 语义；
  - 指标名称、类型、标签、单位和 PromQL 示例；
  - 访问日志字段契约；
  - 配置快照 JSON 契约；
  - 常见故障定位路径：下游 502、限流 429、熔断 503、Nacos 断连、Redis 降级、配置未生效。
- `README.md`
  - 本地启动、Compose 启动、健康检查、指标查看和配置快照查看入口。
- `docs/architecture.md`
  - 管理面与业务面分离、指标埋点边界、健康状态和生命周期。
- `docs/config-reference.md`
  - 管理端口、绑定地址、优雅关闭等待等新增启动配置。
- `docs/fault-drills.md`
  - 只追加本任务真实演练记录，不改写历史记录。

PromQL 示例至少覆盖：

- 路由请求速率；
- 5xx 比例；
- p95 延迟；
- 限流拒绝速率；
- 熔断打开状态；
- 当前配置版本。

## 11. 自动化测试

至少覆盖：

### 管理面与健康

- 管理端口与业务端口分离，业务路由不能访问管理端点；`server.port=-1` 时主 Web 服务器不监听业务端口，内嵌 Tomcat 只承载 `127.0.0.1:18081` 管理面，Netty 仍监听业务 `8080`。
- 只暴露允许的 Actuator 端点，敏感端点不可访问。
- liveness 不受 Nacos、Redis、下游故障影响。
- 初始配置未就绪、服务器未启动、关闭中 readiness 非 `UP`。
- Nacos / Redis 运行期断连时 readiness 保持 `UP` 且详情标记降级。
- 健康详情不泄露凭据、完整连接串、实例列表或配置原文。

### 指标

- 正常请求、401、403、404、405、429、502、503、504、取消的指标口径。
- 重试多次时逻辑请求只记一次、尝试次数和重试次数正确。
- 限流 allowed / rejected / degraded 指标正确。
- 熔断状态 gauge、转换和拒绝指标正确，路由删除或禁用后清理。
- 实例摘除、恢复和服务实例数量 gauge 正确，标签不含实例 ID。
- 配置更新成功、失败、版本、路由数、Key 数和最后成功时间指标正确。
- 未匹配路由、未知 method 的标签归一化正确。
- 指标标签不包含路径、traceId、API Key、owner、IP、实例 ID 或配置修订。
- Prometheus 文本输出包含冻结的指标名和标签。

### 配置快照与日志

- 配置快照端点返回实际加载版本、来源、修订、加载时间和安全路由摘要。
- 热更新成功后快照变化，非法更新后保持旧快照。
- 快照响应不包含 API Key、哈希、owner 明细、完整上游 URL 或凭据。
- 访问日志字段、缺失值、枚举和脱敏规则符合冻结契约。

### 生命周期与部署文件

- 优雅关闭先转为非就绪，再停止接受新连接并有界等待在途请求。
- 关闭超时后强制释放资源，关闭后不重建客户端或调度器。
- Compose、Prometheus 抓取配置和 Dockerfile 做静态校验；自动化测试不依赖 Docker daemon。
- 现有任务 001～007 行为回归通过。

## 12. 真实部署演练

在用户批准容器和配置写操作后，至少完成一次真实本地演练并记录脱敏证据：

1. 构建 gateway 与 demo 镜像；
2. 启动 Nacos、Redis、Prometheus、gateway 和两个 demo 实例；
3. 确认 liveness、readiness、配置快照和 Prometheus target 状态；
4. 发送正常请求，确认请求量、延迟、尝试次数指标变化；
5. 触发一次限流拒绝、一次下游失败或熔断拒绝，确认对应指标和日志；
6. 热更新一次合法配置，确认 `configVersion`、来源修订和快照端点同步变化；
7. 停止一个 demo 或制造依赖降级，确认健康详情、指标和访问日志能定位问题；
8. 优雅停止 gateway，确认 readiness 变化、进程退出和端口释放；
9. 清理本轮容器和临时数据，确认未影响无关容器与数据卷。

记录实际镜像版本、命令、关键输出和限制。未执行的步骤必须明确标记未完成，不能把预期结果写成实测。

## 13. 明确不做

- Grafana 面板和告警规则平台；
- OpenTelemetry tracing、日志采集平台和 APM；
- Kubernetes、Helm、服务网格；
- 配置发布、回滚、审计和管理后台；
- Dubbo、SDK 自动注册、灰度路由、LLM 配额与 SSE；
- 主动探测全部下游实例的健康检查系统；
- 把管理面直接暴露公网或用无鉴权管理端点替代生产安全设计；
- 为指标方便而引入高基数标签或泄露敏感信息。

## 14. 验收标准

- 管理面与业务面分离，只暴露冻结的只读端点。
- liveness / readiness 语义符合第 4 节，依赖降级不误杀进程。
- 第 5 节指标全部落地，名称、标签、类型和语义与文档一致。
- 访问日志和配置快照契约冻结，ArgusTriage 002B 可直接据此接入。
- Docker 镜像和 Compose 可重复启动，Prometheus 能抓取 gateway 指标。
- 优雅关闭有界且资源释放完整。
- 自动化测试覆盖管理面、健康、指标、快照、日志、生命周期和回归行为。
- 全量 `mvn test` 通过，并在提交说明中记录实际测试总数。
- `git diff --check` 通过。
- 真实部署演练完成并归档；如因审批或环境限制未完成，必须如实记录，任务不能宣称完整关闭。
