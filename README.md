<div align="center">

# ArgusGate

**统一流量治理 · 多协议转发 · 动态配置 · LLM 网关**

面向网关核心链路的 Java 工程实现：边界清晰、行为确定、可观测、可验证

[![CI](https://github.com/pppp0027/ArgusGate/actions/workflows/ci.yml/badge.svg)](https://github.com/pppp0027/ArgusGate/actions/workflows/ci.yml)
[![Java 17](https://img.shields.io/badge/Java-17-orange)](https://openjdk.org/projects/jdk/17/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.16-brightgreen)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

[快速开始](#快速开始) · [系统架构](#架构一览) · [功能特性](#功能特性) · [验证与证据](#验证与证据) · [文档](#文档)

</div>

ArgusGate 独立设计并实现了一条完整的网关链路：HTTP 与 Dubbo 泛化转发、API Key 鉴权、Redis Lua 令牌桶限流、超时/重试/熔断/实例健康、Nacos 配置热更新与服务发现、SDK 自动注册、带审计与回滚的配置中心、稳定灰度路由，以及 OpenAI 兼容 Chat Completions 的 Token 配额、成本计量、主备切换与 SSE 流式转发。

它不是生产级高可用网关产品，不替代 Spring Cloud Gateway、Kong 或 APISIX。它的目标是把网关核心链路做成**有证据约束的完整实现**：每条结论都有代码、自动化测试、真实组件故障演练或压测记录支撑。

## 架构一览

```mermaid
flowchart LR
    Client["客户端"] --> Core["gateway-core<br/>Netty 数据面"]
    Core -->|"HTTP 转发"| HTTP["HTTP 下游"]
    Core -->|"Dubbo 泛化调用"| Dubbo["Dubbo 下游"]
    Core -->|"Chat Completions / SSE"| LLM["LLM Provider"]
    Core -.->|"限流 / 配额 Lua"| Redis[("Redis")]
    Core -.->|"配置订阅 / 服务发现"| Nacos[("Nacos")]
    Center["gateway-center<br/>配置中心"] -->|"CAS 发布 / 回滚"| Nacos
    Center --> PG[("PostgreSQL<br/>版本 / 审计 / Outbox")]
    SDK["gateway-sdk"] -.->|"注解扫描 / 批量注册"| Nacos
    HTTP -.-> SDK
    Dubbo -.-> SDK
```

数据面与控制面分离：`gateway-core` 只做流量治理，配置中心不参与请求转发；下游通过 SDK 注解自动注册，不需要手写 Nacos 代码。

## 功能特性

| 能力 | 实现要点 |
|---|---|
| HTTP 转发 | Netty 入口、动态路由与路径改写、trace/forwarded 头、统一错误码、超时与大小上限、Keep-Alive |
| Dubbo 泛化 | 无需下游接口 JAR 即可 HTTP→Dubbo 调用；网关保留发现、负载均衡、重试排除与熔断，同步调用隔离在有界线程池 |
| 鉴权 | API Key 哈希存储、常时比较、401/403 分离、可信身份头注入 |
| 限流 | Redis Lua 令牌桶，路由/Key/owner/IP 多维度，fail-open / fail-closed 可配，限流响应头 |
| 容错 | 超时、仅安全方法的有限重试、熔断、实例被动摘除与恢复探测、优雅关闭取消语义（断连 + 日志 499） |
| 配置 | 不可变快照原子切换、在途请求固定旧版本、非法更新保留旧配置、Nacos 热更新 |
| 服务发现 | Nacos 订阅、平滑加权轮询、重连空目录确认与降级对账、readiness 如实反映目录同步状态 |
| 配置中心 | PostgreSQL 不可变版本、审计、幂等、Outbox + 租约 + Nacos CAS 发布、漂移冲突保护、一键回滚 |
| 灰度路由 | 基线/候选双版本、基数点比例、SHA-256 稳定分桶、比例单调、版本隔离的负载均衡与恢复探测 |
| LLM 网关 | 逻辑模型主备部署、Redis Lua Token 预扣/结算/释放/过期、整数微单位成本计量、SSE 背压与取消、首事件前才允许主备切换 |
| 可观测 | 独立回环管理面、健康/就绪探针、Prometheus 指标、结构化访问日志、配置快照端点 |

## 快速开始

需要 Java 17、Maven 与依赖仓库网络。先打包示例下游与网关：

```bash
mvn -pl demo-provider -am package -DskipTests
mvn -pl gateway-core -am package -DskipTests
```

启动示例下游（端口 `8082`）：

```bash
java -jar demo-provider/target/demo-provider-0.1.0-SNAPSHOT.jar
```

在另一个终端生成随机本地 Key 并启动网关（明文只留在当前 shell，不写仓库或日志）：

```bash
export ARGUSGATE_DEMO_API_KEY="$(openssl rand -hex 16)"
export ARGUSGATE_DEMO_API_KEY_HASH="$(printf '%s' "$ARGUSGATE_DEMO_API_KEY" | sha256sum | cut -d ' ' -f 1)"
java -jar gateway-core/target/gateway-core-0.1.0-SNAPSHOT.jar
```

验证三条基本路径：

```bash
# 无 Key：401
curl -i 'http://localhost:8080/api/demo/echo/hello?name=argus'
# 有效 Key：200，回显可信身份
curl -i 'http://localhost:8080/api/demo/echo/hello?name=argus' -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY"
# 路由匹配先于鉴权：404
curl -i 'http://localhost:8080/not-found'
```

管理面默认只监听 `127.0.0.1:18081`（无账号体系，不能暴露公网）：

```bash
curl -fsS http://127.0.0.1:18081/actuator/health/readiness
curl -fsS http://127.0.0.1:18081/actuator/prometheus
```

完整环境（gateway-core、gateway-center、两个 HTTP/Dubbo demo、Nacos、PostgreSQL、Redis、Prometheus）见 [本地 Compose 环境](deploy/README.md)，所有宿主机端口仅绑定 `127.0.0.1`。

### 控制台（Compose 一键启动与 5 分钟演示动线）

推荐通过隔离 Compose 环境一键启动完整栈（含 `gateway-core`、`gateway-center`、`demo-provider` A/B、Nacos、Redis、PostgreSQL、fake LLM 与 nginx 托管的控制台 `console`，所有宿主机端口仅绑定 `127.0.0.1`）：

```bash
./deploy/e2e/init-env.sh
docker compose -p argusgate-e2e --env-file deploy/e2e/.runtime/compose.env \
  -f deploy/docker-compose.yml -f deploy/docker-compose.e2e.yml \
  up -d --wait nacos redis postgres fake-llm
python3 deploy/e2e/seed.py nacos
docker compose -p argusgate-e2e --env-file deploy/e2e/.runtime/compose.env \
  -f deploy/docker-compose.yml -f deploy/docker-compose.e2e.yml \
  up -d --build --wait demo-provider-a demo-provider-b gateway-core gateway-center console
python3 deploy/e2e/seed.py center
```

打开 `http://127.0.0.1:8088`（令牌与测试 Key 在 `deploy/e2e/.runtime/secrets.env` 中查看，不要提交或粘贴到日志），按以下顺序可在 5 分钟内走完主流程：

1. **登录配置中心（`/center`）**：输入 `E2E_ADMIN_TOKEN` 登录（HttpOnly、`SameSite=Strict` 会话 Cookie，固定 15 分钟有效，令牌不落浏览器存储）。
2. **总览 / 路由 / 实例 / 快照（`/`、`/routes`、`/instances`、`/snapshot`）**：查看健康灯、Nacos 与 Redis 依赖状态、`demo-http` / `demo-dubbo-echo` / `chat` 路由策略与两个健康下游实例。
3. **请求试验台限流与日志定位（`/playground` → `/logs`）**：输入内存级测试 Key `E2E_API_KEY`，单发 `GET /api/demo/echo/hello` 看到 `200` → 点击「查日志」按 `traceId` 查看脱敏详情 → 返回连发 10 次触发 `429`（容量 5）→ 回到总览等待一次 5 秒采样即可看到 QPS 与 `429` 计数变化。
4. **LLM 流式试验台（`/playground` → LLM 页签）**：发送对话观察 SSE 逐块打字机输出、首事件延迟、Token 用量与当日配额/成本回显；输入 `[slow]` 可演示中途取消流。
5. **配置变更、发布、回滚与审计（`/center`）**：基于已确认版本创建草稿 → 修改灰度比例 `candidate-basis-points` → 校验并保存 → 确认发布（`PUBLISHED` 后在 `/snapshot` 核对网关已热加载）→ 一键回滚到 `v1` → 在「审计记录」中核对 `CREATE_DRAFT` / `PUBLISH_REQUESTED` / `PUBLISH_SUCCEEDED` / `ROLLBACK_REQUESTED`。

演示完成后清理环境：`docker compose -p argusgate-e2e --env-file deploy/e2e/.runtime/compose.env -f deploy/docker-compose.yml -f deploy/docker-compose.e2e.yml down -v --remove-orphans && rm -rf deploy/e2e/.runtime`。

开发期本地调试仍可用 `cd gateway-console && npm ci && npm run dev`（默认 `http://127.0.0.1:5173`），代理配置、构建与 Playwright E2E 说明见 [控制台说明](gateway-console/README.md)。

> 截图占位：在浏览器打开 `http://127.0.0.1:8088` 或在 CI / 本机执行 Playwright 后可补入 `docs/images/` 脱敏截图。

## 验证与证据

这个项目用真实组件演练而不是只靠单元测试证明行为：

- **自动化测试**：`mvn test` 全量 1546 项（model 264 / core 1061 / center 98 / sdk 98 / demo 25），另有控制台 Vitest 和 Lua 配额契约测试。
- **故障演练**：隔离 Compose 环境中 157 项检查全部通过，覆盖实例/Redis/Nacos/PostgreSQL/配置中心/provider 停止与恢复、灰度分桶与回退、LLM 配额与 SSE 取消背压、优雅关闭等。演练中发现的缺陷（Nacos 重启后发现不恢复、数据库故障错误码偏离、停机取消响应不一致）已逐项修复并复跑。
- **压测基线**（同机 4 vCPU 共享主机、客户端与服务端同机，仅作相对基线，不代表生产容量）：

  | 场景 | 吞吐（中位） | P50 | P99 |
  |---|---|---|---|
  | 网关 HTTP 转发 | ≈2823 rps | 1.26 ms | 3.79 ms |
  | HTTP + Redis 限流 | ≈2335 rps | 1.55 ms | 4.30 ms |
  | 限流拒绝（429） | ≈4390 rps | 0.83 ms | — |
  | Dubbo echo | ≈3210 rps | 1.13 ms | 3.23 ms |
  | SSE 并发 16 | 78 条流全成功 | 首事件均值 ≈11.2 ms | 事件间隔 ≈100 ms |

  方法、逐轮数据与测量限制见压测记录。

## 模块划分

| 模块 | 职责 | 项目内依赖 |
|---|---|---|
| `gateway-model` | 共享契约：完整配置候选、路由/鉴权/限流/容错/LLM 模型、严格 JSON 编解码与校验 | 无 |
| `gateway-core` | 流量治理：Netty 入口、配置快照、过滤器链、限流、灰度、容错、Nacos 适配、HTTP/Dubbo 调用、管理面与观测 | `gateway-model` |
| `gateway-console` | Vue 控制台：总览、路由/实例/快照、配置中心与 HTTP/Dubbo/LLM 试验台/日志检索（独立 npm 工程） | `gateway-core` / `gateway-center` |
| `gateway-center` | 配置管理：PostgreSQL 版本、Outbox、租约、审计、幂等、Nacos CAS 发布工作器 | `gateway-model` |
| `gateway-sdk` | 下游端点注解扫描、校验、Nacos 批量注册与客户端生命周期 | 无 |
| `demo-provider` | 示例下游，使用 SDK 注册 HTTP 与 Dubbo 端点 | `gateway-sdk` |
| `deploy` | Compose 环境、LLM 部署示例、隔离演练与压测脚本（非 Maven 模块） | 无 |

不建万能 `common` 模块；领域规则与 Netty/Nacos/Redis/Dubbo 适配层分离。职责、状态所有者与并发边界见 [架构文档](docs/architecture.md)。

## 已知限制

- 不是生产级高可用产品：无 TLS 终结、插件市场、Kubernetes 控制器、计费系统与跨主机高可用。
- **控制台鉴权**：配置中心为单管理令牌（`ARGUSGATE_CENTER_ADMIN_TOKEN_HASH`），无多用户与角色权限；会话固定 15 分钟有效且仅保存在 `gateway-center` 进程内存中（重启失效）。经 nginx 反代后登录失败限速按容器源 IP 共享计数桶。数据面管理端点（`18081`）无账号体系，仅依赖 `127.0.0.1` 回环边界。
- **日志缓冲**：管理面访问日志查询使用进程内环形缓冲，默认容量 `1000` 条、保留 `30m`、单页上限 `100` 条，进程重启清空，不作长期存储与告警。
- **指标窗口**：控制台总览窗口统计每 `5s` 采样一次，环形容量 `720` 点（`1h`），固定 `60` 桶，仅支持 `5m | 15m | 1h`，不保留路由/模型维度，进程重启清空。
- LLM 链路用可控 fake provider 演练，未调用真实收费模型；配额与成本计量逻辑已验证，真实账单未验证。
- 压测为同机 4 vCPU 本地基线，不能外推生产容量或 SLA。
- 多配置中心租约竞争、PostgreSQL 行锁交接、长时间 soak、16 条以上 SSE 极限未验证。

## 文档

- [架构与统一语言](docs/architecture.md)
- [配置参考](docs/config-reference.md)
- [可观测性与运维契约](docs/observability.md)
- [本地 Compose 环境](deploy/README.md) · [LLM 部署示例](deploy/llm/README.md)

## 许可证

[MIT](LICENSE)
