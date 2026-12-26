# 可观测性与运维契约

本文定义 ArgusGate 的管理面、健康检查、指标、访问日志和配置快照契约。

## 1. 管理面与安全边界

业务流量仍由 Netty 监听 `argusgate.server.port`（默认 `8080`）。Spring Boot 内嵌 Tomcat 只承载管理面：

| 配置 | 默认值 | 说明 |
|---|---|---|
| `server.port` | `-1` | 主 Web 服务器不监听业务端口 |
| `management.server.port` | `18081` | 管理端口，可由 `ARGUSGATE_MANAGEMENT_PORT` 覆盖 |
| `management.server.address` | `127.0.0.1` | 管理面绑定地址，可由 `ARGUSGATE_MANAGEMENT_ADDRESS` 覆盖 |

只暴露以下只读端点：

| 端点 | 用途 |
|---|---|
| `GET /actuator/health` | 健康总览，包含 liveness、readiness 和依赖组件详情 |
| `GET /actuator/health/liveness` | 进程与核心事件循环是否存活 |
| `GET /actuator/health/readiness` | 是否可以接收并处理业务请求 |
| `GET /actuator/prometheus` | Prometheus 文本格式指标 |
| `GET /actuator/configsnapshot` | 当前进程实际加载的配置快照 |
| `GET /actuator/console/metrics?window=5m` | 当前进程的请求、治理与 LLM 窗口统计及可选 routeIds |
| `GET /actuator/console/metrics?window=5m&routeId=zhimesh` | 指定配置路由的 QPS、请求数、状态码、结果、延迟与治理事件 |
| `GET /actuator/console/instances?page=1&size=50` | 按服务分组的脱敏实例目录及被动健康状态 |
| `GET /actuator/console/logs` | 内存环形缓冲内的脱敏访问日志检索（容量 `1000` 条、保留 `30m`、单页上限 `100`） |
| `GET /actuator/console/llm-quota` | 按 `routeId`、`model`、`keyHash` 查询当日 LLM Token 用量、余量与成本累计 |

`env`、`configprops`、`beans`、`loggers`、`heapdump`、`threaddump`、`mappings` 等端点未暴露，访问返回 `404`。业务 Netty 端口不注册 Actuator 路由；`/actuator/**` 在业务面按普通路由处理，默认配置下返回 `404 ROUTE_NOT_FOUND`。反向配置同理：管理面不加载业务路由。

管理面没有账号体系。默认只绑定回环地址，Docker Compose 中仅为让同一容器网络内的 Prometheus 抓取而绑定 `0.0.0.0`，宿主机端口仍只发布到 `127.0.0.1`。它依赖本机或受控内网边界，不得直接暴露公网；端口不同不等于完整鉴权方案。

## 2. 健康检查语义

健康检查只读取缓存的连接、订阅和最近一次检查结果，不主动探测 Nacos、Redis 或下游，因此探活频率不会放大依赖压力。

### 2.1 Liveness

`/actuator/health/liveness` 包含 `livenessState`（Spring Boot）与 `argusgateLiveness`：

- `STARTING`、`RUNNING`：`UP`；
- `STOPPING`、`STOPPED`：`DOWN`，`reason=shutting_down`；
- Nacos、Redis、下游故障不影响 liveness，避免依赖故障触发无意义重启。

### 2.2 Readiness

`/actuator/health/readiness` 包含 `readinessState` 与 `argusgateReadiness`。只有以下条件同时满足才为 `UP`：

1. 进程阶段为 `RUNNING`，即 Netty 业务服务器已经开始接受连接；
2. 初始配置快照已成功编译并发布；
3. 启用 Nacos 时，初始配置已成功读取，所需服务订阅已完成首次同步尝试；
4. 启用 Redis 时，启动连通性检查已成功；
5. 进程未进入关闭流程。

非 `UP` 时 `reason` 取值固定为：

| reason | 条件 |
|---|---|
| `starting` | 进程尚未进入 `RUNNING` |
| `shutting_down` | 进入 `STOPPING` 或 `STOPPED` |
| `config_not_loaded` | 当前没有配置快照 |
| `nacos_config_not_loaded` | 启用 Nacos 且初始配置尚未成功加载（状态 `DOWN`） |
| `nacos_discovery_not_initialized` | 启用 Nacos 发现但订阅协调器不存在 |
| `nacos_discovery_initial_sync_pending` | 所需服务订阅尚未完成首次同步尝试 |
| `redis_not_connected` | 启用 Redis 且启动连通性检查未成功（状态 `DOWN`） |

运行期降级不会摘除全部流量：

- Nacos 断连但保留旧配置和旧实例目录时，readiness 保持 `UP`，组件详情标记 `degraded` 并保留最后成功时间；
- Redis 运行期断连时，`FAIL_OPEN` 与 `FAIL_CLOSED` 都保持 readiness `UP`；`FAIL_CLOSED` 只影响带限流策略的路由，无限制路由仍可服务；
- 组件状态只来自已有连接、订阅与检查结果的缓存，不发起新的网络调用。

健康详情中的依赖组件字段固定为 `dependency`、`enabled`、`state`、`lastSuccess`：

- `dependency`：`nacos_config`、`nacos_discovery`、`redis`；
- `state`：`up`、`degraded`、`down`、`disabled`；
- `lastSuccess`：ISO-8601 UTC 时间，尚无所属依赖的成功记录时为 `null`。

