# 任务 002 补充：HTTP 转发错误映射修复与后续完善清单

## 目标

修复任务 002 中连接超时被错误映射为 `504 GATEWAY_TIMEOUT` 的问题，使实现符合原任务和配置文档约定；记录本轮发现的资源、生命周期、配置校验和职责边界问题，明确后续处理阶段，避免遗漏或一次性扩大实施范围。

本任务安排在任务 002 完成后、任务 003 开始前执行。立即实施范围仅包含错误映射修复及回归测试；后续完善清单是待办记录，应在对应阶段写入当次任务文件后再实施。

## 前置条件

- 阅读根目录 `CLAUDE.md`、`docs/tasks/002-minimal-http-forwarding.md` 和 `docs/config-reference.md`。
- 任务 002 的最小 HTTP 转发链路已完成。
- 动手前列出将创建或修改的文件；仅修改本任务范围内文件。
- 不读取或复制任何教程项目代码。

## 一、立即修复：连接超时错误映射

### 问题与原因

位置：`gateway-core/src/main/java/com/pppp/argusgate/core/invoker/HttpForwardingService.java` 的 `mapFailure`。

当前方法先解包 `CompletionException`、`ExecutionException`，再将所有 `HttpTimeoutException` 和 `TimeoutException` 映射为 `GATEWAY_TIMEOUT`。但 `HttpConnectTimeoutException` 继承自 `HttpTimeoutException`，因此连接建立超时也会落入 504 分支。

既有约定见：

- `docs/tasks/002-minimal-http-forwarding.md` 的“错误处理”：连接失败返回 502，响应超时返回 504。
- `docs/config-reference.md` 的“转发与错误行为”：明确要求连接超时返回 `502 BAD_GATEWAY`。

### 修复要求

1. 保留异步异常包装的逐层解包逻辑。
2. 解包后优先识别 `HttpConnectTimeoutException`，映射为 `502 BAD_GATEWAY`。
3. 其他 `HttpTimeoutException` 和响应总时限产生的 `TimeoutException` 继续映射为 `504 GATEWAY_TIMEOUT`。
4. 普通连接失败等其他上游调用异常继续映射为 `502 BAD_GATEWAY`。
5. 错误响应沿用既有 JSON 结构及 `X-Trace-Id`，不暴露异常堆栈、内部地址或敏感信息。
6. 不改变连接超时、响应总时限和取消机制，不引入重试或新的错误码。

### 测试要求

新增针对 `HttpForwardingService` 的确定性测试，通过可控的上游调用失败验证公开转发入口的最终响应，不依赖外部网络、不可路由地址或操作系统连接超时行为。可在测试中使用现有测试依赖提供的替身能力，不为此新增生产接口或扩大方法可见性。

至少覆盖：

| 上游失败 | 预期状态码 | 预期 JSON code |
|---|---:|---|
| `HttpConnectTimeoutException` | 502 | `BAD_GATEWAY` |
| 经 `CompletionException` 包装的 `HttpConnectTimeoutException` | 502 | `BAD_GATEWAY` |
| 经 `ExecutionException` 包装的 `HttpConnectTimeoutException` | 502 | `BAD_GATEWAY` |
| 多层异步包装后的 `HttpConnectTimeoutException` | 502 | `BAD_GATEWAY` |
| 普通 `HttpTimeoutException` | 504 | `GATEWAY_TIMEOUT` |
| 响应总时限产生的 `TimeoutException` | 504 | `GATEWAY_TIMEOUT` |
| 普通连接失败，如 `ConnectException` | 502 | `BAD_GATEWAY` |

- 对连接超时的错误响应同时断言 JSON `traceId` 与响应头 `X-Trace-Id` 正确。
- 核心连接超时用例必须能够在修复前复现 504、修复后通过 502 断言。
- 保留并运行现有 `HttpForwardingIntegrationTest`，验证真实连接不可达仍返回 502、真实响应超时仍返回 504。
- 现有集成测试中的连接不可达场景不能代替连接超时专项测试。

### 预计改动文件

实施前确认最终清单，预计仅涉及：

- 修改 `gateway-core/src/main/java/com/pppp/argusgate/core/invoker/HttpForwardingService.java`。
- 新增 `gateway-core/src/test/java/com/pppp/argusgate/core/invoker/HttpForwardingServiceTest.java`。

现有任务与配置文档的错误语义已经正确，本修复不新增配置，也不改写既有约定。

## 二、后续完善清单（不在本修复中实施）

### 1. 上游响应体大小限制

**现状与影响：** `HttpUpstreamInvoker` 使用 `BodyHandlers.ofByteArray()` 完整聚合响应体，目前没有响应大小上限。单次超大响应或多个大响应并发时，可能带来较高内存占用；请求体上限无法约束上游响应体。

**处理阶段：** 在后续 HTTP 转发硬化任务中补齐，最迟在任务 014 压测前明确处理结果；任务 013 的 SSE 流式转发另行设计，不能直接复用全量聚合方案。

**后续要求：**

