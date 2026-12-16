<div align="center">

# ArgusGate

**统一流量治理 · 多协议转发 · 动态配置 · LLM 网关**

面向企业级网关核心链路的 Java 工程实现

![Java](https://img.shields.io/badge/Java-17-orange?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.16-6DB33F?logo=springboot&logoColor=white)
![Netty](https://img.shields.io/badge/Netty-EventLoop-4B8BBE)
![Dubbo](https://img.shields.io/badge/Dubbo-3.3.7-C71A36)
![Nacos](https://img.shields.io/badge/Nacos-3.3.0-1F6FEB)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white)

</div>

ArgusGate 是一个独立设计和实现的 Java API / LLM 网关，基于 **Java 17、Spring Boot 3.5.16 与 Netty**，将请求接入、路由治理、服务发现、多协议转发、动态配置、灰度发布和 LLM 流量管理整合为一条边界清晰、行为确定、可观测、可验证的完整链路。

## 核心亮点

- **全链路流量治理**：Netty 高性能入口、不可变配置快照、显式过滤器链、路由匹配、API Key 鉴权、Redis Lua 令牌桶限流、超时/重试/熔断/实例被动健康。
- **多协议统一接入**：HTTP 上游转发与 Dubbo 3 泛化调用统一编排；Dubbo 无需下游接口 JAR，阻塞调用通过有界业务线程池与 Netty EventLoop 隔离。
- **配置发布与回滚**：`gateway-center` 基于 PostgreSQL 管理配置版本、Outbox、租约、审计与幂等发布，通过 Nacos CAS 推送完整配置，网关独立校验后原子切换。
- **稳定灰度路由**：按 API Key、Owner 或请求头做稳定哈希分桶，比例调整只移动阈值边界；支持基线回退，在途请求固定旧快照。
- **LLM 网关能力**：OpenAI 兼容 Chat Completions、Token 配额预扣/结算/释放、成本计量、主备切换，以及支持背压、取消、空闲超时和总时长上限的 SSE 流式转发。
- **工程级可观测性与交付**：访问日志脱敏、traceId、Micrometer/Prometheus 指标、liveness/readiness、只读配置快照、Docker Compose 完整本地环境与自动化测试体系。

## 系统架构

```mermaid
flowchart LR
    Client["客户端 / 业务服务"] --> Entry

    subgraph Core["gateway-core · 流量治理"]
        Entry["Netty HTTP 入口"] --> Chain["过滤器链<br/>AccessLog → Route → ApiKey → RateLimit → Gray"]
        Chain --> Executor["ResilientUpstreamExecutor<br/>超时 · 重试 · 熔断 · 实例选择"]
        Executor --> HTTP["HTTP 转发"]
        Executor --> Dubbo["Dubbo 泛化调用"]
        Executor --> LLM["LLM Gateway<br/>配额 · 主备切换 · SSE"]
        Chain --> Prom["Prometheus / Micrometer"]
    end

    subgraph Control["gateway-center · 配置管理"]
        Center["版本 / 发布 / 审计 / 回滚"] --> PG[(PostgreSQL)]
        Center -->|"Nacos CAS 发布"| Nacos[(Nacos)]
    end

    Nacos -->|"配置快照 · 服务发现"| Chain
    SDK["gateway-sdk · 服务注册"] -->|"批量注册实例"| Nacos

    Redis[(Redis<br/>Lua 限流 · Token 配额)] -->|"令牌桶限流"| Chain
    Redis -->|"Token 配额"| LLM

    HTTP --> Upstream["下游 HTTP 服务"]
    Dubbo --> Provider["Dubbo Provider"]
    LLM --> Model["OpenAI 兼容模型服务"]
```

`gateway-core` 是流量治理上下文，`gateway-center` 是配置管理上下文，`gateway-sdk` 是服务注册上下文。上下文之间只通过配置契约、注册元数据和公开接口通信；`gateway-core` 不依赖 `gateway-center`，配置中心不位于请求转发热路径。详细设计见 [架构文档](docs/architecture.md)。

## 能力全景

| 领域 | 核心能力 | 关键设计 |
|---|---|---|
| 接入与路由 | Netty HTTP 入口、Keep-Alive、请求体限制、精确/前缀路由、方法约束、路径改写 | 不可变配置快照，非法候选保留旧快照，在途请求固定版本 |
| 访问控制 | API Key 鉴权、状态与过期时间校验、路由级权限、可信身份传递 | 仅存 SHA-256 哈希，恒定时间比较，敏感字段全链路脱敏 |
| 限流 | Redis Lua 原子令牌桶，支持 Route / API Key / Owner / Client IP 维度 | 服务端时间计算补充量，支持 Fail-open / Fail-closed 与自动恢复 |
| 服务发现 | Nacos 配置监听与实例订阅、平滑加权轮询、实例被动摘除与恢复探测 | 订阅代次隔离、指数退避与单飞对账，断连保留最后成功目录 |
| 终端容错 | 单次超时与总预算、有限安全重试、路由级三态熔断、优雅关闭 | 逻辑请求与上游尝试分离计数，取消与超时共享有界资源释放 |
| 多协议调用 | HTTP 转发、Dubbo 3 泛化调用、类型严格转换与参数校验 | 有界 Dubbo 线程池，Reference 租约与生命周期管理 |
| 配置中心 | 版本管理、发布、回滚、审计、幂等、漂移检测、Nacos CAS 发布 | PostgreSQL 状态机与租约，发布、确认、网关应用三层边界清晰 |
| 灰度路由 | 稳定哈希分桶、按比例灰度、候选不可用回退基线、版本维度指标 | 比例单调、版本隔离、不溢出候选、不记录分流键敏感值 |
| LLM 网关 | 模型路由、Token 配额、成本计量、主备切换、SSE 流式转发 | 首个完整事件前可切换，配额终态唯一，事件背压与取消语义明确 |
| 可观测性 | 访问日志、traceId、Prometheus 指标、健康检查、配置快照 | 读模型统一输出，标签低基数并经过安全归一化处理 |

## 工程质量

- **并发与资源边界**：Netty EventLoop 不执行阻塞操作；Dubbo 调用、SSE 流与配额结算有界隔离；ByteBuf 在正常与异常路径均正确释放。
- **状态所有权清晰**：配置快照、服务目录、熔断器、配额记录、发布状态分别由单一所有者维护，避免“大类承担所有职责”。
- **失败语义确定**：鉴权、限流、熔断、重试、配置更新、依赖降级、优雅关闭和取消均有明确错误映射与状态转换规则。
- **安全默认值**：凭据哈希存储，日志与控制台输出脱敏，管理面默认仅监听本机回环地址，部署示例不包含可用默认密码。
- **测试与验证**：覆盖单元、协议、集成、并发与 Lua 契约测试；提供完整本地 Compose 环境联调 Nacos、PostgreSQL、Redis、Dubbo 与 Prometheus。

## 模块结构

| 模块 | 职责 | 项目内依赖 |
|---|---|---|
| `gateway-model` | 跨上下文共享的配置候选、Route、鉴权/限流/容错/LLM 契约与严格 JSON 编解码 | 无 |
| `gateway-core` | 流量治理：Netty 入口、配置快照、过滤器链、限流、灰度、容错、Nacos 适配、HTTP 与 Dubbo 调用、管理面与观测 | `gateway-model` |
| `gateway-center` | 配置管理：PostgreSQL 版本、Outbox、租约、审计、幂等与 Nacos CAS 发布工作器 | `gateway-model` |
| `gateway-sdk` | 下游端点注解扫描、校验、Nacos 批量注册与客户端生命周期 | 无 |
| `demo-provider` | 示例下游，使用 SDK 注册 HTTP 与 Dubbo 端点 | `gateway-sdk` |
| `deploy` | 本地 Compose、Nacos/Redis/LLM 部署示例与 Prometheus 配置 | 无 |

## 快速开始

需要 Java 17、Maven 与依赖仓库网络。先打包示例下游和网关：

```bash
mvn -pl demo-provider -am package -DskipTests
mvn -pl gateway-core -am package -DskipTests
```

启动示例下游（端口 `8082`）：

```bash
java -jar demo-provider/target/demo-provider-0.1.0-SNAPSHOT.jar
```

在另一个终端生成随机本地 Key（明文只留在当前 shell，不写仓库或日志）并启动网关：

```bash
ARGUSGATE_DEMO_API_KEY="$(openssl rand -hex 32)"
export ARGUSGATE_DEMO_API_KEY_HASH="$(printf '%s' "$ARGUSGATE_DEMO_API_KEY" | sha256sum | cut -d ' ' -f 1)"

java -jar gateway-core/target/gateway-core-0.1.0-SNAPSHOT.jar > /tmp/argusgate-core.log 2>&1 &
ARGUSGATE_GATEWAY_PID=$!

# 无 Key：401 并带 WWW-Authenticate
curl -i 'http://localhost:8080/api/demo/echo/hello?name=argus'
# 有效 Key：200，回显可信身份
curl -i 'http://localhost:8080/api/demo/echo/hello?name=argus' \
  -H "X-API-Key: $ARGUSGATE_DEMO_API_KEY"
# 路由匹配先于鉴权：404
curl -i 'http://localhost:8080/not-found'
```

管理面默认只监听 `127.0.0.1:18081`（无账号体系，不能暴露公网）：

```bash
curl -fsS http://127.0.0.1:18081/actuator/health/readiness
curl -fsS http://127.0.0.1:18081/actuator/prometheus
curl -fsS http://127.0.0.1:18081/actuator/configsnapshot
```

验证后停止网关、示例下游并清除变量：

```bash
kill "$ARGUSGATE_GATEWAY_PID"
unset ARGUSGATE_DEMO_API_KEY ARGUSGATE_DEMO_API_KEY_HASH ARGUSGATE_GATEWAY_PID
```

## 完整 Compose 环境

完整环境包含 `gateway-core`、`gateway-center`、两个同时提供 HTTP/Dubbo 的 demo、Nacos、PostgreSQL、Redis 和 Prometheus。所有宿主机端口仅绑定 `127.0.0.1`，PostgreSQL 不发布端口。变量准备、启动顺序、配置发布与回滚示例见 [本地 Compose 环境](deploy/README.md)。

```bash
cp deploy/.env.example deploy/.env
# 按 deploy/README.md 生成随机本地凭据后：
docker compose -f deploy/docker-compose.yml up -d nacos redis postgres
docker compose -f deploy/docker-compose.yml up -d
```

## 测试

在仓库根目录运行：

```bash
mvn clean verify
git diff --check
git status --short
```

涉及 Lua 配额脚本时额外运行（可用 Lua 5.1 兼容解释器或带 LuaJIT 的 Neovim）：

```bash
nvim --headless -u NONE -i NONE -l gateway-core/src/test/lua/token-quota-contract.lua
```

## 文档

- [架构与统一语言](docs/architecture.md)
- [配置参考](docs/config-reference.md)
- [可观测性与运维契约](docs/observability.md)
- [本地 Compose 环境](deploy/README.md)
- [Nacos 配置与服务发现](deploy/nacos/README.md)
- [Redis 限流](deploy/redis/README.md)
- [LLM 部署示例](deploy/llm/README.md)

## 工程边界

ArgusGate 聚焦于把网关核心机制做成边界清晰、测试充分、故障行为明确的工程实现，不是完整商业网关产品，也不替代 Spring Cloud Gateway、Kong 或 APISIX。当前不包含插件市场、TLS 终结、Kubernetes 控制器、JWT、管理端前端、计费系统或跨主机高可用部署，默认不调用任何真实收费模型。
