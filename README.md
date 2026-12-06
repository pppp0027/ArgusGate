# ArgusGate

ArgusGate 是独立重写的 Java API / LLM 网关，目标是实现可讲清、可测试、可压测的网关核心链路。

当前状态：已实现最小 HTTP 转发、异步过滤器链、API Key 鉴权与路由权限控制、进程内配置快照原子更新、可选的 Nacos 配置来源与 `lb://` 服务发现，以及可选的 Redis Lua 令牌桶限流。每个请求固定一份路由与 Key 快照，更新只影响后续进入处理器的请求；非法候选保留旧配置且不消耗版本号。默认仍从 `application.yml` 加载静态配置；设置 `ARGUSGATE_NACOS_ENABLED=true` 后，网关从 Nacos 读取整份 JSON，并按通知热更新路由、Key 与路由限流策略。`lb://服务名` 目标按服务维护实例目录与平滑加权轮询，选不到实例返回 503。请求经访问日志、路由匹配、鉴权、限流后转发到 `demo-provider`，原始 Key 不传给下游。限流默认关闭；启用后多实例共享 Redis 桶，超限返回 429，Redis 故障按 `FAIL_OPEN`/`FAIL_CLOSED` 显式降级。熔断、上游失败重试、主动健康检查和 LLM 转发尚未实现。

## 技术基线

Java 17、Spring Boot 3.5.16、Maven，根包为 `com.pppp.argusgate`，项目版本为 `0.1.0-SNAPSHOT`。

## 模块

| 部分 | 职责 | 项目内依赖 |
|---|---|---|
| `gateway-model` | 跨上下文共享的完整配置候选、Route、鉴权策略、限流策略、ApiKey 与可信身份契约 | 无 |
| `gateway-core` | 流量治理；当前已实现 Netty 入口、配置快照与原子更新、Nacos 配置来源、服务发现与平滑加权轮询、路由、过滤器链、API Key 鉴权、Redis 令牌桶限流、访问日志与 HTTP 转发 | `gateway-model` |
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
- [架构与统一语言](docs/architecture.md)
- [配置参考](docs/config-reference.md)
- [本地 Redis 限流演练](deploy/redis/README.md)
- [压测记录](docs/benchmark.md)
- [故障演练](docs/fault-drills.md)