未启用的依赖保持 `disabled`，不会报告为故障。健康详情不包含密码、Token、API Key、完整连接串、实例列表或配置原文。

## 3. 指标契约

### 3.1 标签与基数

允许的标签名：`route`、`method`、`status`、`error_code`、`outcome`、`dimension`、`service`、`state`、`from_state`、`to_state`、`reason`、`source`、`result`、`dependency`、`event`、`cohort`、`fallback`、`initial`、`http_5xx`。

`cohort` 固定为 `none`、`baseline`、`candidate`；`fallback` 固定为 `true`、`false`。二者只表达请求归属和是否回退，不携带版本名、实例 ID 或分桶结果，因此不会随灰度比例产生高基数。

禁止把原始路径、查询参数、traceId、API Key、owner、客户端 IP、实例 ID、完整上游 URL、配置修订摘要、请求头、分流键值、完整哈希或响应体写入标签。

归一化规则：

- 未匹配路由使用 `route="unmatched"`；
- 服务名缺失或为空白时使用 `service="unknown"`（正常配置不会出现；不要复用路由的 `unmatched` 语义）；
- HTTP method 只保留 `GET`、`HEAD`、`POST`、`PUT`、`DELETE`、`PATCH`、`OPTIONS`、`CONNECT`、`TRACE`，其他归一为 `OTHER`；
- 路由 ID 和服务名只保留字母、数字、点、下划线、连字符，其余替换为 `_`，最长 128 字符；
- `status` 是三位状态码字符串；取消使用 `status="-"`，`outcome` 区分 `shutdown_cancelled`、`client_disconnected` 与 `cancelled`，不伪造 HTTP 状态码；
- 路由或服务删除后，对应 gauge 被移除；counter 历史序列保留到进程重启。

### 3.2 指标清单

| Micrometer 名称 | Prometheus 名称 | 类型 | 标签 | 语义 |
|---|---|---|---|---|
| `argusgate.http.requests` | `argusgate_http_requests_total` | Counter | `route`, `method`, `status`, `error_code`, `outcome`, `cohort`, `fallback` | 逻辑请求最终结果，重试多次只记一次；`cohort` 是原始归属，`fallback=true` 表示候选意图回退到基线 |
| `argusgate.http.request.duration` | `argusgate_http_request_duration_seconds` | Timer / Histogram | `route`, `method`, `status`, `outcome`, `cohort`, `fallback` | 逻辑请求总耗时，包含重试和退避 |
| `argusgate.http.upstream.attempts` | `argusgate_http_upstream_attempts_total` | Counter | `route`, `cohort`, `result`, `initial`, `http_5xx` | 实际发起的上游尝试次数。`initial=true` 表示该逻辑请求的第一次派发，`http_5xx=true` 表示收到 500～599 响应。回退后的尝试记 `cohort="baseline"` |
| `argusgate.http.upstream.duration` | `argusgate_http_upstream_duration_seconds` | Timer / Histogram | `route`, `cohort`, `result` | 单次上游尝试耗时 |
| `argusgate.http.retries` | `argusgate_http_retries_total` | Counter | `route`, `reason` | 实际发生的重试次数，不含首次尝试 |
| `argusgate.rate.limit.decisions` | `argusgate_rate_limit_decisions_total` | Counter | `route`, `dimension`, `outcome` | `allowed`、`rejected`、`degraded` 限流判断 |
| `argusgate.gray.decisions` | `argusgate_gray_decisions_total` | Counter | `route`, `cohort`, `reason` | 每个逻辑请求一次灰度归属决定；`reason` 固定为 `bucket`、`key_missing`、`key_invalid`、`header_multiple`、`header_too_long`、`identity_missing` |
| `argusgate.gray.outcomes` | `argusgate_gray_outcomes_total` | Counter | `route`, `outcome`, `reason` | 灰度回退和无可用实例的处理结果。`outcome` 为 `fallback` 或 `failed`，`reason` 为 `candidate_unavailable`、`candidate_exhausted`、`baseline_unavailable` |
| `argusgate.circuit.state` | `argusgate_circuit_state` | Gauge | `route`, `state` | 当前熔断状态为 1，其余状态为 0 |
| `argusgate.circuit.transitions` | `argusgate_circuit_transitions_total` | Counter | `route`, `from_state`, `to_state`, `reason` | 熔断状态转换 |
| `argusgate.circuit.rejections` | `argusgate_circuit_rejections_total` | Counter | `route`, `state` | 熔断打开或半开许可耗尽导致的拒绝 |
| `argusgate.instance.health.events` | `argusgate_instance_health_events_total` | Counter | `service`, `event`, `reason` | 实例摘除、恢复探测失败、恢复成功 |
| `argusgate.service.instances` | `argusgate_service_instances` | Gauge | `service`, `state` | 目录中 `available` / `ejected` 实例数量 |
| `argusgate.config.version` | `argusgate_config_version` | Gauge | `source` | 当前进程实际加载的配置版本 |
| `argusgate.config.routes` | `argusgate_config_routes` | Gauge | 无 | 当前快照路由数量 |
| `argusgate.config.api.keys` | `argusgate_config_api_keys` | Gauge | 无 | 当前快照 API Key 数量 |
| `argusgate.config.updates` | `argusgate_config_updates_total` | Counter | `source`, `result` | 配置更新成功或失败 |
| `argusgate.config.last.success.timestamp` | `argusgate_config_last_success_timestamp_seconds` | Gauge | `source` | 最近一次成功加载配置的 Unix 秒 |
| `argusgate.dependency.state` | `argusgate_dependency_state` | Gauge | `dependency`, `state` | 依赖当前状态为 1，其余状态为 0 |
| `argusgate.dependency.events` | `argusgate_dependency_events_total` | Counter | `dependency`, `event`, `result` | 依赖断连、恢复、订阅失败等事件 |