- 若继续聚合普通 HTTP 响应，增加可配置的响应体硬上限，在接收过程中累计字节并及时取消超限调用，不能先完整聚合再判断。
- 不能只信任 `Content-Length`；无该头或分块传输时仍必须受限。
- 在对应任务中明确配置名、默认值、上限范围、超限响应语义和资源释放行为，并同步 `docs/config-reference.md`。
- 测试覆盖恰好达到上限、超过上限、无 `Content-Length` 的响应，以及超限后的调用取消与资源释放。
- 本清单不提前引入 SSE、背压框架或新的客户端依赖。

### 2. 有限等待在途请求的优雅停机

**现状与影响：** `NettyHttpServer.stop()` 先关闭监听通道，然后直接关闭子连接，再关闭 EventLoopGroup。现有实现满足任务 002 的基本生命周期要求，但在途请求可能因子连接关闭而中断，尚未实现完整排空。

**处理阶段：** 在后续生命周期硬化任务中落实，最迟在任务 008 部署验收时补齐。

**后续要求：**

- 停机后停止接收新连接，并为已有 Keep-Alive 连接明确停止接收新请求的行为。
- 在有界时间内等待已接收请求完成并写回响应，超过期限后取消剩余上游调用、关闭连接，再释放线程资源。
- 不能在 Netty EventLoop 中阻塞等待排空。
- 在对应任务中明确排空等待时限、Spring 生命周期协调方式及必要配置，并更新配置与架构文档。
- 测试覆盖在途请求正常完成、超时强制结束、空闲连接关闭及重复停止；使用同步信号协调测试，避免仅靠固定休眠判断时序。

### 3. 路由冲突与 strip-prefix 校验

**现状与影响：** 当前校验了重复路由 ID，尚未拒绝相同路径模式且 HTTP 方法集合有交集的路由；此时匹配结果依赖配置顺序。`strip-prefix` 仅要求非负，超过实际路径段数时会改写为 `/`，可能掩盖配置错误。

**处理阶段：** 优先纳入任务 004“路由配置模型与原子更新”，并在任务 011 配置中心发布前复用同一套校验规则。

**后续要求：**

- 拒绝相同路径模式且方法集合有交集的路由，校验前统一方法大小写，错误信息应定位冲突的路由和方法。
- 允许相同路径模式配置互不相交的方法集合；保留精确路径与前缀路径、更长前缀与更短前缀之间已有的优先级规则，不把正常的层级匹配视为冲突。
- 明确 `strip-prefix` 上界：精确路径按固定路径段数校验；前缀模式应明确按固定前缀段数还是运行时请求段数约束，并写入对应任务与配置文档后实施。
- 覆盖冲突与非冲突配置、方法大小写、路径层级、根路径、前缀模式及 `strip-prefix` 边界；非法更新必须保留旧路由配置。
- 校验规则不依赖 Netty、Nacos 或配置中心的具体 API，不在本任务中实现配置热更新。

### 4. 请求编排与上游调用职责分离

**现状与影响：** `HttpForwardingService` 位于 `invoker` 包，实际承担请求合法性检查、路由匹配、调用编排、错误响应和 traceId 处理；`HttpUpstreamInvoker` 才负责具体的 HTTP 上游调用。引入过滤器链后，需明确这些职责的归属。

**处理阶段：** 纳入任务 003“过滤器链与 API Key 鉴权”，随请求处理链设计一并调整。

**后续要求：**

- 区分协议适配、请求编排、过滤器执行和上游调用，编排代码不直接依赖 JDK HTTP 客户端细节。
- 包名与类名随实际职责确定；`invoker` 保留上游调用能力，不因移动类而新增没有边界价值的接口或中间层。
- 保留异步控制流、取消传播和错误映射语义，包括本任务修复的连接超时 502 规则。
- 对过滤器顺序、鉴权失败不调用上游及原有转发行为补齐测试，并同步 `docs/architecture.md`。
- 本修复不提前实现过滤器链、鉴权或大范围包结构调整。

## 明确不做

- 不在执行本修复时实施后续完善清单。
- 不新增配置、错误码、依赖、模块或通用工具包。
- 不实现重试、熔断、负载均衡、SSE、配置中心或其他原任务范围外功能。
- 不提交 Git，除非用户明确要求。

## 验收

以下命令用于实施本任务后的代码验收；仅编写本任务文档不代表修复已完成。

在仓库根目录依次运行并报告结果：

```bash
mvn test
git diff --check
git status --short
```

验收标准：

1. 连接超时及异步包装后的连接超时返回 `502 BAD_GATEWAY`，有确定性回归测试覆盖。
2. 普通响应超时与响应总时限仍返回 `504 GATEWAY_TIMEOUT`，普通连接失败仍返回 502。
3. 错误 JSON 与 traceId 行为符合既有约定，现有转发集成测试全部通过。
4. 改动限于错误映射与相关测试，没有提前实施后续完善项。
5. 汇报实际改动文件、测试结果和未完成项；后续完善项单独列为待办，不能计入本修复完成范围。
