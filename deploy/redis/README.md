# 本地 Redis 限流演练

本目录用于任务 006 的本地 Redis 令牌桶演练。Compose 固定 `redis:8.12.0-alpine`，只向 `127.0.0.1:6379` 发布端口，不配置持久化；密码必须由本地环境变量 `REDIS_PASSWORD` 注入，仓库中没有可用默认密码。`down` 或重启 Redis 会清空全部桶状态。

本 Compose 只用于本机开发：没有 TLS、ACL、集群、主从、哨兵、监控和备份，不可直接用于生产。生产 Redis 需要鉴权、网络隔离、TLS、高可用和独立运维。

以下步骤是操作说明，**不是已执行的验收结果**。实际演练记录见文末；不要在命令、日志、截图或 Git 中记录真实密码、Token、API Key 明文或完整哈希。

## 1. 生成密码并启动 Redis

在仓库根目录、同一个 Bash 终端运行，需要 Docker 与 Compose：

```bash
set +x
umask 077
export REDIS_PASSWORD="$(openssl rand -hex 32)"
docker compose -f deploy/redis/docker-compose.yml up -d
```

Compose 使用 `${REDIS_PASSWORD:?}` 强制注入密码，未设置或为空时直接失败。密码只保存在当前 shell；不要执行 `docker compose config`、`docker inspect` 或 `set -x`，它们可能输出密码。

等待就绪并确认无需明文出现在命令行：

```bash
docker compose -f deploy/redis/docker-compose.yml exec -T -e REDIS_PASSWORD redis \
  sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli ping'
```

应输出 `PONG`。若启动失败，先检查端口 `6379` 是否被占用；本 Compose 只绑定回环地址，不对局域网或公网开放。

## 2. 启用网关限流

Redis 连接参数与 `failure-mode` 是启动配置，不从 Nacos 热更新；路由 `rate-limit` 策略随完整配置快照热更新。启动网关前在当前 shell 设置：

```bash
export ARGUSGATE_REDIS_ENABLED=true
export REDIS_HOST=127.0.0.1
export REDIS_PORT=6379
export REDIS_USERNAME=
export REDIS_PASSWORD
export ARGUSGATE_REDIS_FAILURE_MODE=FAIL_OPEN
```

`ARGUSGATE_REDIS_FAILURE_MODE` 通过 `application.yml` 的显式占位符绑定到 `argusgate.redis.failure-mode`，可取 `FAIL_OPEN` 或 `FAIL_CLOSED`，默认 `FAIL_OPEN`。该变量只影响新启动的进程；切换模式必须重启网关。用户名留空时只发送 Redis 密码；需要 ACL 用户时再设置 `REDIS_USERNAME`。

`enabled=true` 时网关在启动阶段完成一次连通性检查，Redis 不可达、鉴权失败或脚本加载失败都会使启动失败。`enabled=false` 不创建客户端；此时任何路由声明 `rate-limit` 都会被配置编译拒绝，不会静默忽略。

## 3. 通过 Nacos 配置限流路由

按 [`../nacos/README.md`](../nacos/README.md) 启动 Nacos、生成 API Key 并发布完整 JSON。手动热更新只能通过 Nacos 完整配置发布完成；不要用进程内测试入口代替。

在完整 JSON 的 `routes` 中加入限流字段，例如：

```json
{
  "route-id": "demo-http",
  "path-pattern": "/api/demo/**",
  "methods": ["GET", "POST"],
  "upstream-uri": "lb://demo-provider",
  "strip-prefix": 2,
  "auth-policy": "API_KEY",
  "rate-limit": {
    "capacity": 5,
    "refill-tokens": 1,
    "refill-period-ms": 10000,
    "dimension": "OWNER"
  }
}
```

建议同时准备：

- 同一路由的第二把 Key，`owner` 不同，用于证明 `OWNER` 维度隔离；
- 一个不限流路由 `demo-free`，例如 `/api/free/**` 转发到同一 demo，用于证明 Redis 故障不影响未限流路由；
- `schemaVersion` 仍为 `1`，`rate-limit` 是可选字段；旧 JSON 不需要迁移。

启动网关后，访问日志应出现 `rateLimitOutcome=allowed|rejected|degraded`、`rateLimitDimension=OWNER` 和 `rateLimitRemaining`。日志不得包含原始 owner、IP、完整 Redis Key 或密码。

