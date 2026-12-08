# 本地 Compose 环境

本目录提供任务 008 的完整本地环境：`gateway-core`、两个 `demo-provider` 实例、Nacos、Redis 和 Prometheus。所有镜像使用固定版本，所有宿主机端口只绑定 `127.0.0.1`。这是开发与故障演练环境，不是生产部署方案。

> 部署文件已通过静态校验，并于 2026-12-08 在共享云主机上完成一次真实 Compose 演练；脱敏记录见 [docs/fault-drills.md](../docs/fault-drills.md#任务-008-真实-compose-部署演练记录2026-12-08)。该次演练使用宿主机 Compose override、内存上限和服务器侧 Maven 镜像，并临时停止原有容器，只证明功能与语义，不作为性能或可复现构建结论。再次执行真实容器演练涉及停止容器、发布配置等写操作，应先取得用户当次明确批准；真实记录只追加到故障演练文档。

## 1. 准备本地变量

需要 Docker Engine 与 Compose v2。先生成只属于本机的随机值，不要把真值、`docker compose config` 输出或容器环境打印到终端记录：

```bash
set +x
umask 077
cp deploy/.env.example deploy/.env
```

编辑 `deploy/.env`，填入本地值。可参考以下生成方式（需要 OpenSSL）：

```bash
openssl rand -base64 48      # NACOS_AUTH_TOKEN，至少 32 随机字节的 Base64
openssl rand -hex 32         # REDIS_PASSWORD
openssl rand -hex 24         # NACOS_AUTH_IDENTITY_KEY
openssl rand -hex 32         # NACOS_AUTH_IDENTITY_VALUE
openssl rand -hex 32         # ARGUSGATE_DEMO_API_KEY（明文只留在本地 shell）
printf '%s' "$ARGUSGATE_DEMO_API_KEY" | sha256sum | cut -d ' ' -f 1  # ARGUSGATE_DEMO_API_KEY_HASH
```

`NACOS_USERNAME` / `NACOS_PASSWORD` 是 Nacos 管理员账号。Nacos 3 首次进入控制台时会引导设置管理员密码；先在启动后完成初始化，再把同一密码写入 `deploy/.env` 供网关和 demo 使用。不要把真实哈希或密钥提交到仓库。

## 2. 启动基础设施并发布演示配置

网关启用 Nacos 后只从 Nacos 加载完整配置；配置缺失时按设计启动失败。因此第一次启动按以下顺序进行：

```bash
docker compose -f deploy/docker-compose.yml up -d nacos redis
```

打开 <http://127.0.0.1:18080/index.html> 完成 Nacos 初始化（已有数据卷时使用原密码）。然后在 `public` 命名空间、`Group=ARGUSGATE` 下新建 `Data ID=argusgate-gateway.json` 的 JSON 配置。以 [deploy/nacos/argusgate-gateway.json](nacos/argusgate-gateway.json) 为基础，将 `key-hash` 替换为 `deploy/.env` 中 `ARGUSGATE_DEMO_API_KEY_HASH` 的真实值后发布。仓库示例中的哈希是故意不可用的占位符。

演示配置中的 `demo-http` 路由把 `/api/demo/**` 去掉前两段转发到 `lb://demo-provider`。如需限流，按 [deploy/redis/README.md](redis/README.md) 给该路由增加 `rate-limit` 策略。

## 3. 启动完整环境

确认 Nacos 配置已发布、`deploy/.env` 已填写后：

```bash
docker compose -f deploy/docker-compose.yml up -d --build
docker compose -f deploy/docker-compose.yml ps
```

Compose 使用健康检查决定启动顺序：demo 等待 Nacos 健康，gateway 等待 Nacos、Redis 和两个 demo 健康，Prometheus 在 gateway 启动后开始抓取。没有使用固定 `sleep`。镜像构建需要访问 Maven 与 Docker 镜像仓库。

固定版本：

- `gateway-core` / `demo-provider`：本地构建，标签 `0.1.0-SNAPSHOT`；
- `nacos/nacos-server:v3.3.0`；
- `redis:8.12.0-alpine`；
- `prom/prometheus:v3.1.0`。

## 4. 检查入口

| 用途 | 地址 |
|---|---|
| 业务请求 | `http://127.0.0.1:8080/api/demo/echo` |
| 健康总览 | `http://127.0.0.1:18081/actuator/health` |
| liveness | `http://127.0.0.1:18081/actuator/health/liveness` |
| readiness | `http://127.0.0.1:18081/actuator/health/readiness` |
| Prometheus 指标 | `http://127.0.0.1:18081/actuator/prometheus` |
| 配置快照 | `http://127.0.0.1:18081/actuator/configsnapshot` |
| Prometheus UI | `http://127.0.0.1:9090` |
| Nacos 控制台 | `http://127.0.0.1:18080` |
| demo A / B | `http://127.0.0.1:18082/echo`、`http://127.0.0.1:18083/echo` |

发送演示请求时 Key 从本地环境读取，不写入仓库或聊天记录：

```bash
curl -fsS -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY" \
  http://127.0.0.1:8080/api/demo/echo
```

Prometheus target 状态可在 UI 的 `Status -> Targets` 查看，或在本地查询：

```bash
curl -fsS 'http://127.0.0.1:9090/api/v1/targets?state=active'
```

指标语义、标签、PromQL 和故障定位路径见 [docs/observability.md](../docs/observability.md)。

## 5. 停止与清理

```bash
# 只停止容器，保留 Nacos / Prometheus 数据卷
docker compose -f deploy/docker-compose.yml down

# 删除本轮容器、网络和数据卷（不可恢复）
docker compose -f deploy/docker-compose.yml down -v
```

清理前确认没有与本次演练无关的容器或数据卷被一并删除。日志在容器标准输出中，可用 `docker compose -f deploy/docker-compose.yml logs --tail=200 gateway-core` 查看；日志轮转由 Docker 或宿主机负责，本任务不引入日志采集平台。

## 6. 安全与生产边界

- 管理面没有账号体系。容器内绑定 `0.0.0.0` 只是为了让同一 Compose 网络中的 Prometheus 抓取；宿主机仍只发布到 `127.0.0.1`，不得映射到公网，也不得暴露在不可信局域网。
- 本环境没有 TLS、备份、高可用、访问审计、密钥轮换、资源配额和网络策略。Nacos、Redis、Prometheus 均以单节点运行。
- `deploy/.env` 只用于本地，禁止提交。不要执行会回显密钥的 `docker compose config`、`docker inspect` 或 `set -x`。
- 本地 Compose 不能作为生产部署或安全方案。