Prometheus 输出还包含 Micrometer / Actuator 提供的 JVM、进程、GC 和线程指标；它们不替代上述业务指标。

### 3.3 枚举与边界

请求结果：

- `outcome`：`success`（最终状态码 `< 400`）、`failure`（`>= 400`）、`shutdown_cancelled`（停机超时取消）、`client_disconnected`（客户端断开或写出失败）、`cancelled`（其他无法归类的取消）；
- `error_code`：网关错误码；下游自身错误为 `none`；取消为 `CANCELLED`。

单次上游尝试：

- `result`：收到 `< 500` 的状态码为 `success`；5xx、连接失败、连接超时、响应超时或内部失败为 `failure`；尝试被取消为 `cancelled`。

重试原因固定为 `status_502`、`status_503`、`status_504`、`connect_failure`、`connect_timeout`、`response_timeout`，不写入异常类名或原始错误文本。

灰度相关标签固定为：`cohort=none|baseline|candidate`、`fallback=true|false`、灰度决定原因 `bucket|key_missing|key_invalid|header_multiple|header_too_long|identity_missing`、候选处理结果 `fallback|failed` 及 `candidate_unavailable|candidate_exhausted|baseline_unavailable`。指标中不出现基线/候选版本名、API Key ID、owner、请求头值、实例 ID、路由分桶号或完整哈希。

限流维度使用大写 `ROUTE`、`API_KEY`、`OWNER`、`CLIENT_IP`，指标中归一为小写；未配置限流的路由不产生限流判断指标。未启用熔断的路由不产生熔断状态序列。

实例健康事件 `event` 为 `ejected` 或 `recovered`；`reason` 使用代码中的固定类别（如 `failure_threshold`、`probe_failed`、`probe_succeeded`），标签不含实例 ID。具体实例定位依靠访问日志和实例健康日志。

依赖指标中的 `dependency` 为 `nacos_config`、`nacos_discovery`、`redis`；`state` 为 `up`、`degraded`、`down`、`disabled`。禁用依赖保留 `disabled=1` 序列，不报告为故障。依赖事件固定为：

| event | result | 含义 |
|---|---|---|
| `connection_restored` | `success` | 从 `down`/`degraded` 恢复为 `up` |
| `connection_lost` | `failure` | 从 `up` 降为 `down`/`degraded` |
| `sync_recovered` | `success` | 服务订阅从失败恢复 |
| `subscribe_failed` | `failure` | 服务订阅请求失败 |
| `instances_sync_failed` | `failure` | 实例列表同步失败 |

`configVersion` 是进程内单调版本，重启后从 `1` 重新开始，不是全局配置版本。`sourceRevision` 只出现在配置快照和日志中，不作为指标标签。

### 3.4 PromQL 示例

```promql
# 每条路由的请求速率（requests/s）
sum by (route) (rate(argusgate_http_requests_total[5m]))

# 每条路由的 5xx 比例
sum by (route) (rate(argusgate_http_requests_total{status=~"5.."}[5m]))
  / clamp_min(sum by (route) (rate(argusgate_http_requests_total[5m])), 1e-9)

# 每条路由逻辑请求耗时的 p95（跨实例可聚合）
histogram_quantile(0.95,
  sum by (le, route) (rate(argusgate_http_request_duration_seconds_bucket[5m])))

# 限流拒绝速率
sum by (route, dimension) (
  rate(argusgate_rate_limit_decisions_total{outcome="rejected"}[5m]))

# 当前打开的路由熔断器
argusgate_circuit_state{state="open"} == 1

# 当前配置版本与配置新鲜度
argusgate_config_version
time() - argusgate_config_last_success_timestamp_seconds

# 依赖不可用或降级
argusgate_dependency_state{state=~"down|degraded"} == 1

# 重试原因分布
sum by (route, reason) (rate(argusgate_http_retries_total[5m]))

# 已完成灰度决策的请求中，候选归属的比例（鉴权或限流被拒的请求不进入分母）
sum by (route) (rate(argusgate_gray_decisions_total{cohort="candidate"}[5m]))
  / clamp_min(sum by (route) (rate(argusgate_gray_decisions_total[5m])), 1e-9)

# 近 5 分钟实际派发给候选的逻辑请求数，每个请求只算首次派发
sum by (route) (increase(argusgate_http_upstream_attempts_total{cohort="candidate",initial="true"}[5m]))

# 各版本池的实际尝试速率，按成功、失败、取消和是否收到 5xx 区分
sum by (route, cohort, result, http_5xx) (rate(argusgate_http_upstream_attempts_total{cohort!="none"}[5m]))

# 各版本池的实际尝试 p95 耗时，单位为秒
histogram_quantile(0.95, sum by (route, cohort, le) (rate(argusgate_http_upstream_duration_seconds_bucket{cohort!="none"}[5m])))

# 灰度回退或无可用实例的速率
sum by (route, outcome, reason) (rate(argusgate_gray_outcomes_total[5m]))
```

