# 任务 006：Redis Lua 令牌桶限流

## 目标

在任务 005 的配置快照、鉴权和服务发现之上增加分布式限流：

1. 路由可声明令牌桶策略，策略随 YAML 或 Nacos 完整配置原子热更新；
2. 多个网关实例共享 Redis 中的桶状态，Lua 脚本原子完成补令牌、判断和扣减；
3. 超限返回确定的 `429 RATE_LIMITED`，Redis 故障按显式策略降级；
4. 限流检查异步执行，不阻塞 Netty EventLoop，并有超时、并发上限和可观测日志。

本任务只做每请求固定消耗 1 个令牌的请求限流。LLM Token 配额、成本计量和预扣校正属于任务 013，不在本任务提前实现。

## 前置条件

- 任务 005 与 005.1 已完成并通过审核，当前 `main` 测试通过。
- 先阅读根目录 `CLAUDE.md`、`docs/architecture.md`、`docs/config-reference.md`、`docs/roadmap.md` 和任务 005 文档。
- 动手前列出将创建或修改的文件，等待用户确认后再实施。
- 不读取或复制任何教程项目代码。

## 固定技术基线

- Java 17、Spring Boot 3.5.16 保持不变。
- 只在 `gateway-core` 加入 Boot 依赖管理版本的 `io.lettuce:lettuce-core`，使用 Lettuce 异步 API。
- 不引入 Spring Data Redis、Redisson、Jedis、Sentinel 或 Spring Cloud Gateway。限流领域模型和过滤器不得依赖 Lettuce 类型；Redis 客户端、Lua 执行和连接生命周期只出现在基础设施适配层。
- 本地 Redis 使用 `redis:8.12.0-alpine`。Redis 地址、用户名和密码只能通过环境变量注入，不提交真实凭据或可用默认密码。
- 自动化测试不得依赖真实 Redis、Docker、固定外部端口或公网；真实 Redis 只用于手动演练。

## 路由限流策略

路由新增可选 `rate-limit` 对象。缺失表示该路由不限流；一旦出现，全部字段必填，不使用隐含默认值：

```yaml
routes:
  - route-id: demo-http
    path-pattern: /api/demo/**
    methods: [GET, POST]
    upstream-uri: lb://demo-provider
    strip-prefix: 2
    auth-policy: API_KEY
    rate-limit:
      capacity: 20
      refill-tokens: 10
      refill-period: 1s
      dimension: OWNER
```

Nacos JSON 使用同一字段语义，周期用整数毫秒表达，避免 JSON 中出现含糊的时长字符串：

```json
"rate-limit": {
  "capacity": 20,
  "refill-tokens": 10,
  "refill-period-ms": 1000,
  "dimension": "OWNER"
}
```

字段规则：

- `capacity`：桶容量，范围 1～1,000,000；
- `refill-tokens`：每个周期补充的令牌数，范围 1～1,000,000；
- `refill-period` / `refill-period-ms`：补充周期，范围 100ms～1d；
- `dimension`：只允许 `ROUTE`、`API_KEY`、`OWNER`、`CLIENT_IP`；
- 每请求固定消耗 1 个令牌。容量表示允许的突发量，长期速率由 `refill-tokens / refill-period` 决定；
- `API_KEY` 和 `OWNER` 维度只能用于 `auth-policy: API_KEY` 的路由。公开路由使用这两种维度必须在配置编译阶段拒绝，不能等请求到达后才发现没有身份；
- `ROUTE` 表示同一路由共享一个桶；`CLIENT_IP` 按路由和客户端 IP 分桶；
- `CLIENT_IP` 只能使用 Netty 连接的远端地址，不信任客户端提交的 `X-Forwarded-For`。可信代理链解析不在本任务范围内；
- 策略属于完整配置候选和运行时快照。请求继续使用进入处理器时固定的快照，热更新只影响后续请求；
- 静态来源修订摘要必须包含限流策略，Nacos 来源继续使用完整内容摘要；
- JSON 解析器对嵌套 `rate-limit` 对象同样严格拒绝未知字段、重复字段、缺失字段和类型错误，错误只报告字段位置与安全原因。
- Nacos JSON 的 `schemaVersion` 保持为 1。`rate-limit` 是可选新增字段，旧 JSON 无需迁移并继续有效；不因本任务升级到版本 2。
- 默认 `application.yml` 的 demo 路由不添加 `rate-limit`，保持默认启动不依赖 Redis。限流 YAML 示例只放在文档和手动演练参数中。
- `deploy/nacos/argusgate-gateway.json` 主示例不加入 `rate-limit`，避免既有 Nacos 演练额外依赖 Redis；只在 `docs/config-reference.md` 提供带限流策略的 JSON 片段。

