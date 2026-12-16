# 本地 Redis 限流演练

本目录提供本地 Redis 令牌桶演练环境。Compose 固定 `redis:8.12.0-alpine`，只向 `127.0.0.1:6379` 发布端口，不配置持久化；密码必须由本地环境变量 `REDIS_PASSWORD` 注入，仓库中没有可用默认密码。`down` 或重启 Redis 会清空全部桶状态。

本 Compose 只用于本机开发：没有 TLS、ACL、集群、主从、哨兵、监控和备份，不可直接用于生产。生产 Redis 需要鉴权、网络隔离、TLS、高可用和独立运维。

以下步骤是操作说明。不要在命令、日志、截图或 Git 中记录真实密码、Token、API Key 明文或完整哈希。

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