Timer 使用 Prometheus histogram bucket，因此 p95/p99 可按 `le` 跨实例聚合；不要用不可聚合的本地 percentile 冒充全局分位数。

## 4. 访问日志契约

访问日志保持单行 `key=value`，由日志框架在行首添加事件时间戳。字段顺序固定为：

```text
access traceId={} configVersion={} method={} path={} routeId={} upstreamService={}
upstreamInstance={} upstreamAttempts={} circuitState={} circuitOutcome={} status={}
durationMs={} apiKeyId={} owner={} errorCode={} authFailure={} rateLimitOutcome={}
rateLimitDimension={} rateLimitRemaining={} grayCohort={} grayVersion={} grayFallback={}
outcome={}
```

| 字段 | 类型 / 取值 | 缺失值 | 说明 |
|---|---|---|---|
| 行首时间戳 | 日志框架时间 | - | 不是 `key=value` 字段；由日志框架输出 |
| `traceId` | string | `-` | 请求链路标识，控制字符替换为 `_` |
| `configVersion` | 正整数 | - | 请求固定快照的进程内版本 |
| `method` | string | `-` | 控制字符替换为 `_`；日志保留原始大小写 |
| `path` | string | `-` | 不含查询参数 |
| `routeId` | string | `-` | 未匹配为 `-`；控制字符替换为 `_` |
| `upstreamService` | string | `-` | 服务目标名；静态目标或未选择实例为 `-` |
| `upstreamInstance` | string | `-` | 最后一次实际尝试的实例标识；不含尝试列表 |
| `upstreamAttempts` | 非负整数 | - | 实际发起的上游尝试数 |
| `circuitState` | `disabled`、`closed`、`open`、`half_open` | - | 未参与熔断为 `disabled` |
| `circuitOutcome` | `not_applicable`、`success`、`failure`、`rejected`、`cancelled` | - | 未参与或不应计数为 `not_applicable` |
| `status` | 三位状态码或 `-` | - | 普通请求取消沿用 `499` 日志标记。LLM 取消时记录已提交的状态，未提交写 `-` |
| `durationMs` | 非负整数 | - | 单调时钟计算的请求处理耗时 |
| `apiKeyId` | string | `-` | 仅认证成功且未鉴权失败时记录 |
| `owner` | string | `-` | 仅认证成功且未鉴权失败时记录 |
| `errorCode` | 网关错误码 | `-` | 下游自身错误为 `-`；取消为 `-` |
| `authFailure` | `missing`、`invalid`、`disabled`、`expired`、`forbidden` | `-` | 失败类别，不含身份 |
| `rateLimitOutcome` | `not_applicable`、`allowed`、`rejected`、`degraded` | - | 未配置限流为 `not_applicable` |
| `rateLimitDimension` | `ROUTE`、`API_KEY`、`OWNER`、`CLIENT_IP` | `-` | 大写枚举；未知为 `-` |
| `rateLimitRemaining` | 非负整数 | `-` | 向下取整的剩余令牌；降级或未知为 `-` |
| `grayCohort` | `none`、`baseline`、`candidate` | `none` | 非灰度路由为 `none`；回退请求仍保留原始 `candidate` 归属 |
| `grayVersion` | 版本字符串 | `-` | 最后一次实际派发的版本。未派发或非灰度路由为 `-` |
| `grayFallback` | `true` / `false` | `false` | 候选不可用且已实际向基线派发时为 `true` |
| `outcome` | `success`、`failure`、`cancelled`、`shutdown_cancelled`、`client_disconnected` | - | 请求最终结果口径；取消来源首次确定后不再被后续断开或停机回调覆盖。`shutdown_cancelled` 与 `client_disconnected` 不得再混入通用 `cancelled` |

`traceId`、`method`、`path`、`routeId`、`upstreamService`、`upstreamInstance`、`apiKeyId`、`owner`、`grayVersion` 在输出前把空白和控制字符替换为 `_`，最长 512 字符，保证单行可解析。日志不记录查询参数、请求头值、请求体、响应体、API Key 明文、Authorization、完整哈希、Redis Key、完整上游 URL、分流键值或分桶结果。灰度为 `API_KEY_ID`/`OWNER` 时，`apiKeyId`、`owner` 沿用既有认证成功后的日志字段，不新增原始 Key、完整哈希或请求头值。

控制台日志在输出前对 `accessToken`、`refreshToken`、独立字段 `token`、`password`、`secret`/`secretKey`、`clientSecret`、API Key 字段值和 `Bearer` 凭据做 `<redacted>` 替换，覆盖日志消息和异常文本。字段名边界避免把 `Client-RequestToken` 等关联标识误判为凭据。该规则定义在两个可部署模块的 `logging.pattern.console` 中，`LogRedactionTest` 读取真实配置验证；替换只作用于字段值，不改变访问日志字段顺序。