## Redis 启动配置与启用语义

新增启动配置，字段名可按现有风格微调，但语义必须明确：

```yaml
argusgate:
  redis:
    enabled: ${ARGUSGATE_REDIS_ENABLED:false}
    host: ${REDIS_HOST:127.0.0.1}
    port: ${REDIS_PORT:6379}
    username: ${REDIS_USERNAME:}
    password: ${REDIS_PASSWORD:}
    database: 0
    ssl: false
    connect-timeout: 2s
    command-timeout: 200ms
    max-in-flight: 256
    failure-mode: FAIL_OPEN
```

行为要求：

- `enabled=false` 时不创建 Redis 客户端，也不校验已经成功绑定的 Redis 参数语义；非法 host、port、database、超时、并发上限或失败模式不阻止启动。此时只要任一路由声明 `rate-limit`，初始配置必须启动失败，进程内或 Nacos 更新必须拒绝并保留旧快照；错误指出路由 ID 和缺少 Redis 限流能力。不得静默忽略策略，也不得把配置错误留到请求时长期返回 503。
- 仅当 `enabled=true` 时校验 Redis 参数：host 非空且不含空白或控制字符，port 为 1～65535，database 为 0～15，`connect-timeout` 与 `command-timeout` 为 1ms～5m，`max-in-flight` 为 1～65536，`failure-mode` 只能为 `FAIL_OPEN` 或 `FAIL_CLOSED`。用户名可以为空，密码通过环境变量注入；错误和日志不得回显密码。
- 启用后启动阶段必须在连接超时内完成一次 Redis 连通性检查。初始连接或鉴权失败应使应用启动失败，避免网关在限流完全未生效时被误认为已受保护。
- 启动成功后的运行中断连、命令超时和连接恢复按 `failure-mode` 处理，不退出网关。
- Redis 连接参数和失败模式是启动配置，不从 Nacos 热更新；只有路由限流策略随完整配置热更新。
- 应用关闭时停止接收新的限流检查，取消或等待有界的在途检查，并关闭 Lettuce 客户端和连接。关闭后到达的请求不得重新创建客户端。

## 过滤器顺序与维度身份

过滤器顺序固定为：

```text
AccessLog -> Route -> ApiKey -> RateLimit -> Terminal
```

原因：

- 先路由才能知道策略；
- 先鉴权才能得到可信 `keyId` 和 `owner`，未认证请求不得消耗已认证身份的令牌；
- 限流在终端调用前执行，超限请求不得选择实例或调用上游；
- 401、403、404、405 不消耗令牌。

维度值规则：

- `ROUTE`：只按路由分桶；
- `API_KEY`：按路由和可信 `keyId` 分桶，同一 owner 的多把 Key 分别计数；
- `OWNER`：按路由和可信 `owner` 分桶，Key 轮换不能绕过限流；
- `CLIENT_IP`：按路由和连接远端 IP 分桶，不使用转发头。正常 Netty 请求应始终有远端地址；仅当远端地址为 null 或空白时归一为 `unknown` 并共享该路由的 unknown 桶，不伪造 IP，也不因此返回 500；
- Redis Key 不直接拼接原始 `keyId`、`owner` 或 IP。对路由 ID、维度类型和维度值做无歧义编码后计算 SHA-256，Key 形如 `argusgate:ratelimit:v1:<digest>`；
- Redis Key 不包含配置版本。配置热更新不能通过换 Key 重置已有桶；
- 访问日志只记录维度类型和结果，不记录原始 IP、Key 明文、完整 Redis Key 或凭据。

