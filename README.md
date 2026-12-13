# ArgusGate

ArgusGate 是独立重写的 Java API / LLM 网关，目标是实现可讲清、可测试、可压测的网关核心链路。

当前状态：已实现 HTTP 转发、异步过滤器链、API Key 鉴权与路由权限、配置快照原子更新、可选 Nacos 配置与 `lb://` 服务发现、可选 Redis Lua 令牌桶限流，以及路由单次超时、有限重试、三态熔断和实例被动健康。任务 008 增加了独立管理面、liveness/readiness、冻结的 Prometheus 指标契约、只读配置快照端点、有界优雅关闭，以及 Docker / Compose / Prometheus 部署文件。请求经访问日志、路由、鉴权、限流后进入终端容错编排，原始 Key 不传给下游。默认从 `application.yml` 加载静态配置；启用 Nacos 后只读取完整 JSON，原子热更新路由、Key、限流与容错策略。非法候选保留旧配置且不消耗版本号；在途请求固定旧快照的超时和重试策略，熔断器共享状态使用当前已发布策略。

普通 HTTP 与 Dubbo 仅对 `GET`、`HEAD`、`OPTIONS` 的瞬时失败做有限重试，Dubbo 还要求 `idempotent=true`。路由熔断按逻辑请求记录一次最终结果。服务发现支持被动健康探测、重试排除已尝试实例，以及按版本稳定分桶与灰度回退。任务 011 的独立配置中心使用 PostgreSQL 保存不可变版本、发布状态、Outbox、审计和幂等记录，工作器通过 Nacos CAS 发布并回读确认。网关仍直接读取 Nacos。

## LLM 网关

任务 013 支持 OpenAI 兼容的 `POST /v1/chat/completions`。客户端用 Bearer 或 `X-API-Key` 访问获授权的逻辑模型。网关在 Redis 按 UTC 日预扣 Token，结束时按用量校正并计算成本。主部署在首个完整事件前失败时可切换一次。流式响应逐事件透传，客户端断开会取消上游。

