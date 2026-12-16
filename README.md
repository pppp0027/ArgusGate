# ArgusGate

ArgusGate 是一个独立设计和实现的 Java API / LLM 网关，目标是把网关核心链路做成**可讲清、可测试、可压测、可排障**的完整实现。

**它是什么：** 基于 Java 17、Spring Boot 3.5.16 和 Netty 的网关数据面，支持 HTTP 转发、Dubbo 泛化调用、API Key 鉴权、Redis Lua 令牌桶限流、超时/重试/熔断/实例健康、Nacos 配置与服务发现、SDK 自动注册、PostgreSQL 配置中心发布/回滚、稳定灰度路由，以及 OpenAI 兼容 Chat Completions 的 Token 配额、成本计量、主备切换与 SSE 流式转发。项目带有可隔离运行的 Compose 演练环境、故障注入脚本和压测脚本，并用代码、测试、演练与压测证据约束每条结论。

**它不是什么：** 不是生产级高可用网关产品，不替代 Spring Cloud Gateway、Kong 或 APISIX；没有插件市场、TLS 终结、Kubernetes 控制器、JWT/管理端前端、计费系统或跨主机高可用部署；默认不调用任何真实收费模型。定位差异见 [架构文档](docs/architecture.md#与成熟网关的定位差异)。

## 当前状态（2026-12-16）

| 范围 | 状态与证据 |
|---|---|
| 任务 001～013 功能实现 | 已完成代码与本地自动化测试，覆盖 HTTP、鉴权、配置快照、限流、容错、Dubbo、SDK 注册、配置中心、灰度和 LLM/SSE |
| 014A 真实组件综合演练 | 初跑 145 项检查 **142 PASS / 3 FAIL**；任务 014.1 修复三项缺陷后于 2026-12-16 在隔离 Compose `argusgate-drill` 复跑 **146 项全部 PASS**（146/146），详见 [故障演练](docs/fault-drills.md#任务-0141-缺陷修复与隔离复跑记录2026-12-16) 与[脱敏复跑证据](docs/evidence/fault-drill-2026-12-16.json) |
| 014B 压测基线 | 8 类场景 × 3 轮有效（直连 HTTP、网关 HTTP、Redis 限流、限流拒绝、Dubbo echo、LLM 非流式、SSE 2/8/16 并发、配置热更新）；同机 4 vCPU 共享主机，仅作相对基线，详见 [压测记录](docs/benchmark.md) 与[脱敏原始结果](docs/evidence/benchmark-2026-12-15.json) |
| 014C 文档收口 | 本文件、路线图、架构、观测、部署、LLM、故障、压测和任务 013 后续边界已同步；**项目作者口述理解验收尚未完成**，见下文清单 |
| 014.1 演练缺陷修复（含 014.1.1 后续修复） | 三项缺陷已修复并补回归测试：Nacos 发现恢复、配置中心数据库不可用返回 503 `INFRASTRUCTURE_UNAVAILABLE`、优雅关闭取消直接断连并区分 `outcome`；全量复跑 146/146 PASS。任务 014.1.1 修复合法缩容到零时恢复待确认不清除，并把中心 503 收窄为仅基础设施类异常（完整性冲突、SQL/映射类数据访问异常返回 500 `INTERNAL_ERROR`）；全量 `mvn test` 1538 项通过，2026-12-16 在隔离 Compose `argusgate-drill` 复核受影响场景 **12/12 PASS**（停库 503、Nacos 重启恢复、重连后空目录确认/对账停止/再注册恢复）。随后按用户追加要求在全新隔离栈补跑完整演练矩阵 **157/157 PASS** 与 014B 8 类场景各 3 轮有效压测复跑（配置中心恢复基础配置；同机共享 4 vCPU 结果仅作相对观测）。详见 [任务 014.1](docs/tasks/014.1-drill-defect-fixes.md)、[任务 014.1.1](docs/tasks/014.1.1-review-followup-fixes.md)、[故障演练](docs/fault-drills.md#任务-01411-评审后续修复记录2026-12-16) 与[压测记录](docs/benchmark.md) |

### 已验证与限制

- **已在真实隔离 Compose 中验证：** Nacos 与 SDK 的 HTTP/Dubbo 注册注销、Dubbo 泛化与线程隔离、Redis 真实 Lua 限流（含 fail-open/fail-closed 与恢复）、PostgreSQL 配置中心发布/回滚/漂移冲突/审计/重启持久化、灰度分桶/回退、fake provider 下 LLM 配额/成本/主备切换/SSE 取消/背压/超时/保守结算、演示实例/全部 demo/Redis/Nacos/PostgreSQL/中心/provider/网关关闭等故障注入；014.1 复跑还验证了 Nacos 重启后 30 秒窗口内自动恢复、数据库故障 503 安全响应和优雅关闭取消口径。
- **原三项演练缺陷（014.1 已修复）：** (1) Nacos 重启后发现目录不能同步的问题，通过重连确认与降级兜底对账修复，复跑恢复耗时约 `292.4ms`（单次观测）；(2) PostgreSQL 停止时配置中心写入已返回 `503 INFRASTRUCTURE_UNAVAILABLE` 安全响应，版本/审计/确认状态恢复后一致；(3) 优雅关闭超时取消已改为直接关闭连接且不写响应，访问日志与请求指标区分 `shutdown_cancelled`/`client_disconnected`。任务 014.1.1 进一步修复了合法缩容到零时恢复状态不清除，并将中心 503 映射收窄到基础设施类异常，完整性冲突与 SQL/映射类数据访问异常改按 500 `INTERNAL_ERROR` 安全返回；后续真实环境复核（2026-12-16，隔离 Compose followup 组 12/12 PASS）验证了停库 503 安全响应、Nacos 重启后 30 秒内恢复、重连后实例不回来时确认空目录/readiness 恢复/降级对账停止以及实例再注册后目录恢复；随后在全新隔离栈补跑完整演练矩阵 **157/157 PASS** 与 014B 8 类场景各 3 轮有效压测复跑。
- **未验证项：** 真实收费模型/真实第三方 provider、实际账单与费用、生产多实例/多中心租约竞争与 PostgreSQL 行锁交接、TLS/备份/高可用/Kubernetes、长时间 soak、16 条以上 SSE 极限和各路径生产容量。单机演练与压测结果不能外推生产，也不能把“看过文档/测试数量”当作理解验收。

## 核心链路理解验收清单（待项目作者完成）

014C 要求项目作者脱离 AI、合上代码能讲清并现场定位以下 12 项。**截至 2026-12-15 尚未完成口述验收**，题目见 [任务 014 §11](docs/tasks/014-benchmark-fault-drill-closeout.md#11-理解验收清单)：

1. 一次 HTTP 请求从 Netty 到下游再返回的完整链路；
2. 配置快照为什么不可变，在途请求为什么固定旧版本；
3. API Key 鉴权、限流、熔断和重试的执行顺序；
4. Nacos 服务目录、负载均衡、实例摘除和恢复探测；
5. Dubbo 泛化为什么不需要下游接口 JAR，Reference 如何管理；
6. SDK 如何扫描端点、批量注册和有序注销；
7. 配置中心 desired、Outbox、租约、Nacos CAS 和网关应用的区别；
8. 灰度稳定分桶、比例单调性和版本隔离；
9. LLM Token 预扣、结算、释放、过期和保守结算；
10. SSE 首事件前切换、背压、取消、空闲超时和总时长上限；
11. 指标、日志和 traceId 如何定位一次故障；
12. 压测瓶颈、测量误差和不能外推到生产的理由。

## 技术基线

Java 17、Spring Boot 3.5.16、Dubbo 3.3.7、Maven 多模块，根包 `com.pppp.argusgate`，项目版本 `0.1.0-SNAPSHOT`。

| 模块 | 职责 | 项目内依赖 |
|---|---|---|
| `gateway-model` | 跨上下文共享的完整配置候选、Route、鉴权/限流/容错/LLM 契约与严格 JSON 编解码 | 无 |
| `gateway-core` | 流量治理：Netty 入口、配置快照、过滤器链、限流、灰度、容错、Nacos 适配、HTTP 与 Dubbo 调用、管理面与观测 | `gateway-model` |
| `gateway-center` | 配置管理：PostgreSQL 版本、Outbox、租约、审计、幂等与 Nacos CAS 发布工作器 | `gateway-model` |
| `gateway-sdk` | 下游端点注解扫描、校验、Nacos 批量注册与客户端生命周期 | 无 |
| `demo-provider` | 示例下游，使用 SDK 注册 HTTP 与 Dubbo 端点 | `gateway-sdk` |
| `deploy` | 本地 Compose、Nacos/Redis/LLM 部署示例与任务 014 隔离演练环境，不是 Maven 模块 | 无 |

`gateway-core` 不依赖 `gateway-center`，配置中心不参与请求转发，不建万能 `common` 模块。详细职责、状态所有者与并发边界见 [架构文档](docs/architecture.md)。

## 最小本地演示

需要 Java 17、Maven 与依赖仓库网络。先打包两个应用：

```bash
mvn -pl demo-provider -am package -DskipTests
mvn -pl gateway-core -am package -DskipTests
```

启动示例下游（端口 `8082`）：

```bash
java -jar demo-provider/target/demo-provider-0.1.0-SNAPSHOT.jar
```

在另一个终端生成随机本地 Key（明文只留在当前 shell，不写仓库或日志）：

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

## 完整 Compose 环境与隔离演练

默认完整环境包含 gateway-core、gateway-center、两个同时提供 HTTP/Dubbo 的 demo、Nacos、PostgreSQL、Redis 和 Prometheus，所有宿主机端口仅绑定 `127.0.0.1`，PostgreSQL 不发布端口。变量准备、启动顺序、配置发布与回滚示例见 [本地 Compose 环境](deploy/README.md)。

```bash
# 查看部署说明并准备未提交的 deploy/.env（示例变量见 deploy/.env.example）
cp deploy/.env.example deploy/.env
# 按 deploy/README.md 第 1 节生成随机本地凭据后：
docker compose -f deploy/docker-compose.yml up -d nacos redis postgres
docker compose -f deploy/docker-compose.yml up -d
```

任务 014A/014B 使用**独立 Compose project `argusgate-drill`**、本地可控 fake LLM provider、内存上限和随机 `0600` 凭据，不改变默认 Compose 启动行为；一键准备、验证、压测和清理脚本见 [演练说明](deploy/drill/README.md)。执行真实容器演练（启动/停止/删除容器与卷、发布 Nacos 配置、写 PostgreSQL、注入故障）前须取得当次明确批准。LLM 部署与 fake provider 边界见 [LLM 部署说明](deploy/llm/README.md)。

## 测试、演练与压测

在仓库根目录（需要 Java 17、Maven 与网络）运行：

```bash
mvn clean verify
git diff --check
git status --short
```

- 涉及 Lua 配额脚本时额外运行：

```bash
nvim --headless -u NONE -i NONE -l gateway-core/src/test/lua/token-quota-contract.lua
```

- 014A 隔离综合演练（需要已准备隔离栈并获授权）：

```bash
./deploy/drill/prepare.sh
./deploy/drill/verify.sh
./deploy/drill/cleanup.sh --delete-credentials
```

- 014B 压测（默认 3 轮 × 10s；正式归档使用 `--rounds 3 --duration 5 --warmup 2`）：

```bash
./deploy/drill/bench.sh --rounds 3 --duration 5 --warmup 2
```

测试与演练的细节、配置、指标、日志字段和故障定位入口分别见 [配置参考](docs/config-reference.md)、[可观测性与运维契约](docs/observability.md)、[故障演练](docs/fault-drills.md) 和 [压测记录](docs/benchmark.md)。

## 项目文档

- [项目规则](AGENTS.md)
- [Git 提交说明规范](docs/commit-convention.md)
- [项目路线图](docs/roadmap.md)
- [架构与统一语言](docs/architecture.md)
- [配置参考](docs/config-reference.md)
- [可观测性与运维契约](docs/observability.md)
- [故障演练](docs/fault-drills.md)
- [压测记录](docs/benchmark.md)
- [014B 压测原始聚合结果](docs/evidence/benchmark-2026-12-15.json)
- [014A 故障演练脱敏结果](docs/evidence/fault-drill-2026-12-15.json)
- [014.1 故障演练脱敏复跑结果](docs/evidence/fault-drill-2026-12-16.json)
- [本地 Compose 环境](deploy/README.md)
- [014 隔离演练说明](deploy/drill/README.md)
- [LLM 部署示例](deploy/llm/README.md)
- [本地 Redis 限流演练](deploy/redis/README.md)
- [本地 Nacos 配置与服务发现演练](deploy/nacos/README.md)
- 任务文档：
  - [001 初始化骨架](docs/tasks/001-init-skeleton.md)
  - [002 最小 HTTP 转发](docs/tasks/002-minimal-http-forwarding.md)
  - [003 过滤器链与 API Key 鉴权](docs/tasks/003-filter-chain-api-key-auth.md)
  - [004 路由配置模型与原子更新](docs/tasks/004-route-config-atomic-update.md)
  - [005 Nacos 配置与服务发现](docs/tasks/005-nacos-config-discovery.md)
  - [006 Redis Lua 令牌桶限流](docs/tasks/006-redis-lua-rate-limit.md)
  - [007 超时、重试、熔断与实例健康](docs/tasks/007-timeout-retry-circuit-breaker-instance-health.md)
  - [008 指标、健康检查与部署](docs/tasks/008-observability-health-deployment.md)
  - [009 Dubbo 泛化调用](docs/tasks/009-dubbo-generic-invocation.md)
  - [010 SDK 自动注册](docs/tasks/010-sdk-auto-registration.md)
  - [011 配置中心发布、审计与回滚](docs/tasks/011-config-center-publish-audit-rollback.md)
  - [011.1 配置中心评审修复与验收记录](docs/tasks/011.1-config-center-review-fixes.md)
  - [012 灰度路由](docs/tasks/012-gray-routing.md)
  - [013 LLM 网关扩展](docs/tasks/013-llm-gateway-extension.md)
  - [014 真实演练、压测基线与文档收口](docs/tasks/014-benchmark-fault-drill-closeout.md)
  - [014.1 演练缺陷修复](docs/tasks/014.1-drill-defect-fixes.md)
  - [014.1.1 评审后续修复](docs/tasks/014.1.1-review-followup-fixes.md)