## Lua 令牌桶语义

使用一份版本化 Lua 脚本完成单 Key 的原子读、补令牌、判断、扣减和过期设置。不得用 Java 侧 `GET` 后再 `SET`，也不得把补令牌和扣减拆成多次往返。

脚本至少保存：

- 当前令牌数，允许小数；
- 上次更新时间；
- 上次生效的容量和补充速率，或等价的策略标识。

语义要求：

- 使用 Redis 服务端时间计算补充量，避免多个网关实例的本地时钟偏差改变结果；
- 新桶初始为满桶。第一次请求可以消耗 1 个令牌；
- 补充量按经过时间连续计算，不做固定窗口整段重置；令牌数不得超过当前容量；
- 令牌数大于或等于 1 时原子扣减 1 并放行；小于 1 时不扣减并拒绝；
- 策略热更新后，现有令牌数先按新容量截断。容量或补充速率变化时，不得把新速率追溯应用到策略变更前的整段 elapsed 时间；脚本应识别策略变化并以当前服务端时间为新的计算起点；
- 维度类型变化会形成新桶；只改容量或补充速率不换 Key、不清零已有令牌；
- Key 设置有限 TTL。TTL 至少覆盖桶从空补满所需时间并留有余量，长期不活跃的桶自动清理；每次成功执行脚本都刷新合理 TTL；
- 脚本返回结构化结果，至少包含是否放行、剩余令牌、重试等待毫秒数和桶恢复满额的等待时间或等价信息；
- Java 侧严格校验脚本返回的类型、范围和一致性。非法返回按 Redis 故障处理，不把异常堆栈或原始返回值暴露给客户端；
- 优先使用 `EVALSHA`，收到 `NOSCRIPT` 时加载脚本并重试一次。脚本重载不得无限重试，也不得在结果未知时重复扣减；
- 命令超时后结果可能未知：脚本可能已经扣减。不得自动重试同一请求，也不得承诺退款。文档明确这一边界。

## 响应与日志

超限响应：

- HTTP `429`；
- JSON code 为 `RATE_LIMITED`，带 `X-Trace-Id`；
- `Retry-After` 为向上取整后的秒数，最小为 1；
- 不调用上游，不暴露 Redis 地址、Key、维度原值或内部拓扑。

限流响应头：

- 已执行限流判断的放行和拒绝响应都设置 `X-RateLimit-Limit`、`X-RateLimit-Remaining` 和 `X-RateLimit-Reset`；
- `Limit` 为当前容量，`Remaining` 为剩余令牌向下取整且不小于 0，`Reset` 为桶恢复满额的 Unix 秒时间；
- 下游若返回同名响应头，网关必须覆盖而不是重复追加，避免客户端读到两套值；
- 未配置限流、鉴权失败或路由失败的响应不伪造限流头；
- Redis 故障降级放行时不伪造剩余量和重置时间。

访问日志新增字段及取值约定：

- `rateLimitOutcome` 使用小写值：`not_applicable`、`allowed`、`rejected`、`degraded`；
- `rateLimitDimension` 使用枚举大写值 `ROUTE`、`API_KEY`、`OWNER`、`CLIENT_IP`，未配置限流或维度未知时为 `-`；
- `rateLimitRemaining` 记录剩余令牌向下取整后的整数，未配置限流或降级时为 `-`；
- `FAIL_OPEN` 放行和 `FAIL_CLOSED` 返回 503 都记录 `rateLimitOutcome=degraded`。其中 `FAIL_CLOSED` 同时记录 `errorCode=RATE_LIMIT_UNAVAILABLE`；`rejected` 只表示令牌不足导致的 429，不把 Redis 故障混入超限口径；
- 降级时只要维度已知就记录维度，`rateLimitRemaining=-`；
- 不记录原始维度值、Redis Key、密码或完整脚本参数。