默认关闭。启用前请阅读[配置契约](docs/config-reference.md#argusgatellm)、[部署示例](deploy/llm/README.md)与[观测说明](docs/observability.md#8-llm-观测)。本地测试使用随机端口假模型和假配额适配器，另有离线 Lua 脚本契约测试。任务 013 未执行真实收费模型、Redis、Compose 或 Nacos 发布演练。

## 技术基线

Java 17、Spring Boot 3.5.16、Dubbo 3.3.7、Maven，根包为 `com.pppp.argusgate`，项目版本为 `0.1.0-SNAPSHOT`。

## 模块

| 部分 | 职责 | 项目内依赖 |
|---|---|---|
| `gateway-model` | 跨上下文共享的完整配置候选、Route、鉴权/限流/容错策略、ApiKey 与可信身份契约 | 无 |
| `gateway-core` | 流量治理；Netty 入口、配置快照、Nacos 配置与发现、平滑加权轮询、路由、鉴权、Redis 限流、灰度分流、超时重试、路由熔断、实例被动健康、访问日志、HTTP 转发与 Dubbo 泛化调用、独立管理面与观测 | `gateway-model` |
| `gateway-center` | 配置管理、版本、发布、回滚、审计与 Nacos CAS 发布工作器 | `gateway-model` |
| `gateway-sdk` | 下游端点注解扫描、校验、Nacos 批量注册与客户端生命周期 | 无 |
| `demo-provider` | 示例下游应用，提供 `/echo/**` 与可选 Dubbo echo/add/fail/delay 服务 | `gateway-sdk` |
| `deploy` | 部署文件，包含完整本地 Compose、Nacos、Redis、Prometheus 抓取配置与演练说明，不是 Maven 模块 | 无 |

## 构建与测试

在仓库根目录运行，需要 Java 17、Maven 及访问依赖仓库的网络：

```bash
mvn clean verify
```

测试覆盖过滤器顺序、短路、异常与取消传播、API Key 状态与权限、配置校验、日志脱敏及原有转发行为；同时覆盖 Nacos JSON 严格解析、双摘要去重、通知合并、服务订阅代次与重试、实例过滤、平滑加权轮询并发分布、`lb://` 解析及 503/502/504 映射。限流测试使用假 `RedisScriptExecutor` 和测试参考模型覆盖策略解析、维度分桶、429/限流头、`FAIL_OPEN`/`FAIL_CLOSED`、`NOSCRIPT` 单次重载、并发上限、超时、取消、关闭与许可释放；不依赖真实 Redis、Docker、Lua 解释器或固定外部端口。真实 HTTP 集成测试使用随机端口，不依赖外部网络或真实 Nacos。任务 008 还覆盖管理面/业务面隔离、健康判定、指标标签与 gauge 清理、配置快照、访问日志单行脱敏、有界优雅关闭，以及 Compose / Prometheus / Dockerfile 静态校验；不依赖 Docker daemon、Prometheus 或真实 Nacos。访问日志中的 `configVersion` 对应请求实际使用的配置；Nacos 与 Redis 真实环境演练分别记录在 `deploy/nacos/README.md` 和 `deploy/redis/README.md`。测试中的固定 Key 均是显式测试值，应用启动测试自行覆盖测试哈希，无需设置本地演示环境变量。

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

### 管理面、健康检查与指标

业务端口仍是 `8080`，管理面默认只监听 `127.0.0.1:18081`，两者互不暴露对方路由。网关启动后可查看：

```bash
curl -fsS http://127.0.0.1:18081/actuator/health
curl -fsS http://127.0.0.1:18081/actuator/health/liveness
curl -fsS http://127.0.0.1:18081/actuator/health/readiness
curl -fsS http://127.0.0.1:18081/actuator/configsnapshot
curl -fsS http://127.0.0.1:18081/actuator/prometheus
```

liveness 只反映进程和 Netty 生命周期；Nacos、Redis 或下游运行期故障不会触发重启。readiness 在初始配置未加载、业务端口未启动或关闭过程中为非 `UP`；运行期依赖降级仍保持 `UP`，依赖详情标记 `degraded` 和最后成功时间。指标名称、标签、PromQL、访问日志字段、配置快照 JSON 和故障定位路径已冻结在 [可观测性与运维契约](docs/observability.md)。管理面没有账号体系，只能在本机或受控内网使用，不能直接暴露公网。

关闭网关时 readiness 先转为非就绪，Netty 停止接受新连接，并在 `argusgate.lifecycle.shutdown-timeout`（默认 `10s`）内等待在途请求；超时后取消剩余请求。`kill "$ARGUSGATE_GATEWAY_PID"` 会触发这一顺序。

### 完整 Compose 环境

`deploy/docker-compose.yml` 提供 gateway、两个 demo、Nacos、Redis 和 Prometheus 的本地完整环境，全部宿主机端口绑定 `127.0.0.1`，固定镜像版本，密码与 Key 哈希通过未提交的 `deploy/.env` 注入。启动顺序、Nacos 配置发布、验证入口、停止与数据卷清理见 [本地 Compose 环境](deploy/README.md)。该环境只用于开发与演练，不具备生产所需的 TLS、鉴权、高可用、备份和审计能力。

任务 008 §12 的九项真实 Compose 演练已于 2026-12-08 实际执行：完成镜像构建、6 个容器启动、健康检查、Prometheus 抓取、正常请求、限流/熔断、配置热更新、实例停止、优雅关闭与清理恢复，脱敏记录见 [故障演练](docs/fault-drills.md#任务-008-真实-compose-部署演练记录2026-12-08)。该次演练的源码快照为 `d8c9b68`，不含随后合并的 008.2.2 实现；随后已在含 008.2.2 的 `2fa4eca` 上完成定向 Compose 复测，记录见故障演练文档末节；演练使用宿主机 Compose override、内存上限和服务器侧 Maven 镜像，并临时停止原有 10 个容器，因此结论只覆盖功能与语义，不作为性能或可复现构建结论。再次执行涉及容器和配置写操作的演练仍应先取得明确批准。

### 配置中心

任务 011 已在完成 [011.1 评审修复与全量验收](docs/tasks/011.1-config-center-review-fixes.md#15-验收结果2026-12-11) 后按“代码与本地集成测试完成”关闭，新增独立部署的 `gateway-center`。中心使用 PostgreSQL 保存不可变版本、期望/确认状态、发布 Outbox、审计与幂等记录，管理 API 使用 Bearer 令牌；发布工作器按单目标执行位置和租约凭证，以 Nacos 服务端回读核对基线，再用实际原文 MD5 执行 CAS。发布成功只表示 Nacos 已确认，不表示网关实例已应用；网关仍直接读取 Nacos。任务 011 的真实 Compose / PostgreSQL / Nacos 发布演练未执行，H2 与假客户端测试不能替代真实行锁和租约交接验证。

本地 Compose 已包含固定版本 PostgreSQL 与中心；数据库端口不对宿主机发布，中心只绑定 `127.0.0.1:8081`。准备变量、启动、首次导入、创建草稿、发布、查看状态与回滚的完整示例见 [本地 Compose 环境](deploy/README.md#配置中心)。最小流程如下（令牌从本地环境读取，不写入仓库）：

```bash
# 首次接入：把 Nacos 当前完整配置导入为基线，不回写 Nacos
curl -fsS -X POST http://127.0.0.1:8081/api/v1/publication/import-current \
  -H "Authorization: Bearer $ARGUSGATE_CENTER_ADMIN_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"changeReason":"adopt existing gateway configuration"}'

# 创建草稿并发布；外层必须包住完整配置对象，expectedRevision 必须等于当前 stateRevision
python3 -c 'import json; print(json.dumps({"changeReason":"local draft","configuration":json.load(open("deploy/nacos/argusgate-gateway.json"))}))' > /tmp/argusgate-draft.json
curl -fsS -X POST http://127.0.0.1:8081/api/v1/config-versions \
  -H "Authorization: Bearer $ARGUSGATE_CENTER_ADMIN_TOKEN" \
  -H 'Idempotency-Key: local-draft-1' \
  -H 'Content-Type: application/json' \
  --data-binary @/tmp/argusgate-draft.json
```

创建接口的请求体外层是 `{"changeReason": "...", "configuration": { ...完整配置... }}`，不是裸配置对象。发布使用 `POST /api/v1/config-versions/{id}/publish`，回滚使用 `POST /api/v1/config-versions/{id}/rollback`，两者都带 `expectedRevision`。外部语义漂移进入 `CONFLICT` 后不提供强制覆盖或重新导入，需先人工把 Nacos 恢复到最近已确认版本，再重新发布或回滚。字段、状态机、摘要与 CAS 语义见 [配置参考](docs/config-reference.md#argusgatecenter配置中心) 和 [架构](docs/architecture.md#任务-011-的配置中心发布边界)。

### 灰度路由

任务 012 的代码与本地自动化测试已完成，真实 Compose/Nacos 灰度演练尚未执行。路由通过可选 `gray` 配置基线/候选版本、候选基点（`0..10000`）、`API_KEY_ID`/`OWNER`/`HEADER` 分流键和 `BASELINE`/`FAIL` 回退；分桶使用带长度前缀的 SHA-256，比例或版本改名不会让已有分流键整体换桶。灰度只在鉴权与限流成功后决定一次，重试不跨版本，候选不可用时只在原重试预算内回退基线，基线请求不会溢出到候选。下游通过既有 SDK 注解 `version` 注册 `argusgate.service.version`；demo 使用 `DEMO_SERVICE_VERSION`，Compose 中 A/B 分别为 `v1`/`v2`。配置、日志、指标、快照与演练步骤见 [配置参考](docs/config-reference.md#路由-gray-策略)、[可观测性](docs/observability.md) 和 [本地 Compose 环境](deploy/README.md)。

### 超时、重试、熔断与实例健康

路由通过可选 `resilience` 配置单次完整响应超时、最多 3 次尝试和按路由隔离的计数窗口熔断；实例健康启动参数默认是连续失败 3 次、首次摘除 30 秒、最长摘除 5 分钟。配置格式、范围、缺省行为、错误码与日志字段见 [配置参考](docs/config-reference.md)，状态机、并发边界与取舍见 [架构](docs/architecture.md)。

使用真实 Nacos 3.3.0、Redis 8.12.0 和两个 `demo-provider` 实例的操作步骤、实测证据与验证边界见 [故障演练](docs/fault-drills.md)。任务 007.1 已于 2026-12-06 完成全部 10 项手动故障演练（正常双实例路由与热更新、GET 换实例重试与限流单次扣减、被动摘除与退避翻倍恢复、静态死目标熔断打开与半开恢复、POST 单次尝试、全部下线返回 `503 SERVICE_UNAVAILABLE` 且不计熔断、以及全量清理），并将脱敏证据归档在 [故障演练](docs/fault-drills.md)；既有 Nacos、Redis 历史演练继续保留在各自部署文档中。仓库默认 YAML 的 demo HTTP 路由不加入 `resilience`，007.1 演练配置只写入本地临时副本并发布；Nacos 主示例为展示 Dubbo 超时映射，仅给 `demo-dubbo-delay` 增加 100ms 超时，不配置重试或熔断。

### SDK 自动注册

任务 010 已完成代码与本地集成测试，`demo-provider` 的 HTTP 与 Dubbo 端点均改由 `gateway-sdk` 注册。任务 010 的真实 Compose/Nacos/Redis/Dubbo 演练未执行；历史演练不能替代本次迁移验证。

下游 Spring Boot 应用引入 SDK：

```xml
<dependency>
    <groupId>com.pppp</groupId>
    <artifactId>gateway-sdk</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

在 Spring Bean 类型上声明端点。HTTP 默认使用主 Web Server 的实际监听端口：

```java
import com.pppp.argusgate.sdk.annotation.ArgusGateService;
import org.springframework.web.bind.annotation.RestController;

@ArgusGateService(service = "${spring.application.name}")
@RestController
public class EchoEndpoint {
    // HTTP 接口由应用自行实现。
}
```

启用时提供 Nacos 凭据与可被网关访问的注册 IP；SDK 默认 `enabled=false`，以下配置显式开启：

```yaml
spring:
  application:
    name: example-provider
argusgate:
  sdk:
    enabled: true
    fail-fast: true
    nacos:
      server-addr: ${NACOS_SERVER_ADDR}
      namespace: ${NACOS_NAMESPACE:public}
      username: ${NACOS_USERNAME}
      password: ${NACOS_PASSWORD}
    registration:
      ip: ${ARGUSGATE_REGISTRATION_IP}
      group: DEFAULT_GROUP
      weight: 1.0
```

注册 IP 必须显式提供 IPv4/IPv6 字面量，SDK 不自动猜测地址。`@ArgusGateService` 可重复声明，支持占位符、元注解、父类与接口注解；协议可选 `HTTP`、`HTTPS`、`DUBBO`。Dubbo 端点必须声明 `protocol=ArgusGateProtocol.DUBBO` 与实际 `port`（`1..65535`），由应用先完成服务导出；SDK 不导出 Dubbo，也不回填随机端口。只有 Dubbo 端点的应用无需引入 Web 依赖。

应用主上下文 Ready 后才创建一个 Nacos 客户端，按服务名与分组批量注册全部临时端点；关闭时逆序注销成功组，再关闭客户端。默认 `fail-fast=true`，失败组先尽力清理，再逆序回滚成功组并使启动失败。`fail-fast=false` 保留成功组、清理失败整组后继续，不增加后台重试；此时应用健康不代表网关已有可用实例，应检查安全日志和服务目录。网络异常下注销是尽力保证，远端残留可能要等客户端会话终止或心跳过期。

SDK 的停止阶段高于 Web Server 与 demo Dubbo 导出阶段；严格的先注销、后停服务顺序以清理在 Spring 停止阶段超时前完成为前提，超时后框架可能继续其它生命周期。SDK 只注册实例，不生成或发布网关路由。注解字段、元数据限制、失败组语义与 demo 环境变量映射见 [配置参考](docs/config-reference.md#argusgatesdk下游自动注册)。

### Dubbo 泛化调用

Dubbo 路由从配置读取服务名、接口、方法和参数类型，客户端只发送 JSON 参数数组。网关不依赖示例接口 JAR，继续使用现有 Nacos 服务目录选择实例，再通过直连 Reference 调用。Dubbo 注册发现关闭，Cluster 固定 `failfast`、`retries=0`；重试、熔断和实例健康由网关统一治理。Reference 缓存键只使用路由固定的单次尝试超时，不使用逐请求变化的剩余预算；每次调用持有可关闭租约，配置退役、实例移除和淘汰在最后一个租约释放后关闭。同步调用、Reference 创建和响应序列化均进入独立有界业务线程池。

按 [部署说明](deploy/README.md) 启用示例 Dubbo Provider 并发布完整 Nacos 示例配置后，在持有本地演示 Key 的终端调用：

```bash
curl -i http://127.0.0.1:8080/api/dubbo/echo \
  -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY" \
  -H 'Content-Type: application/json' -d '["hello"]'

curl -i http://127.0.0.1:8080/api/dubbo/add \
  -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY" \
  -H 'Content-Type: application/json' -d '[2,3]'
```

成功分别返回 JSON `"echo:hello"` 和 `5`。参数错误返回 400，业务或签名错误返回 502，调用超时返回 504，无实例或线程池过载返回 503。参数、返回值及业务异常消息不进入访问日志或指标。配置字段、支持类型和资源上限见 [配置参考](docs/config-reference.md)。

任务 009 的真实 Compose、服务器容器与 Nacos 发布演练未执行；本地随机端口集成测试不作为真实部署证据。

### Redis 令牌桶限流

本地 Redis 8.12.0 的 Compose、随机密码生成、网关启用方式、并发突发与维度隔离、Nacos 策略热更新、`FAIL_OPEN`/`FAIL_CLOSED` 断连演练和安全查看桶 Key，见 [deploy/redis/README.md](deploy/redis/README.md)。限流默认关闭，默认 `application.yml` 的 demo 路由不含 `rate-limit`，普通启动不依赖 Redis；需要演练时通过 Nacos 完整 JSON 为路由增加 `rate-limit`，并用环境变量启用 Redis。真实 Lua 语义以该手动演练记录为证据，自动化测试不连接 Redis。Redis 地址、用户名和密码只通过环境变量注入，不写入仓库或日志。

### Nacos 配置与服务发现

本地 Nacos 3.3.0 的启动、鉴权初始化、完整 JSON 发布、双实例负载分布、实例上下线、配置热更新、非法与重复配置以及断连恢复演练，见 [deploy/nacos/README.md](deploy/nacos/README.md)。Nacos 默认关闭，静态 YAML 模式不接受 `lb://` 目标；启用后网关只从 Nacos 读取路由与 Key，启动读取失败不会回退到 YAML 或 SDK 磁盘缓存。凭据与本地演示 Key 只通过环境变量传入，不写入仓库或日志。

## Codex CLI

在仓库根目录运行 `codex`，首次使用时确认信任此项目。项目规则统一维护在 `AGENTS.md`。修改规则或工具配置后重新启动会话。

`.codex/config.toml` 使用 Node.js 从本机 `.mcp.json` 读取 `mcpServers.server-manager`，无需安装 Claude Code。该文件已被 Git 忽略，换机器时需自行配置 `command` 为 `node`、`args` 为只包含服务入口绝对路径的数组，`env` 包含 `SSH_HOST`、`SSH_PORT`、`SSH_USER` 和 `SSH_KEY_PATH`。仅使用可信的本地入口。

使用 `codex mcp list` 查看注册状态，在会话中用 `/mcp` 查看工具。没有本地服务时，可在 `.codex/config.toml` 的服务表下设置 `enabled = false`。

## 项目文档

- [项目规则](AGENTS.md)
- [Git 提交说明规范](docs/commit-convention.md)
- [项目路线图](docs/roadmap.md)
- [任务 001：初始化骨架](docs/tasks/001-init-skeleton.md)
- [任务 002：最小 HTTP 转发](docs/tasks/002-minimal-http-forwarding.md)
- [任务 003：过滤器链与 API Key 鉴权](docs/tasks/003-filter-chain-api-key-auth.md)
- [任务 004：路由配置模型与原子更新](docs/tasks/004-route-config-atomic-update.md)
- [任务 005：Nacos 配置与服务发现](docs/tasks/005-nacos-config-discovery.md)
- [任务 006：Redis Lua 令牌桶限流](docs/tasks/006-redis-lua-rate-limit.md)
- [任务 007：超时、重试、熔断与实例健康](docs/tasks/007-timeout-retry-circuit-breaker-instance-health.md)
- [任务 008：指标、健康检查与部署](docs/tasks/008-observability-health-deployment.md)
- [任务 009：Dubbo 泛化调用](docs/tasks/009-dubbo-generic-invocation.md)
- [任务 010：SDK 自动注册](docs/tasks/010-sdk-auto-registration.md)
- [任务 011：配置中心发布、审计与回滚](docs/tasks/011-config-center-publish-audit-rollback.md)
- [任务 011.1：配置中心评审修复与验收记录](docs/tasks/011.1-config-center-review-fixes.md)
- [任务 012：灰度路由](docs/tasks/012-gray-routing.md)
- [任务 013：LLM 网关扩展](docs/tasks/013-llm-gateway-extension.md)
- [架构与统一语言](docs/architecture.md)
- [配置参考](docs/config-reference.md)
- [可观测性与运维契约](docs/observability.md)
- [本地 Compose 环境](deploy/README.md)
- [本地 Redis 限流演练](deploy/redis/README.md)
- [压测记录](docs/benchmark.md)
- [故障演练](docs/fault-drills.md)