普通请求取消时，访问日志使用 `status=499`，指标使用 `status="-"`；两者 `outcome` 都按首次取消来源记录：停机超时取消为 `shutdown_cancelled`，客户端主动断开或写出失败为 `client_disconnected`，其他无法归类的取消为 `cancelled`。关闭超时或客户端断开导致取消时，客户端观察连接直接关闭而不是 HTTP 500/499 响应；已提交的 SSE 取消保留 `status=200`，通过 `streamResult=cancelled` 与 `outcome` 识别，未提交的流日志 `status=-`。LLM 指标和 `streamResult` 保持既有 `cancelled` 枚举，不因区分取消来源而新增取值。新增 `outcome` 字段与指标标签值属于兼容扩展：沿用 `status=499` 或 `outcome="cancelled"` 的旧查询仍可匹配历史取消，但如需区分两类取消应更新为精确值或包含新值。

关停期间被拒绝的新请求不会进入过滤器链、执行器或客户端，但仍输出一行访问日志并计入请求指标：`status=503`、`errorCode=SERVICE_UNAVAILABLE`、`routeId=-`，`upstreamService`、`upstreamInstance`、`apiKeyId`、`owner` 等均为 `-`。

日志输出到容器标准输出或进程标准输出；轮转和采集由部署环境负责，当前不引入日志采集平台。

## 5. 配置快照契约

`GET /actuator/configsnapshot` 返回当前进程实际加载的完整配置摘要，不返回 Nacos 期望配置：

```json
{
  "configVersion": 3,
  "source": "NACOS",
  "sourceRevision": "2e57d905b1f0",
  "loadedAt": "2026-12-07T12:00:00+08:00",
  "routeCount": 1,
  "apiKeyCount": 1,
  "routes": [
    {
      "routeId": "demo-http",
      "authPolicy": "API_KEY",
      "targetKind": "SERVICE",
      "serviceName": "demo-provider",
      "rateLimitEnabled": true,
      "resilienceEnabled": true,
      "gray": {
        "baselineVersion": "v1",
        "candidateVersion": "v2",
        "candidateBasisPoints": 500,
        "key": "API_KEY_ID",
        "fallback": "BASELINE"
      }
    }
  ]
}
```

| 字段 | 说明 |
|---|---|
| `configVersion` | 进程内单调版本，热更新后递增 |
| `source` | `STATIC` 或 `NACOS` |
| `sourceRevision` | 来源内容 SHA-256 的前 12 位十六进制字符；不是指标标签 |
| `loadedAt` | 带时区偏移的 ISO-8601 时间 |
| `routeCount` / `apiKeyCount` | 当前快照数量 |
| `routes[]` | 低敏路由摘要，按 `routeId` 定位 |
| `routes[].targetKind` | `STATIC`、`SERVICE`、`DUBBO` 或 `LLM` |
| `routes[].models` | 仅 LLM，含逻辑名、主备 provider ID 与部署模型名、配额策略和切换策略。无 URL、注册表凭据、价格、用量或请求内容 |
| `routes[].serviceName` | `SERVICE` 或 `DUBBO` 目标出现 |
| `routes[].interfaceName` / `method` | 仅 `DUBBO` 目标出现，来源于已校验配置的安全摘要 |
| `routes[].rateLimitEnabled` / `resilienceEnabled` | 是否配置对应策略 |
| `routes[].gray` | 灰度摘要：`baselineVersion`、`candidateVersion`、`candidateBasisPoints`、`key`、`fallback`；不返回请求头名/值、API Key ID、owner、分流键值或分桶结果 |

静态目标只报告 `targetKind="STATIC"`，不返回完整上游 URL；任何目标都不返回凭据、API Key、哈希或 owner 明细。热更新成功后端点反映新快照；非法更新被拒绝时仍返回旧快照。并发读取只会看到完整的旧快照或完整的新快照。

该端点只读，不提供发布、回滚、删除或修改能力。

Dubbo 目标摘要只包含已校验的服务、接口与方法等安全信息，指标名称、标签和枚举保持不变。Dubbo 逻辑请求复用请求指标，真正开始 RPC 后才计 upstream attempt；实际重试才计 retry。参数错误、无实例、线程池拒绝和排队未执行即取消不产生 RPC attempt。`upstreamService` 使用 Dubbo 服务名，`upstreamInstance` 仍是最后一次真实尝试的稳定实例标识。接口、方法、group、version、实例地址以及参数和返回值均不得成为指标标签；业务异常只输出安全错误码，不记录 Provider 消息。无 Dubbo Provider 实例不改变全局 readiness，健康检查不会主动调用 Provider。

### 5.1 控制台指标

`GET /actuator/console/metrics` 的 `window` 默认取 `5m`，仅接受下表中的三个值，其他值返回 HTTP 400。接口返回当前进程最近完成的采样，重启后重新累计。窗口内没有样本时返回 HTTP 200，示例如下。

```json
{
  "window": "5m",
  "bucketSeconds": 5,
  "requestCount": 0,
  "qps": [],
  "statusDistribution": {},
  "outcomeDistribution": {},
  "latencyMs": { "p50": 0, "p95": 0, "p99": 0 },
  "rateLimitRejected": 0,
  "circuitOpened": 0,
  "llm": { "requests": 0, "totalTokens": 0, "costMicrounits": 0, "activeStreams": 0 }
}
```

| window | bucketSeconds | 最多返回点数 |
|---|---:|---:|
| `5m` | 5 | 60 |
| `15m` | 15 | 60 |
| `1h` | 60 | 60 |