Redis 连接状态日志只在状态变化时记录，并包含最后一次成功检查时间或等价信息；不得每个请求都刷相同连接错误。

## Redis 故障与并发边界

`failure-mode` 只允许：

- `FAIL_OPEN`：Redis 不可用、命令超时、脚本返回非法或本地并发上限已满时放行请求，并把结果记为 `degraded`；
- `FAIL_CLOSED`：上述情况拒绝请求，返回 `503` 和 code `RATE_LIMIT_UNAVAILABLE`，带 `X-Trace-Id`，不调用上游。访问日志记录 `rateLimitOutcome=degraded` 和 `errorCode=RATE_LIMIT_UNAVAILABLE`，不记录为 `rejected`。

其他要求：

- 默认使用 `FAIL_OPEN`，但必须在配置参考和架构文档中说明它优先保证可用性、故障期间不能保证限流强度；`FAIL_CLOSED` 优先保护下游，但会把 Redis 故障放大为限流路由不可用；
- 未配置限流的路由不受 Redis 故障影响；
- 限流检查必须异步完成，Netty EventLoop 不得等待 Redis；
- `max-in-flight` 限制同时执行的限流检查数量。达到上限时不无界排队，立即按失败模式处理；
- 在途许可在成功、失败、超时和取消时都只能释放一次；
- 客户端取消时取消尚未完成的限流 Future。脚本已经执行时不退款；
- Redis 恢复后后续请求自动恢复正常判断，不需要重启网关；
- 本任务不实现 Redis 熔断器、本地令牌桶兜底、请求排队或自动重试。熔断属于任务 007。

## 结构要求

建议边界如下，类名可根据实现需要微调：

```text
gateway-model/
  route/                 # Route 与 RateLimitPolicy、维度契约
gateway-core/
  ratelimit/             # 限流过滤器、维度解析、结果与失败策略
  ratelimit/redis/       # Lettuce 适配、Lua 脚本加载与执行
  config/                # 启动配置、候选编译与快照装配
  filter/                # 显式过滤器顺序与访问日志
deploy/redis/            # 本地 Redis Compose 与演练说明
```

具体要求：

- 限流策略和维度是领域契约，不依赖 Lettuce、Netty 或 Spring 类型；
- 过滤器只依赖限流检查边界和请求上下文，不直接拼 Redis Key 或执行 Lua；
- 不把 Redis 回调、Lua 解析、维度解析和失败策略全部塞进 `GatewayConfiguration`；
- 不新增万能 `common` 包。Redis 适配边界应能用假实现替换，以便脱离真实 Redis 测试过滤器和故障语义；
- Lua 脚本作为版本化资源文件保存，不在 Java 字符串中散落多份副本。
- 新增 `GatewayConfigCapabilities(serviceDiscovery, rateLimit)` record 表达配置编译所需能力，让启动、静态更新、Nacos 启动和 Nacos 热更新共用同一套能力校验；保留现有构造器或提供兼容重载，避免为内部构造方式大范围改测试。不得继续靠增加散落的 boolean 参数传递能力。

## 本地 Redis 环境

在 `deploy/redis/` 提供 Docker Compose 和说明：

- 固定 `redis:8.12.0-alpine`；
- 只向 `127.0.0.1:6379` 发布端口；
- 密码必须由本地环境变量提供，仓库中不写真实值或可直接使用的默认密码；
- 限流状态是短期运行状态，本地演练不要求持久化。文档说明重启 Redis 会清空桶状态；
- README 说明如何生成本地密码、启动 Redis、启用网关限流、查看桶 Key 的安全方式和停止环境；
- 文档明确本地 Compose 不是生产部署，生产环境需要鉴权、网络隔离、TLS 和高可用设计。

