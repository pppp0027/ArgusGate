# ArgusGate

ArgusGate 是独立重写的 Java API / LLM 网关，目标是实现可讲清、可测试、可压测的网关核心链路。

当前状态：已实现 HTTP 转发、异步过滤器链、API Key 鉴权与路由权限、配置快照原子更新、可选 Nacos 配置与 `lb://` 服务发现、可选 Redis Lua 令牌桶限流，以及路由单次超时、有限重试、三态熔断和实例被动健康。请求经访问日志、路由、鉴权、限流后进入终端容错编排，原始 Key 不传给下游。默认从 `application.yml` 加载静态配置；启用 Nacos 后只读取完整 JSON，原子热更新路由、Key、限流与容错策略。非法候选保留旧配置且不消耗版本号；在途请求固定旧快照的超时和重试策略，熔断器共享状态使用当前已发布策略。

只有 `GET`、`HEAD`、`OPTIONS` 会在明确的瞬时失败后有限重试；总尝试次数和从终端开始的总时限都有上界。`lb://` 重试排除已尝试实例，实例按每次真实调用结果摘除，并在到期后以单个真实请求探测恢复。熔断按路由、按逻辑请求记录一次最终结果，打开时返回 `503 CIRCUIT_OPEN`；没有可选实例返回 `503 SERVICE_UNAVAILABLE`。默认 demo 路由不配置 `resilience`，继续使用全局响应超时、不重试、不启用熔断；服务目标仍执行被动健康。限流默认关闭，启用后多实例共享 Redis 桶，超限返回 429，Redis 故障按 `FAIL_OPEN`/`FAIL_CLOSED` 降级。主动探活、Dubbo 和 LLM 转发留待后续任务。

## 技术基线

Java 17、Spring Boot 3.5.16、Maven，根包为 `com.pppp.argusgate`，项目版本为 `0.1.0-SNAPSHOT`。

## 模块

| 部分 | 职责 | 项目内依赖 |
|---|---|---|
| `gateway-model` | 跨上下文共享的完整配置候选、Route、鉴权/限流/容错策略、ApiKey 与可信身份契约 | 无 |
| `gateway-core` | 流量治理；Netty 入口、配置快照、Nacos 配置与发现、平滑加权轮询、路由、鉴权、Redis 限流、超时重试、路由熔断、实例被动健康、访问日志与 HTTP 转发 | `gateway-model` |
| `gateway-center` | 配置管理、版本发布与回滚（后续任务实现） | `gateway-model` |
| `gateway-sdk` | 下游注解扫描与自动注册（后续任务实现） | 无 |
| `demo-provider` | 示例下游应用，当前提供 `/echo/**` 回显接口 | `gateway-sdk` |
| `deploy` | 部署文件，包含本地 Nacos、本地 Redis Compose 与演练说明，不是 Maven 模块 | 无 |

## 构建与测试

在仓库根目录运行，需要 Java 17、Maven 及访问依赖仓库的网络：

```bash
mvn clean verify
```

测试覆盖过滤器顺序、短路、异常与取消传播、API Key 状态与权限、配置校验、日志脱敏及原有转发行为；同时覆盖 Nacos JSON 严格解析、双摘要去重、通知合并、服务订阅代次与重试、实例过滤、平滑加权轮询并发分布、`lb://` 解析及 503/502/504 映射。限流测试使用假 `RedisScriptExecutor` 和测试参考模型覆盖策略解析、维度分桶、429/限流头、`FAIL_OPEN`/`FAIL_CLOSED`、`NOSCRIPT` 单次重载、并发上限、超时、取消、关闭与许可释放；不依赖真实 Redis、Docker、Lua 解释器或固定外部端口。真实 HTTP 集成测试使用随机端口，不依赖外部网络或真实 Nacos。访问日志中的 `configVersion` 对应请求实际使用的配置；Nacos 与 Redis 真实环境演练分别记录在 `deploy/nacos/README.md` 和 `deploy/redis/README.md`。测试中的固定 Key 均是显式测试值，应用启动测试自行覆盖测试哈希，无需设置本地演示环境变量。

## 本地运行与验证

先打包两个应用：

```bash
mvn -pl demo-provider -am package -DskipTests
mvn -pl gateway-core -am package -DskipTests
```

在第一个终端启动示例下游：

```bash
java -jar demo-provider/target/demo-provider-0.1.0-SNAPSHOT.jar
```

在第二个终端生成随机的本地演示 Key，计算哈希并设置环境变量（需要 OpenSSL 与 `sha256sum`）：

```bash
ARGUSGATE_DEMO_API_KEY="$(openssl rand -hex 32)"
export ARGUSGATE_DEMO_API_KEY_HASH="$(printf '%s' "$ARGUSGATE_DEMO_API_KEY" | sha256sum | cut -d ' ' -f 1)"

java -jar gateway-core/target/gateway-core-0.1.0-SNAPSHOT.jar > /tmp/argusgate-core.log 2>&1 &
ARGUSGATE_GATEWAY_PID=$!
```

明文仅保留在当前 shell 变量中，网关通过环境变量读取哈希。示例 Key 仅限本地使用，不要复用为生产凭据，也不要将明文或实际哈希写入仓库。未设置哈希时，网关会启动失败。查看 `/tmp/argusgate-core.log`，确认监听启动后，在同一终端验证：