## 4. 并发突发、维度隔离与补充恢复

在持有 Key 的 shell 中定义请求函数，通过标准输入传 header，避免 Key 进入 `curl` 参数和进程列表：

```bash
argusgate_request() {
  printf 'header = "X-API-Key: %s"\n' "$ARGUSGATE_LOCAL_KEY" |
    curl --silent --show-error --config - "$@"
}
```

容量 5、每 10 秒补 1 个令牌时，在短时间并发发送 20 次同一 owner 请求：

```bash
seq 1 20 | xargs -P20 -I{} bash -c \
  'printf "header = \"X-API-Key: %s\"\n" "$ARGUSGATE_LOCAL_KEY" |
     curl --silent --show-error --config - --output /dev/null \
       --write-out "%{http_code}\n" \
       "http://127.0.0.1:8080/api/demo/echo/burst-{}"' |
  sort | uniq -c
```

预期恰好 5 次 `200`、15 次 `429`；若请求跨越补充周期，数量会受真实补令牌影响，必须如实记录采样条件和分布。`429` 响应应带 `X-Trace-Id`、`Retry-After`、`X-RateLimit-Limit`、`X-RateLimit-Remaining`、`X-RateLimit-Reset`，且访问日志为 `rateLimitOutcome=rejected`。

用第二把不同 owner 的 Key 发起请求，应使用独立桶；用同一 owner 的另一把 Key 请求，`OWNER` 维度应继续消耗同一桶。等待至少一个补充周期后再次请求，应恢复放行，并核对 `Retry-After` 与限流头。

## 5. Nacos 热更新策略

在控制台把完整 JSON 的 `capacity` 或 `refill-period-ms` 改为新值并发布。记录配置版本变化，确认无需重启网关：

- 新请求的 `X-RateLimit-Limit` 使用新容量；
- 已有桶不清零，也不因策略变更追溯补令牌；
- 在途请求继续使用进入处理器时的旧快照。

## 6. Redis 断连、失败模式与恢复

`failure-mode` 只允许 `FAIL_OPEN` 和 `FAIL_CLOSED`，语义见 [`../../docs/config-reference.md`](../../docs/config-reference.md)。切换模式必须重启网关，并分两次运行：

1. 以 `FAIL_OPEN` 启动网关，确认限流路由正常；停止 Redis 后，限流路由仍放行，访问日志为 `rateLimitOutcome=degraded`、`rateLimitRemaining=-`；未限流路由继续工作。
2. 恢复 Redis 并停止网关；以 `FAIL_CLOSED` 重启，确认限流路由正常；再次停止 Redis 后，请求返回 `503`、`code=RATE_LIMIT_UNAVAILABLE` 和 `X-Trace-Id`，不调用上游，访问日志为 `rateLimitOutcome=degraded` 和 `errorCode=RATE_LIMIT_UNAVAILABLE`，不是 `rejected`；未限流路由继续工作。
3. 在网关不重启的情况下恢复 Redis，后续限流请求应自动恢复判断。Redis 重启会清空桶状态，恢复后的首次请求从满桶开始。

停止和恢复 Redis：

```bash
docker compose -f deploy/redis/docker-compose.yml stop redis
docker compose -f deploy/redis/docker-compose.yml start redis
```

查看连接状态日志，只在状态变化时出现，并包含最后一次成功检查时间：

```bash
grep -E 'redis rate limit connection=' "$ARGUSGATE_REDIS_WORK/gateway.log"
```

## 7. 安全查看桶状态

Key 形如 `argusgate:ratelimit:v1:<sha256>`，不包含原始路由标识、owner、Key 或 IP。只在本机临时查看数量、TTL 和字段，不记录完整 Key：

```bash
docker compose -f deploy/redis/docker-compose.yml exec -T -e REDIS_PASSWORD redis \
  sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli --scan --pattern "argusgate:ratelimit:v1:*" | wc -l'
```

不要使用 `KEYS *` 扫描生产 Redis。桶字段为分数令牌、最后更新时间、容量、补充令牌数和补充周期；每次成功执行脚本刷新有限 TTL，长期不活跃的桶会自动清理。

## 8. 停止环境