## 测试要求

自动化测试不得依赖真实 Redis、Docker、固定外部端口或公网。Lua 自动化边界固定为：使用假 `RedisScriptExecutor` 和测试用参考模型验证脚本参数、返回解析、`NOSCRIPT`、并发许可、超时与取消；真实 Lua 语义只在本地 Redis 手动演练中验证并记录。不引入 Lua 解释器、Testcontainers 或嵌入式 Redis。至少包含：

1. **策略与配置**
   - YAML 和 Nacos JSON 的合法策略能进入同一配置快照；
   - 缺失字段、未知字段、重复字段、类型错误、容量和周期越界、未知维度被拒绝；
   - 公开路由使用 `API_KEY` 或 `OWNER` 维度被拒绝；
   - Redis 禁用但路由声明策略时，初始配置启动失败，热更新保留旧快照且不消耗版本号；Redis 禁用且无路由策略时，已绑定的非法 Redis 参数不阻止启动；Redis 启用时逐项校验 host、port、database、超时、并发上限和失败模式范围；
   - Nacos `schemaVersion: 1` 的旧 JSON 和带可选 `rate-limit` 的新 JSON 都有效；默认 `application.yml` demo 路由与 `deploy/nacos/argusgate-gateway.json` 主示例均不声明限流策略；
   - 策略热更新后新请求使用新策略，在途请求继续使用旧快照；
   - 静态来源修订摘要随策略变化而变化。

2. **维度与过滤器**
   - `ROUTE`、`API_KEY`、`OWNER`、`CLIENT_IP` 分别形成预期分桶；
   - 同一 owner 的两把 Key 在 `OWNER` 维度共享桶，在 `API_KEY` 维度互不影响；
   - `CLIENT_IP` 忽略伪造的 `X-Forwarded-For`，远端地址缺失时进入共享 `unknown` 桶；
   - 401、403、404、405 不调用限流器、不消耗令牌；
   - 超限不调用上游，返回 429、统一 JSON、`Retry-After` 和限流头；
   - 放行响应覆盖下游同名限流头，不重复追加。

3. **令牌桶与 Lua 适配**
   - 脚本参数、Key 摘要和返回解析正确，非法返回按故障处理；
   - `EVALSHA` 的 `NOSCRIPT` 只触发一次脚本加载和重试；
   - 新桶、连续补充、容量截断、策略变化不追溯补令牌、TTL 和重试等待计算有确定性证据；
   - 并发请求对同一桶的放行数量不超过容量与期间补充量，拒绝请求不扣减；
   - 不同维度互不影响。

4. **故障与资源边界**
   - Redis 断连、命令超时、非法脚本返回和并发上限已满时，`FAIL_OPEN` 放行并记录 `rateLimitOutcome=degraded`、已知维度和 `rateLimitRemaining=-`；
   - 相同故障在 `FAIL_CLOSED` 下返回 503 且不调用上游，访问日志记录 `rateLimitOutcome=degraded` 与 `errorCode=RATE_LIMIT_UNAVAILABLE`，不记录为 `rejected`；
   - 未限流路由不受 Redis 故障影响；
   - Redis 恢复后后续请求恢复正常判断；
   - 取消、超时和异常路径都只释放一次在途许可；
   - 关闭后不再创建连接或执行新的限流检查；
   - 日志不包含 Redis 密码、原始 IP、Key 明文或完整 Redis Key。

5. **回归**
   - 现有转发、401、403、404、405、413、502、503、504 行为不回归；
   - Nacos 配置热更新、服务发现和负载均衡不回归。

## 手动验证

使用 `deploy/redis/` 的 Compose 启动 Redis。策略热更新通过现有唯一热更新入口完成：同时启动 Redis 与 Nacos，发布完整 JSON 修改容量或补充速率，不用进程内测试入口代替手动热更新证据。`failure-mode` 是启动配置，切换 `FAIL_OPEN` 与 `FAIL_CLOSED` 必须重启网关，手动演练分两次运行。完成：