独立单线程每 5 秒读取进程内 Micrometer 的计数器、Timer 直方图和 Gauge。相邻采样按 Meter 对象计算增量，计数器重置或重建后从零计算。环形缓冲区最多保留 720 个增量样本（正常采样下约 1 小时），仅保存汇总后的维度。查询按采样结束时间选择 `(查询时刻 - window, 查询时刻]`，以查询时刻向前分桶。新请求需等待下一次采样才能出现在结果中。控制台的刷新间隔独立于后台采样。

| 字段 | 计算口径 |
|---|---|
| `requestCount` | `argusgate.http.requests` 增量，逻辑请求只计一次 |
| `qps[]` | 按时间升序。每项含末次采样的 Unix 毫秒 `timestamp` 和桶内请求增量除以实际采样秒数得到的 `qps`。无请求时返回空数组，缺测时省略对应桶 |
| `statusDistribution` / `outcomeDistribution` | 状态码或结果到请求次数的映射。取消请求沿用 `-` 状态码 |
| `latencyMs` | 合并 `argusgate.http.request.duration` 各序列的累计直方图桶增量，在线性插值后给出毫秒估计值。落在无穷大桶时取最后一个有限边界 |
| `rateLimitRejected` | 限流决策中 `outcome=rejected` 的次数 |
| `circuitOpened` | 窗口内进入 `open` 状态的转换次数 |
| `llm.requests` / `llm.totalTokens` | 模型请求耗时 Timer 的计数增量与 `kind=total` 的 Token 增量 |
| `llm.costMicrounits` | 已知用量的累计成本增量，单位为百万分之一计价单位。控制台除以 1,000,000 展示 |
| `llm.activeStreams` | 窗口内最后一次采样时各模型的活跃流 Gauge 之和 |

### 5.2 控制台实例目录

`GET /actuator/console/instances` 读取当前配置引用的服务及其内存目录。参数 `page` 从 1 开始，默认 1，`size` 范围 1～100，默认 50。越界参数返回 HTTP 400，超出末页返回空的 `services`。服务按名称升序，实例沿用目录顺序。每个空服务占一行，非空服务每实例占一行，同一服务可以跨页。以下为响应示例。

```json
{
  "discoveryEnabled": true,
  "degraded": false,
  "lastSuccessfulSync": "2026-12-19T07:00:00Z",
  "page": 1,
  "size": 50,
  "total": 1,
  "services": [{
    "serviceName": "demo-provider",
    "lastSuccessfulSync": "2026-12-19T07:00:00Z",
    "instanceCount": 1,
    "instances": [{
      "instanceId": "8e21cb007620",
      "address": "127.0.0.1:8082",
      "version": "v1",
      "weight": 5.0,
      "protocol": "http",
      "state": "AVAILABLE",
      "ejectionReason": null,
      "nextProbeAt": null,
      "probeState": "NONE"
    }]
  }]
}
```

- `total` 是所有服务的分页行数，`instanceCount` 是该服务完整目录内的实例数。静态上游没有发现目录，默认静态模式返回 `discoveryEnabled=false` 与空列表。
- `lastSuccessfulSync` 分别表示发现通道和单个服务最近一次成功同步时间，使用 ISO-8601 UTC，尚未同步为 `null`。连接中断、同步失败或重连待确认时 `degraded=true`，可继续查看已有目录。
- `instanceId` 为实例 ID 的 SHA-256 前 12 个十六进制字符。地址仅含解析后的 `host:port`，IPv6 主机使用方括号。协议为 `http`、`https` 或 `dubbo`，版本缺失或无效时为 `null`。
- `AVAILABLE` 表示目录中可用，`EJECTED` 表示网关被动摘除。连续失败达到阈值时原因为 `failure_threshold`，恢复探测失败时为 `probe_failed`，恢复后原因和 `nextProbeAt` 清空。注册中心移除实例后，实例随目录同步消失。
- `probeState` 的 `NONE`、`WAITING`、`ELIGIBLE`、`IN_FLIGHT` 分别表示无需探测、等待摘除期结束、等待实际请求触发、正在探测。`nextProbeAt` 为可开始探测的 UTC 时间。控制台读取不会触发远程调用或占用探测许可。

## 6. 生命周期与优雅关闭

启动顺序：加载并编译初始配置 -> 初始化 Nacos / Redis（启用时）-> 发布初始快照 -> 启动 Netty -> readiness 进入 `UP`。

关闭顺序：

1. liveness/readiness 转为非 `UP`；
2. 进入 `STOPPING`，拒绝新逻辑请求，停止接受新连接；
3. 在 `argusgate.lifecycle.shutdown-timeout`（默认 `10s`，范围 `1s`～`60s`）内等待在途请求；
4. 超时后取消剩余 Future，并再等待最多 1 秒；尚未写出响应的请求直接关闭连接、不写 HTTP 响应，已开始写出的响应或已提交 SSE 事件同样直接关闭，不拼接完整响应；
5. 关闭启用的 Dubbo 任务、Reference 清理订阅与缓存、业务线程池；
6. 关闭 Nacos、Redis，最后释放连接与 Netty EventLoop；延迟调度器随 Bean 销毁关闭。

关闭期间新请求不会进入已关闭的执行器或重建客户端。实际关闭耗时受超时上界与有限资源关闭步骤约束，不无限等待。停机超时取消的请求指标和访问日志 `outcome=shutdown_cancelled`，客户端断开或写出失败的取消为 `outcome=client_disconnected`；两类来源首次写入后不被后续回调覆盖，流和配额仍只结算一次。