```bash
docker compose -f deploy/redis/docker-compose.yml stop redis
docker compose -f deploy/redis/docker-compose.yml down
unset REDIS_PASSWORD ARGUSGATE_REDIS_ENABLED REDIS_HOST REDIS_PORT REDIS_USERNAME
unset ARGUSGATE_REDIS_FAILURE_MODE
```

`down` 不删除外部数据，因为本 Compose 没有持久化卷；Redis 重启或重建后所有桶消失，这是本地演练的预期行为。生产限流状态应使用受控 Redis 高可用部署，并按业务决定是否持久化。

## 9. 实际演练记录（2026-12-05）

本记录来自本机实际运行，不是设计推演。环境为 WSL2 Linux、OpenJDK 17.0.21.1、Spring Boot 3.5.16 构建的 `gateway-core`、本地 `demo-provider`、`redis:8.12.0-alpine`（Redis 8.12.0）和 Nacos 3.3.0。Redis 与 Nacos 由 Docker Compose 启动；网关使用 Nacos 完整 JSON，Data ID 为 `argusgate-gateway.json`，分组为 `ARGUSGATE`。密码、Token 和本地演示 Key 只通过权限为 600 的临时环境文件注入，未进入仓库、命令输出或本记录；文中的 owner 与 keyId 均为本地演练标识。

初始策略为 `demo-http` 容量 5、每 10000ms 补充 1 个令牌、`OWNER` 维度；`demo-free` 未配置限流。以下时间均为本机时间。

本次实际使用的关键命令如下；Key、密码和 Token 只以环境变量引用，未展开到命令输出：

```bash
# 20 次同 owner 并发请求：使用第 4 节的 argusgate_request 和 xargs -P20 命令。
# Nacos 完整 JSON 热更新：
curl --silent --show-error --fail-with-body \
  -X POST 'http://127.0.0.1:8848/nacos/v3/admin/cs/config' \
  -H "Authorization: Bearer $NACOS_TOKEN" \
  --data-urlencode 'dataId=argusgate-gateway.json' \
  --data-urlencode 'groupName=ARGUSGATE' \
  --data-urlencode 'namespaceId=public' \
  --data-urlencode "content@$ARGUSGATE_REDIS_WORK/config-v2.json"
# 断连与恢复：
docker compose -f deploy/redis/docker-compose.yml stop redis
docker compose -f deploy/redis/docker-compose.yml start redis
# 两次运行分别以不同 failure-mode 启动网关：
ARGUSGATE_REDIS_FAILURE_MODE=FAIL_OPEN java -jar gateway-core/target/gateway-core-0.1.0-SNAPSHOT.jar
ARGUSGATE_REDIS_FAILURE_MODE=FAIL_CLOSED java -jar gateway-core/target/gateway-core-0.1.0-SNAPSHOT.jar
```

**006.1 修正说明（2026-12-06）**：以上记录保持 2026-12-05 原样，不改写当时的观测。记录中的 `ARGUSGATE_REDIS_FAILURE_MODE=...` 启动命令在任务 006 的实现下不会绑定到 `argusgate.redis.failure-mode`：Spring Boot 的环境变量 relaxed binding 会删除属性名中的连字符，对应变量名是 `ARGUSGATE_REDIS_FAILUREMODE`，下划线不能替代连字符。因此该命令在 006.1 修复前不可复现，自 006.1 将 `application.yml` 改为显式占位符后才可复现。原始记录未说明当时实际通过哪种方式覆盖失败模式，本说明不推断未记录的操作。

### 9.1 并发突发与维度隔离

- 22:59:07 的约 18ms 内，以同一 owner（owner-b）的 Key 并发发送 20 次请求：**5 次 200、15 次 429**。访问日志中 5 次 `rateLimitOutcome=allowed`、15 次 `rejected`，剩余令牌依次降到 0，429 请求未继续扣减。
- owner-b 的桶耗尽后，另一 owner（owner-a）的请求返回 200，响应头为 `X-RateLimit-Limit: 5`、`X-RateLimit-Remaining: 4`，说明 owner-a 的桶未被 owner-b 的突发射空。
- 捕获的容量 5 的 429 响应包含 `Retry-After: 4`、`X-RateLimit-Limit: 5`、`X-RateLimit-Remaining: 0`、`X-RateLimit-Reset` 和 `X-Trace-Id`；访问日志为 `status=429`、`errorCode=RATE_LIMITED`、`rateLimitOutcome=rejected`、`rateLimitDimension=OWNER`、`rateLimitRemaining=0`。