```bash
# 无 Key：401，并带 WWW-Authenticate
curl -i 'http://localhost:8080/api/demo/echo/hello?name=argus'

# 有效 Key：200，回显 apiKeyId=local-demo、owner=local
curl -i 'http://localhost:8080/api/demo/echo/hello?name=argus' \
  -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY"

curl -i -X POST 'http://localhost:8080/api/demo/echo' \
  -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"message":"hello"}'

# 路由匹配先于鉴权：404
curl -i 'http://localhost:8080/not-found'
```

网关监听 `8080`，示例下游监听 `8082`。带 Key 的 GET 转发为 `GET /echo/hello?name=argus`，POST 转发为 `POST /echo`。下游只收到网关生成的身份头，收不到 `X-API-Key`；身份有效但没有路由权限时返回 403。每条路由必须显式声明 `auth-policy: API_KEY` 或 `NONE`，详情见配置参考。

验证后在第二个终端停止网关并清除演示变量；第一个终端使用 Ctrl+C 停止示例下游：

```bash
kill "$ARGUSGATE_GATEWAY_PID"
unset ARGUSGATE_DEMO_API_KEY ARGUSGATE_DEMO_API_KEY_HASH ARGUSGATE_GATEWAY_PID
```

### 超时、重试、熔断与实例健康

路由通过可选 `resilience` 配置单次完整响应超时、最多 3 次尝试和按路由隔离的计数窗口熔断；实例健康启动参数默认是连续失败 3 次、首次摘除 30 秒、最长摘除 5 分钟。配置格式、范围、缺省行为、错误码与日志字段见 [配置参考](docs/config-reference.md)，状态机、并发边界与取舍见 [架构](docs/architecture.md)。

使用真实 Nacos 3.3.0、Redis 8.12.0 和两个 `demo-provider` 实例的操作步骤、实测证据与验证边界见 [故障演练](docs/fault-drills.md)。任务 007.1 已于 2026-12-06 完成全部 10 项手动故障演练（正常双实例路由与热更新、GET 换实例重试与限流单次扣减、被动摘除与退避翻倍恢复、静态死目标熔断打开与半开恢复、POST 单次尝试、全部下线返回 `503 SERVICE_UNAVAILABLE` 且不计熔断、以及全量清理），并将脱敏证据归档在 [故障演练](docs/fault-drills.md)；既有 Nacos、Redis 历史演练继续保留在各自部署文档中。仓库默认 YAML 和 Nacos 主示例的 demo 路由均不加入 `resilience`，演练配置只写入本地临时副本并发布。

### Redis 令牌桶限流

本地 Redis 8.12.0 的 Compose、随机密码生成、网关启用方式、并发突发与维度隔离、Nacos 策略热更新、`FAIL_OPEN`/`FAIL_CLOSED` 断连演练和安全查看桶 Key，见 [deploy/redis/README.md](deploy/redis/README.md)。限流默认关闭，默认 `application.yml` 的 demo 路由不含 `rate-limit`，普通启动不依赖 Redis；需要演练时通过 Nacos 完整 JSON 为路由增加 `rate-limit`，并用环境变量启用 Redis。真实 Lua 语义以该手动演练记录为证据，自动化测试不连接 Redis。Redis 地址、用户名和密码只通过环境变量注入，不写入仓库或日志。

### Nacos 配置与服务发现

本地 Nacos 3.3.0 的启动、鉴权初始化、完整 JSON 发布、双实例负载分布、实例上下线、配置热更新、非法与重复配置以及断连恢复演练，见 [deploy/nacos/README.md](deploy/nacos/README.md)。Nacos 默认关闭，静态 YAML 模式不接受 `lb://` 目标；启用后网关只从 Nacos 读取路由与 Key，启动读取失败不会回退到 YAML 或 SDK 磁盘缓存。凭据与本地演示 Key 只通过环境变量传入，不写入仓库或日志。

## 项目文档

- [项目规则](CLAUDE.md)
- [Git 提交说明规范](docs/commit-convention.md)
- [项目路线图](docs/roadmap.md)
- [任务 001：初始化骨架](docs/tasks/001-init-skeleton.md)
- [任务 002：最小 HTTP 转发](docs/tasks/002-minimal-http-forwarding.md)
- [任务 003：过滤器链与 API Key 鉴权](docs/tasks/003-filter-chain-api-key-auth.md)
- [任务 004：路由配置模型与原子更新](docs/tasks/004-route-config-atomic-update.md)
- [任务 005：Nacos 配置与服务发现](docs/tasks/005-nacos-config-discovery.md)
- [任务 006：Redis Lua 令牌桶限流](docs/tasks/006-redis-lua-rate-limit.md)
- [任务 007：超时、重试、熔断与实例健康](docs/tasks/007-timeout-retry-circuit-breaker-instance-health.md)
- [架构与统一语言](docs/architecture.md)
- [配置参考](docs/config-reference.md)
- [本地 Redis 限流演练](deploy/redis/README.md)
- [压测记录](docs/benchmark.md)
- [故障演练](docs/fault-drills.md)