## 7. 常见故障定位

| 现象 | 首先查看 | 判读 |
|---|---|---|
| 下游 502 | `argusgate_http_upstream_attempts_total{result="failure"}`、`argusgate_http_retries_total`、访问日志 `upstreamService` / `upstreamInstance` / `upstreamAttempts` | 区分连接失败/超时与实际 5xx；实例被摘除时看 `argusgate_instance_health_events_total` |
| 灰度流量异常 | `argusgate_gray_decisions_total`、`argusgate_gray_outcomes_total`、请求/尝试指标的 `cohort` 与 `fallback`、访问日志 `grayCohort` / `grayVersion` / `grayFallback` | 先看分桶原因是否大量 `key_missing`/`identity_missing`；`fallback=true` 表示候选不可用，检查候选版本的实例元数据和健康状态 |
| 限流 429 | `argusgate_rate_limit_decisions_total{outcome="rejected"}`、访问日志 `rateLimitDimension` / `rateLimitRemaining` | 确认维度是否符合预期；`degraded` 是 Redis 故障，不是超限 |
| 熔断 503 | `argusgate_circuit_state{state="open"}`、`argusgate_circuit_transitions_total`、`argusgate_circuit_rejections_total`、访问日志 `circuitState` / `circuitOutcome` | 先看打开原因和是否已到半开探测时间；拒绝不代表重试过 |
| Nacos 断连 | `argusgate_dependency_state{dependency=~"nacos_.*"}`、`argusgate_dependency_events_total`、readiness 组件详情 `lastSuccess`、发现恢复日志 `discovery sync=recovered` | 断连时 readiness 可能仍为 `UP`；使用旧配置和旧实例目录，`configVersion` 不再前进。恢复后连接为 true 但发现通道失败或待确认时依赖保持 `degraded`，由事件或降级兜底对账确认实例后恢复 `up`；单次对账受 Nacos 命名请求 3 秒超时约束 |
| 请求取消 | `argusgate_http_requests_total{outcome=~"shutdown_cancelled\|client_disconnected\|cancelled"}`、访问日志 `status` / `outcome` / `streamResult` | 停机超时与客户端断开分别使用 `shutdown_cancelled`、`client_disconnected`；日志 `status=499` 只是取消标记，客户端不会收到 499/500 响应 |
| Redis 降级 | `argusgate_dependency_state{dependency="redis"}`、`argusgate_dependency_events_total`、访问日志 `rateLimitOutcome=degraded` | `FAIL_OPEN` 放行未受限路由；`FAIL_CLOSED` 使带限流路由返回 503 |
| 配置未生效 | `/actuator/configsnapshot` 的 `configVersion`、`sourceRevision`、`loadedAt`，`argusgate_config_updates_total`，`argusgate_config_last_success_timestamp_seconds` | 比较进程快照与 Nacos 内容；失败更新不消耗版本号，非法候选保留旧快照 |
| 关闭异常 | `/actuator/health/liveness`、`readiness` 与关闭日志 | readiness 应先在关闭时转非 `UP`；超时后由强制取消释放剩余请求 |

counter 历史在进程重启后清零；gauge 在路由/服务删除后被清理，不接受陈旧状态冒充当前状态。

## 8. LLM 观测

模型匹配后才分配 `route`、`model` 序列。无法匹配的请求仍进入网关 HTTP 请求指标，客户端输入的任意模型名不会进入标签。`deployment` 取 `none`、`primary`、`fallback`，`stream` 取 `true`、`false`。模型移除时 `LlmMetricsRecorder` 通过现有 `onPublish` 退休对应序列。旧请求的句柄不能重建序列，重用同名模型会获得新句柄。指标异常不干预结算。

| Prometheus 序列 | 含义和附加标签 |
|---|---|
| `argusgate_llm_duration_seconds_count` | 逻辑请求数，按 `deployment`、`stream`、`result=success/failure/cancelled` 区分。对应 `_sum` 和 `_bucket` 给出延迟 |
| `argusgate_llm_first_byte_seconds_bucket` | 非流式首个上游正文片段，流式首个事件成功写出，按 `deployment`、`stream` 拆分 |
| `argusgate_llm_stream_duration_seconds_bucket` | 从请求开始至流终态，附带 `deployment`、`stream`、`result`。对应 `_count` 统计各终态 |
| `argusgate_llm_streams_active` | 已有首个完整事件、仍未终止的流数量 |
| `argusgate_llm_tokens_total` | `kind=prompt/completion/total`，带 `deployment`、`stream` |
| `argusgate_llm_cost_microunits_total` | 已知用量的成本微单位，带 `deployment`、`stream`。未知成本不累加 |
| `argusgate_llm_quota_total` | 请求结束时的 `result=reserved/rejected/settled/released/unknown`。`reserved` 表示校正已提交、尚未确认 |
| `argusgate_llm_quota_errors_total` | `reason=reserve/settle/release/exhausted`。关注 `exhausted` 增长及 Redis 依赖状态 |
| `argusgate_llm_failover_total` | `reason=connect/before_body/first_byte_timeout/http_状态码`，仅实际切换时计数 |
| `argusgate_llm_accounting_total` | `result=usage_missing/conservative/inconsistent/overflow`，带 `deployment`、`stream`。同请求可有多项异常 |