### 9.2 补充恢复

- 耗尽同一 owner 的桶后立即请求得到 429；等待 11.5s（超过一个 10s 补充周期）后再次请求恢复 200。
- 容量已热更新为 8 的阶段，先并发耗尽（3 次 200、9 次 429，紧接一次请求 429），等待 11.5s 后请求返回 200，限流头为 `Limit=8`、`Remaining=1`。剩余量为 1 是耗尽时桶内保留了小于 1 的小数令牌，经过一个周期补入 1.15 个令牌后扣除本次请求的结果；这与脚本保存小数令牌的语义一致。

### 9.3 Nacos 策略热更新

- 热更新前请求返回 200，响应头 `Limit=5`、`Remaining=3`，访问日志 `configVersion=1`。
- 通过 Nacos 管理接口发布完整 JSON，仅把 `capacity` 从 5 改为 8；网关未重启，日志出现 `config update succeeded oldVersion=1 newVersion=2 configVersion=2 source=NACOS revision=93686ace7e89`。
- 紧接着的请求返回 200，响应头变为 `Limit=8`、`Remaining=2`，访问日志 `configVersion=2`。若桶被策略更新清零，新容量满桶的第一个请求应显示 `Remaining=7`；实际为 2，证明已有桶未被无故重置，也证明策略立即生效。在途请求使用旧快照的语义由自动化集成测试覆盖，手动演练未刻意制造在途时序。

### 9.4 FAIL_OPEN 断连

- 以 `FAIL_OPEN` 启动网关，限流路由正常返回 200；执行 `docker compose ... stop redis` 后，同一限流路由仍返回 200，且不伪造 `X-RateLimit-*` 或 `Retry-After` 响应头。
- 访问日志为 `rateLimitOutcome=degraded`、`rateLimitDimension=OWNER`、`rateLimitRemaining=-`、`errorCode=-`；未限流路由 `/api/free/**` 返回 200，访问日志为 `rateLimitOutcome=not_applicable`。
- 连接状态只在变化时记录一条 `redis rate limit connection=DOWN lastSuccessfulCheck=...`，随后请求没有重复刷相同错误。

### 9.5 FAIL_CLOSED、503 与自动恢复

- 恢复 Redis 后停止 `FAIL_OPEN` 网关，以 `FAIL_CLOSED` 重新启动；新进程加载 Nacos 配置后，限流路由返回 200，响应头 `Limit=8`、`Remaining=7`（新进程的配置版本从 1 重新计数）。
- 再次停止 Redis 后，限流路由返回 503，响应体为 `{"traceId":"...","message":"rate limit unavailable","code":"RATE_LIMIT_UNAVAILABLE"}`，仅有 `Content-Type` 和 `X-Trace-Id` 等头，没有限流头或 `Retry-After`；`demo-provider` 日志中对应路径出现 0 次，证明未调用上游。
- 该 503 的访问日志为 `status=503`、`errorCode=RATE_LIMIT_UNAVAILABLE`、`rateLimitOutcome=degraded`、`rateLimitDimension=OWNER`、`rateLimitRemaining=-`，不是 `rejected`；未限流路由继续返回 200。
- 网关不重启，直接重启 Redis；第一次探测仍返回 503，下一次请求恢复 200，响应头 `Limit=8`、`Remaining=7`，并记录一条 `redis rate limit connection=UP lastSuccessfulCheck=...`。Redis 重启清空了桶，所以恢复后的首个允许请求从满桶开始。

### 9.6 结论与边界

- 真实 Redis 8.12.0 上验证了单 Key 原子扣减、同 owner 并发不超发、不同 owner 隔离、补充恢复、Nacos 热更新不重置桶、两种失败模式和 Redis 恢复后的自动恢复；并发分布和响应头以上述实际观测为准。
- 演练只使用一个网关实例；多实例共享同一桶的分布式一致性由 Lua 原子性和 `max-in-flight` 适配层测试支撑，本记录不声称已完成多实例压测。
- 命令超时后结果未知、取消、`NOSCRIPT` 单次重载、非法脚本返回和并发上限已满等边界由自动化假执行器测试覆盖，本手动演练未逐一制造这些故障。
- 本 Compose 无 TLS、ACL、集群、高可用和持久化，以上结果只用于本地语义验证，不代表生产部署能力。
