# 本地 Compose 环境

本目录提供完整本地环境：`gateway-core`、两个同时提供 HTTP 与 Dubbo 的 `demo-provider` 实例、Nacos、Redis 和 Prometheus。所有镜像使用固定版本，所有宿主机端口只绑定 `127.0.0.1`。这是开发与故障演练环境，不是生产部署方案。

任务 009 的以下 Dubbo 步骤仅为操作说明，真实 Compose 启动、Nacos 配置发布和实例演练尚未执行，仍需用户当次明确批准。任务 010 的 SDK 迁移已完成代码与本地集成测试，但真实 Compose/Nacos/Redis/Dubbo 演练同样未执行。任务 008 的历史证据不能证明新增 Dubbo 链路或 SDK 注册迁移已经真实部署验证。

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

演示配置中的 `demo-http` 路由把 `/api/demo/**` 去掉前两段转发到 `lb://demo-provider`。另有 `demo-dubbo-echo`、`demo-dubbo-add`、`demo-dubbo-fail`、`demo-dubbo-delay` 四条 POST 路由，接口固定为 `com.pppp.argusgate.demo.dubbo.DemoEchoService`，Key 的 `allowed-routes` 已包括全部五条路由。请求只能提供 JSON 参数数组；客户端不能指定接口、方法或参数类型。如需限流，按 [deploy/redis/README.md](redis/README.md) 给目标路由增加 `rate-limit` 策略。

## 3. 启动完整环境

确认 Nacos 配置已发布、`deploy/.env` 已填写后：

```bash
docker compose -f deploy/docker-compose.yml up -d --build
docker compose -f deploy/docker-compose.yml ps
```

Compose 使用健康检查决定启动顺序：demo 等待 Nacos 健康，gateway 等待 Nacos、Redis 和两个 demo 健康，Prometheus 在 gateway 启动后开始抓取。没有使用固定 `sleep`。镜像构建需要访问 Maven 与 Docker 镜像仓库。

两个现有 demo 容器均设置 `ARGUSGATE_NACOS_ENABLED=true`、`DEMO_DUBBO_ENABLED=true`、`DEMO_DUBBO_PORT=20880`、`DEMO_DUBBO_SERVICE_NAME=demo-dubbo-provider`。demo 通过 `@ArgusGateService` 声明端点，由 `gateway-sdk` 共享一个 Nacos 客户端注册：HTTP 服务 `demo-provider` 使用容器内实际 HTTP 端口 `8082` 和 `scheme=http`；RPC 服务 `demo-dubbo-provider` 使用配置的实际导出端口 `20880` 和 `scheme=dubbo`。RPC 实例地址分别为 `172.28.0.21:20880`、`172.28.0.22:20880`，复用 HTTP 的 group 与权重（默认 `DEFAULT_GROUP`，5:1）。两类实例还固定包含 `argusgate.sdk.version=1`。在控制台确认两个服务各有两个健康实例，再发业务请求。

环境变量名保持兼容：`ARGUSGATE_NACOS_ENABLED` 映射 `argusgate.sdk.enabled`，`NACOS_*` 映射 `argusgate.sdk.nacos.*`，`DEMO_NACOS_GROUP/IP/WEIGHT` 映射 SDK 注册参数；`DEMO_NACOS_SERVICE_NAME/PORT` 映射 `argusgate.demo.http.service-name/port`，`DEMO_DUBBO_*` 仍映射 `argusgate.demo.dubbo.*`。SDK 默认禁用，Compose 显式开启；注册 IP 由 Compose 的 `DEMO_NACOS_IP` 提供，SDK 自身不猜测 IP。完整映射和校验见 [配置参考](../docs/config-reference.md#demo-配置与旧环境变量映射)。SDK 只注册实例，网关路由仍需按第 2 节独立发布。

RPC 端口仅在 Compose 网络内使用，不向宿主机发布。若另行需要宿主机直连，新增映射也只绑定 `127.0.0.1`，两个容器须使用不同宿主机端口；普通网关调用不需要该映射。Dubbo 固定使用 `${dubbo.version}=3.3.7`、`dubbo` 协议与程序化 `ServiceConfig`，不启用 Dubbo 注册中心或 starter；实例注册由 ArgusGate SDK 负责。网关继续由自己的目录选择实例，并使用直连泛化 Reference、failfast 与零 Dubbo 重试。Dubbo 必须先导出，主应用 Ready 后 SDK 才注册；开启 Dubbo 却禁用 SDK 会启动失败，Dubbo 端口仅允许 `1..65535`，不支持随机端口回填。

SDK 按 `service/group` 一次提交同组全部端口，两个不同名服务是共享客户端的两组。默认 `fail-fast=true`，失败整组先尽力清理，再逆序回滚成功组并关闭客户端、使启动失败，应用关闭释放 Dubbo 导出。若显式改为 `argusgate.sdk.fail-fast=false`，成功组保留、失败整组清理后继续，不增加 SDK 后台重试；HTTP 健康探针成功不代表网关已有可用实例，必须检查安全日志与两个服务目录。网络异常下远端残留可能依赖会话终止或心跳过期移除。

正常关闭先逆序注销成功组（组内端点也逆序），关闭唯一注册客户端，再允许 Dubbo unexport 与 Web Server 停止。该顺序以 SDK 清理在 Spring `spring.lifecycle.timeout-per-shutdown-phase` 前完成为前提；在途调用未结束时 SDK 不提前报告停止完成，阶段超时后 Spring 可能继续其它生命周期，不能声称严格顺序已完成。demo 保留启动前禁用 Nacos 默认文件日志与控制台凭据替换，注册日志不携带外部异常文本、账号密码或元数据全文。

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

Dubbo 操作检查（以下均为预期行为，尚未执行真实部署验证）：

```bash
# 200，JSON 字符串 "echo:hello"
curl -sS -i -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY" \
  -H 'Content-Type: application/json' --data '["hello"]' \
  http://127.0.0.1:8080/api/dubbo/echo
# 200，JSON 数字 5
curl -sS -i -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY" \
  -H 'Content-Type: application/json' --data '[2,3]' \
  http://127.0.0.1:8080/api/dubbo/add
# 400，字符串不能隐式转换成 int
curl -sS -i -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY" \
  -H 'Content-Type: application/json' --data '["2",3]' \
  http://127.0.0.1:8080/api/dubbo/add
# 502，业务异常只返回安全错误类别
curl -sS -i -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY" \
  -H 'Content-Type: application/json' --data '[]' \
  http://127.0.0.1:8080/api/dubbo/fail
# 504，此路由单次 timeout-ms=100，请求 Provider 延迟 1000ms
curl -sS -i -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY" \
  -H 'Content-Type: application/json' --data '[1000]' \
  http://127.0.0.1:8080/api/dubbo/delay
```

停止 `demo-provider-b` 会同时注销它的 HTTP 与 RPC 实例。等待两个服务目录收敛后重复 echo/add，结合网关日志中的服务与稳定实例标识，检查是否选中剩余 A；传播期间记录实际 502/504 等确定结果，不把单次 200 当作切换证据。恢复 B 后再检查双实例。热更新演练需在本地完整配置中修改或删除某条 Dubbo 路由（删除时同步移除 Key 的该权限），发布后检查新请求与配置快照版本；不得把任何尚未执行步骤写为通过。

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