所有流只在终态记一次访问日志。追加 `llmModel`、`llmDeployment`、`llmStream`、`promptTokens`、`completionTokens`、`totalTokens`、`costMicrounits`、`quotaResult`、`failover`、`streamResult`。`streamResult` 取 `none`、`completed`、`aborted`、`cancelled`、`idle_timeout`、`max_duration`。没有 `[DONE]` 的上游结束记为 `aborted`，网关 HTTP 指标使用 `STREAM_ABORTED`。不要单靠 200 判断流成功。流取消时 `streamResult` 保持 `cancelled`，访问日志 `outcome` 与请求指标区分 `shutdown_cancelled` 和 `client_disconnected`；已提交部分事件被取消时只直接关闭连接，配额只按唯一流终态结算一次。

`upstreamService` 为最终 provider ID，`providerStatus` 只记录状态类别。未知用量和成本显示 `-`。`usage_unknown=true` 也可能表示主部署是否计费未知而备用已成功，需结合 `failover` 和实际用量排查。`usageMismatch` 表示总数不一致，`costOverflow` 表示整数计量饱和。日志不含提示词、工具参数、输出、凭据或预扣 ID。既有可信身份只出现在访问日志，不作为指标标签。

## 配置中心控制台

配置中心使用同源 `/api/v1`。只读网关页面仍使用 `/actuator`。控制台采用单实例服务端会话，固定有效期 15 分钟，重启后重新登录。Servlet 仅通过路径为 `/api/v1` 的 HttpOnly、SameSite=Strict Cookie 传递随机会话 ID。HTTPS 部署应设置 `SERVER_SERVLET_SESSION_COOKIE_SECURE=true`。控制台请求均带 `X-ArgusGate-Console: 1`，跨域站点不得获准携带此头访问。管理令牌只在登录时作为 Bearer 凭据发送，页面随即清空输入，浏览器存储和服务端会话均不保存令牌。管理响应禁止缓存。

| 方法与路径（相对 /api/v1） | 契约 |
| --- | --- |
| POST /console/session | 管理令牌登录，轮换会话，返回 `actor`、`expiresAt` 和 `remainingSeconds`。按直连 IP 在一分钟内累计失败 5 次后限速至窗口结束。 |
| GET /console/session | 查询当前会话，返回同上，过期或未登录返回 401。 |
| DELETE /console/session | 注销并使服务端会话失效，成功返回 204。登录、退出和登录拒绝均记录审计。 |
| GET /config-versions | 从第 0 页开始，列表含 changeReason 和 createdBy。按 /publication 的 desiredVersion、confirmedVersion 标记版本。 |
| GET /config-versions/{id}/preview?compareTo={uuid} | 返回去除 key-hash 的 configuration 和相对指定版本哈希发生变化的同名 Key ID 数组 changedKeyIds。完整 /content 仅允许 Bearer 访问。 |
| POST /config-versions/validate | configuration 必填，changeReason 可选，只校验，可带 compareTo，成功返回与 preview 同结构的规范化脱敏结果。 |
| GET /publication | task 为期望任务，activeTask 为实际执行任务，blockingTask、blockingReason 标明前置阻塞。 |
| GET /audit-events?action=...&versionId=... | 可选动作与版本 UUID 同时过滤，版本匹配事件版本或来源版本，total 使用相同条件。 |

校验和创建草稿可带 `X-Base-Version`（不可变版本 UUID）。缺少 key-hash 时，中心仅按基准版本中相同 key-id 补全。新增或换密通过独立粘贴框提交新哈希，编辑器、Diff 和列表均隐藏哈希。创建草稿的幂等摘要包含基准 UUID。保存、发布、回滚复用既有 POST 接口和 Idempotency-Key，重试同一请求复用键。发布与回滚提交确认时看到的 expectedRevision，202 后轮询中心状态，网关实际应用情况以配置快照为准。首次接管已有 Nacos 配置按 [部署步骤](../deploy/README.md#3-启动配置中心并接管现有配置) 导入基线。

错误体含 code、requestId、message 和可选 field。400 按 field 定位 JSON，401 重新登录，403 检查控制台请求头或完整内容权限，409 REVISION_CONFLICT 需刷新并重新核对，429 按 Retry-After 等待，503 检查 PostgreSQL 等依赖后重试。漂移 CONFLICT 需管理员恢复已确认内容后重新发布，前置任务未决时先核查任务与审计。

## Console 按路由查询

在总览选择路由和 5m、15m、1h 窗口。每 5 秒采集已完成逻辑请求的增量，按 5、15、60 秒分桶，QPS 使用实际采样时长，P50/P95/P99 按累积直方图桶插值，单位 ms。SSE 延迟计至结束或中止。全局 LLM 用量仅在全部路由视图展示。

查询只接受当前配置中能映射到唯一 `route` 标签的 routeId。保留标签 `unmatched` 及归一化后冲突的名称仅进入全局视图。未知或歧义名称返回 400。请求路径、用户、traceId 只用于查日志。历史最多保留 720 个采样区间，当前窗口没有请求时返回空 QPS 序列。

可复现示例见 `ConsoleEndpointTest.routeQuerySeparatesLatencyStatusesAndQpsAndRejectsUnknownIds`。同一 5 秒区间全局 15 次，选择 zhimesh 后返回 5 次 200、QPS 1.0。使用 10 和 100 ms 的测试桶，插值得到 P50 5.0、P95 9.5 ms。