1. 给 demo 路由配置容量 5、每 10 秒补充 1 个令牌的 `OWNER` 策略；
2. 在桶为满且补充量可忽略的短时间内并发发送 20 次同 owner 请求，确认恰好 5 次放行、15 次返回 429，并记录状态分布；
3. 使用另一 owner 请求，确认其桶不受影响；
4. 等待补充后再次请求，确认恢复放行，并核对 `Retry-After` 与限流头；
5. 通过 Nacos 发布完整 JSON 热更新容量或补充速率，确认不重启网关即可生效，且已有桶不被无故清零；
6. 停止 Redis，分别在两次网关运行中验证 `FAIL_OPEN` 放行和 `FAIL_CLOSED` 返回 503，并核对两者访问日志均为 `degraded`；未限流路由在两种模式下都继续工作；
7. 重启 Redis，确认网关自动恢复限流判断；
8. 记录命令、关键日志和结果，但不得记录真实密码、Token 或 API Key。

## 文档更新

- 更新 `README.md`：当前状态、Redis 启用方式、本地验证入口和未实现能力；
- 更新 `docs/config-reference.md`：Redis 启动参数、路由 `rate-limit` 字段、维度语义、429/503 错误、响应头和日志字段；
- 更新 `docs/architecture.md`：过滤器顺序、令牌桶算法、Lua 原子性、Key 设计、策略热更新、故障模式和并发边界；
- 在架构文档中用自己的话说明：
  - 为什么选择令牌桶而不是固定窗口；
  - 为什么补令牌、判断和扣减必须在同一 Lua 脚本中；
  - 为什么使用 Redis 服务端时间；
  - 为什么 `OWNER` 与 `API_KEY` 维度要分开；
  - 为什么 `CLIENT_IP` 不信任 `X-Forwarded-For`；
  - `FAIL_OPEN` 与 `FAIL_CLOSED` 各自保护什么、牺牲什么；
  - 为什么命令超时后不自动重试或退款。

## 明确不做

- 不实现滑动窗口、漏桶、并发连接数限制、请求排队或本地限流兜底；
- 不实现 Redis Cluster、哨兵、主从切换或多 Redis 数据源；
- 不实现熔断、主动健康检查、上游重试或失败实例摘除；这些属于任务 007；
- 不实现 LLM Token 配额、成本计量、配额预扣和校正；这些属于任务 013；
- 不实现限流管理端、策略发布 API、历史版本或审计；
- 不提交真实 Redis 密码、Token、API Key 或可用哈希；
- 不提交 Git，除非用户明确要求。

## 验收

依次运行并报告结果：

```bash
mvn test
git diff --check
git status --short
```

验收标准：

1. `mvn test` 全部通过，且不依赖真实 Redis 或 Docker。
2. 路由策略可通过 YAML 和 Nacos JSON 配置并原子热更新；非法策略或 Redis 禁用时声明策略不会破坏旧快照。
3. 同一桶并发请求不超发，不同维度互不影响，拒绝请求不扣减令牌。
4. 超限返回 429 和正确限流头，且不调用上游；401、403、404、405 不消耗令牌。
5. Redis 运行中断连时按显式失败模式降级，恢复后自动恢复；未限流路由不受影响。
6. 限流检查不阻塞 EventLoop，在途并发有界，取消、超时和关闭路径不泄漏许可或连接。
7. 本地 Compose 完成并发突发、维度隔离、补充恢复、Nacos 策略热更新和 Redis 断连演练，并记录实际分布；真实 Lua 语义以该演练记录为证据，自动化测试不依赖真实 Redis。
8. 文档能说明令牌桶、Lua 原子性、维度选择、Key 设计和故障取舍。
9. 汇报改动文件、测试结果、手动验证结果和未完成项。
