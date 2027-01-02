# R5-A：LLM 协议归一化、能力目录与多模态/非聊天端点扩展

状态：**待实施**
关联基线：
- ArgusGate 前置基线：[013-llm-gateway-extension.md](013-llm-gateway-extension.md)、[S1-A-http-gateway.md](S1-A-http-gateway.md)（当前主线 `main` @ `86c20df`，1574 项测试全绿）。

执行红线（严格遵循 ArgusGate `AGENTS.md`）：
- **独立网关边界**：ArgusGate 是独立部署、可被任意外部项目复用的通用 API / LLM 网关。仓库内（代码、测试、`deploy/` 示例、配置参考、架构文档、控制台）**不得耦合任何具体业务项目的名称、内部类名、私有元数据或专属部署清单**；对外仅暴露标准 HTTP 契约，由调用方在各自仓库维护对接配置与防腐层。
- 仅在隔离环境使用本地假上游（fake provider）测试，**严禁调用真实收费模型或真实外部 OSS**。
- Provider 地址、方言、超时、单价和 API Key **只能来自启动配置与环境变量**，严禁写入路由 YAML、Nacos JSON、配置中心版本、配置快照、日志或指标。
- 严守复杂度护栏：`GatewayConfigStore` 不得新增外部客户端、指标或转发逻辑；`MicrometerGatewayMetrics` 保持门面职责；不把 `LlmExecutor` / `ChatCompletions` 改造成上帝类。
- 保持 `013` 既有配置 100% 向后兼容与 `schemaVersion: 1` 规范化输出稳定；不破坏 `token-quota-v1.lua` 原子配额契约。
- 实施前切出独立工作分支（推荐 `feat/r5-a-llm-protocol-and-catalog`），严禁在 `main` 上直接提交；提交说明采用 Conventional Commits、英文类型与范围、中文摘要；提交、推送、创建 PR 与合并均须用户分别明确要求。

---

## 1. 背景、独立网关定位与代码现状差距

### 1.1 独立网关定位与双层契约模型

ArgusGate 的目标是将模型接入、鉴权、配额、限流、熔断、主备切换、方言归一化与观测收敛为独立网关基础设施，支持同一镜像/进程**零修改接入多个不同业务系统**（既可单实例按 `owner` / `api-key` / `allowed-routes` 多项目隔离复用，也可按项目独立部署并挂载外部配置）：

- **L1 标准兼容层（零改造成本接入）**：对外提供标准 OpenAI 兼容接口（`GET /v1/models`、`POST /v1/chat/completions`、`POST /v1/embeddings`、`POST /v1/images/generations`）以及行业事实标准重排接口（`POST /v1/rerank`）。任何使用 OpenAI SDK（Python/Node SDK、LangChain4j、Spring AI 等）或标准 HTTP 客户端的应用，仅配置 `base_url` 与 `api_key` 即可接入。
- **L2 ArgusGate 能力目录扩展层（向后兼容增强）**：由 ArgusGate 自主定义并维护 `GET /v1/models` 的结构化扩展字段（`display_name`、`model_type`、`status`、`capabilities`、`spec`）、统一 `reasoning_effort` / `reasoning_content` 协议与 `INVALID_CAPABILITY` 语义错误码。标准 OpenAI 客户端可安全忽略扩展字段；需要自动同步模型目录或精细控制思考/多模态能力的平台型调用方，通过自身防腐层消费 L2 契约。

### 1.2 代码现状差距与目标

当前 ArgusGate 仅落地了任务 `013` 的纯文本 `POST /v1/chat/completions` 透传链路，对照完整独立 LLM 网关需求存在以下具体代码级差距：

| 痛点维度 | ArgusGate 当前代码现状（已逐文件核实） | 本任务目标 |
| --- | --- | --- |
| **路由端点受限** | `Route.java` 硬编码 `UpstreamTarget.Llm` 仅允许 `POST /v1/chat/completions`，且禁止声明 `max-request-size-bytes` | 扩展支持 4 类推理 POST 路由（`/v1/chat/completions`、`/v1/embeddings`、`/v1/rerank`、`/v1/images/generations`）与 1 类目录 GET 路由（`GET /v1/models`）；允许聊天/多模态及大批量文本路由按 `RouteRequestSizeHandler` + `RequestBodyBudget` 显式配置请求体上限 |
| **无能力元数据与 `/v1/models`** | `LlmModel` 仅有 `(name, primary, fallback, quota, failover)`；网关无 `/v1/models` 端点，`ApiKeyAuthenticator.Result` 未把 `allowedRoutes` 透出给下游 | 为 `LlmModel` 增补向后兼容的 `displayName`、`modelType`、`capabilities`（含 `thinking`）、`spec`；新增 `UpstreamTarget.LlmCatalog` 承载 `GET /v1/models`，按 API Key 授权交集实时返回逻辑模型目录与健康态，零上游探测 |
| **思考强度未归一** | `ProviderRegistry.Provider` 无方言区分且 `endpoint()` 写死 `/v1/chat/completions`；`ChatCompletions` 不翻译 `reasoning_effort`、不处理多轮 `messages[].reasoning_content`、不归一非标准思考流字段（如 `delta.reasoning`） | 引入 `ProviderDialect` 与 `ReasoningProtocolTranslator`，将统一 `reasoning_effort`（`none`/`low`/`medium`/`high`）翻译至各上游协议；多轮 `reasoning_content` 按方言透传或安全剥离；输出统一归一至 `message.reasoning_content` / `delta.reasoning_content` |
| **多模态被拒且预扣爆炸** | `ChatCompletions.parse` 仅放行 `content[].type == "text"`，所有 `image_url` 直接返回 `400 BAD_REQUEST`；`reserved = (input.body().length + 3) / 4 + 16 + output` 会把 2 MiB Base64 图片误估成 ~524k Token 导致误触发 `429 LLM_QUOTA_EXCEEDED`；缺少 `INVALID_CAPABILITY` 错误码 | 放行并严检 `image_url`（data URI MIME 白名单 + 能力检查）；不支持识图的模型返回 `400 INVALID_CAPABILITY`；估算预扣 Token 时剔除图片 Base64 载荷，改为按“纯文本字节估算 + 单图有界估算值”计算 |
| **缺少 `reasoning_tokens` 计量** | `TokenUsage` 仅解析 `prompt_tokens` / `completion_tokens`，未提取 `completion_tokens_details.reasoning_tokens`；`LlmMetrics.Result` 与 `LlmMetricsRecorder` 无思考 Token 观测 | 解析并透传 `reasoning_tokens`，入日志与 Micrometer 指标，同时严守“OpenAI `completion_tokens` 已含 `reasoning_tokens`，绝不重复计费”不变量 |
| **非聊天端点缺失 & 响应上限写死** | 无 `/v1/embeddings`、`/v1/rerank`、`/v1/images/generations` 处理器；`ProviderClient.MAX_RESPONSE_BYTES` 写死 4 MiB（多张 `b64_json` 生图易触发 502）；`ProviderClient.send` 未向上游透传 `X-Trace-Id` | 抽取共享执行骨架，落地三大非聊天端点（含 `DASHSCOPE` rerank 适配）、按 provider 可配置响应上限（上限 32 MiB）并全链路透传 `X-Trace-Id` |

```mermaid
flowchart LR
    subgraph Clients["外部调用方（标准 OpenAI SDK / 平台应用 / 控制台）"]
        CatCli["目录同步客户端\n(消费 L1/L2 /v1/models)"]
        ChatCli["对话 / 多模态 / 工具客户端"]
        EmbCli["向量化客户端"]
        RerankCli["检索重排客户端"]
        ImgCli["文生图客户端"]
    end

    subgraph ArgusGate["ArgusGate (gateway-core)"]
        Auth["RouteFilter + ApiKeyFilter\n(Bearer / X-API-Key)\n+ RateLimitFilter"]
        Disp["LlmDispatcher"]
        Cat["LlmCatalogResponder\nGET /v1/models\n(仅读 Snapshot + 熔断状态)"]
        Sup["LlmExecutionSupport\n(预算 / Redis 配额 / 熔断 / 主备切换 / 账务)"]
        ChatOp["ChatCompletions +\nReasoningProtocolTranslator +\nSseEventNormalizer"]
        EmbOp["EmbeddingsOperation"]
        RerankOp["RerankOperation"]
        ImgOp["ImageGenerationsOperation"]
        Client["ProviderClient\n(X-Trace-Id + 可配响应上限)"]
    end

    subgraph Upstreams["上游模型服务（仅启动配置 + 环境变量凭据）"]
        OpenAI["OPENAI / OPENROUTER\n/ OLLAMA / VLLM"]
        DeepSeek["DEEPSEEK"]
        DashScope["DASHSCOPE\n(compatible / rerank)"]
        Native["Phase 2 可选:\nANTHROPIC / GEMINI"]
    end

    CatCli -->|"GET /v1/models"| Auth
    ChatCli -->|"POST /v1/chat/completions"| Auth
    EmbCli -->|"POST /v1/embeddings"| Auth
    RerankCli -->|"POST /v1/rerank"| Auth
    ImgCli -->|"POST /v1/images/generations"| Auth

    Auth --> Disp
    Disp --> Cat
    Disp --> Sup
    Sup --> ChatOp
    Sup --> EmbOp
    Sup --> RerankOp
    Sup --> ImgOp
    ChatOp --> Client
    EmbOp --> Client
    RerankOp --> Client
    ImgOp --> Client
    Client --> OpenAI
    Client --> DeepSeek
    Client --> DashScope
    Client -.->|"Phase 2 停止点确认后"| Native
```

---

## 2. 范围、分期策略与明确非目标

### 2.1 Phase 1（本任务默认必交付范围）

1. **领域模型与配置契约（`gateway-model` / `gateway-core` / `gateway-center`）**：
   - `UpstreamTarget` 新增 `LlmCatalog`；`Route` 开放 4 条 POST 推理路径与 1 条 GET 目录路径，并允许推理路由声明 `max-request-size-bytes`。
   - `LlmModel` 增补可选的 `displayName`、`modelType`、`capabilities`（含 `thinking`，统一使用 `none`/`low`/`medium`/`high` 语义）、`spec`；`LlmModel.Quota.maxOutputTokens` 对非聊天模型放宽为可选。
   - `ProviderRegistry.Provider` 增补 `dialect`、`thinkingBudgets`、`endpointPaths`、`imagePriceMicrounitsPerImage`、`rerankPriceMicrounitsPerCall`、`maxResponseBytes`、`supportsReasoningHistory`。
   - 同步 `LlmRouteJsonCodec`、`GatewayConfigJsonCodec`、`GatewayConfigValidator`、`LlmRouteProperties`、`RouteYamlSchema` 与 `gateway-center` 共享校验。
2. **授权逻辑模型目录（`GET /v1/models`）**：
   - 复用 `ApiKeyFilter`（`Authorization: Bearer` 与 `X-API-Key`），按 API Key `allowedRoutes` 聚合授权逻辑模型，派生熔断健康状态，零上游 I/O。
3. **`POST /v1/chat/completions` 协议归一化、多模态与思考计量**：
   - Phase 1 方言族：`OPENAI`（默认）、`DEEPSEEK`、`DASHSCOPE`、`OPENROUTER`、`OLLAMA`、`VLLM`。
   - 统一 `reasoning_effort`（`none`/`low`/`medium`/`high`）校验与翻译、多轮 `messages[].reasoning_content` 透传/剥离、阻塞与 SSE `delta.reasoning_content` 归一。
   - 多模态 `image_url`（`data:image/...;base64,...` 白名单 + 能力校验 `400 INVALID_CAPABILITY` + Base64 预扣防爆修正 + 请求体大小配额）。
   - `reasoning_tokens` 解析、访问日志、Micrometer 指标与不重复计费断言。
4. **非聊天端点统一路由**：
   - `POST /v1/embeddings`、`POST /v1/rerank`（含标准 rerank 与 `DASHSCOPE` rerank 适配）、`POST /v1/images/generations`（OpenAI 兼容同步生图端点直通）。
5. **观测与控制台最小同步**：
   - `ProviderClient` 向上游透传 `X-Trace-Id`；`ConfigSnapshotEndpoint` 与 `gateway-console` 同步新路由类型、能力摘要与 `LlmPlayground` 思考强度调试。
   - 同步 `deploy/llm/application-llm.yml`、`docs/config-reference.md` 与 `docs/architecture.md`。

### 2.2 Phase 2（受停止点 #2 / #3 保护的可选扩展）

- **异构原生协议适配器**：`ANTHROPIC` 原生 `/v1/messages`、`GEMINI` 原生 `generateContent` / `streamGenerateContent`，包括原生消息数组转换、tool_calls 双向映射、SSE 事件状态机重写（`content_block_delta` / `thinking_delta` / `thought` parts）与 `max_tokens > budget_tokens` 约束。Phase 1 在 `ReasoningProtocolTranslator` 与 `SseEventNormalizer` 边界预留方言扩展点，默认不在 Phase 1 实现。
- **厂商专有异步生图任务轮询**：如某生图上游未提供 OpenAI 兼容同步接口而必须走“提交任务 → 轮询 `/tasks/{task_id}`”两阶段异步协议（例如 DashScope 原生 Wanx 异步接口），默认不在 Phase 1 引入，以保持网关热路径的无状态转发边界；确有必要时经停止点 #3 确认后单列扩展。

### 2.3 明确非目标

- 不改 `token-quota-v1.lua` 原子扣减/过期回收协议与 Redis Key 结构（全部 4 类推理端点复用既有原子脚本）。
- 不做提示词模板、RAG、Agent 编排、内容审核、语义缓存、多模型并行竞速或按内容动态路由。
- 不实现个人订阅凭据抓取或账号池轮换；所有 provider 仅使用官方 API Key 或自建推理服务凭据。
- 不做财务级账本、多租户计费页面或独立账单数据库；成本计量沿用整数 microunits 准入与近实时观测语义。
- 不把 provider URL、API Key、方言细节或单价写入动态路由配置（YAML 路由段 / Nacos JSON / 配置中心 / 配置快照）。
- **不承载具体业务项目的私有元数据与业务耦合**：不在 `LlmModel.Capabilities` / `Spec` 中新增业务专属属性（如套餐等级、推荐权重、业务分组、UI 排序、积分倍率）；不在 ArgusGate 仓库存放特定业务项目的生产路由或迁库门禁；不以嵌入式 Starter JAR 形式耦合进业务应用进程。
- 不在未获用户当次明确批准前启动真实收费上游演练、发布生产 Nacos 配置或执行流量切换。

---

## 3. 结构影响说明（遵循 `AGENTS.md` 任务 009+ 强制要求）

### 3.1 状态所有者变更

| 状态所有者 | 变化内容 | 是否符合单一职责 |
| --- | --- | --- |
| `GatewayConfigStore` | **零改动**。不新增任何外部客户端、指标、路由分发或 LLM 派生状态 | 是，完全保持编译、发布与原子快照边界 |
| `CircuitBreakerRegistry` | 仅新增 1 个只读查询方法 `public CircuitState stateOf(String routeId)`（无副作用、不创建墓碑、未配置返回 `CircuitState.DISABLED`），供 `LlmCatalogResponder` 派生 `/v1/models` 中的 `status` | 是，熔断状态所有权仍在 `CircuitBreakerRegistry`，未新增锁协议或监听器 |
| `LlmMetricsRecorder` | 沿用既有 `store.onPublish` 订阅，仅扩展 `Series.completed(Result)` 增记 `kind="reasoning"`（仅当 `r.reasoning() != null && r.reasoning() > 0`）与 `endpoint` 维度（低基数固定 4 枚举值：`chat`/`embedding`/`rerank`/`image_gen`）；`MicrometerGatewayMetrics` 门面零改动 | 是，不反向控制状态所有者，不新增 observer 协议 |
| `ApiKeyAuthenticator` | `Result` 增补只读字段 `Set<String> allowedRoutes`（认证失败时为 `Set.of()`），`ApiKeyFilter` 写入 `RequestContext` | 是，认证器本就是 `ApiKey` 条目的唯一所有者，避免 `LlmCatalogResponder` 重复遍历或接触 `keyHash` |
| `ProviderClient` | 复用既有唯一 JDK `HttpClient` 连接池与 `active` 集合；`send(...)` 增加参数 `String traceId` 与 `int maxResponseBytes`（重载保留旧签名或统一使用轻量 `ProviderRequest` 值对象） | 是，仍只负责固定上游 HTTP 传输、超时与流背压，不了解业务方言或模型能力 |

### 3.2 锁、监听器、生命周期与外部客户端审查

- **新增锁**：无。`LlmExecutionSupport` 延续原 `LlmExecutor.Call` 的单请求实例级 `synchronized (this)` 终态仲裁语义；`LlmCatalogResponder` 完全无锁，只读不可变 `GatewayConfigSnapshot`。
- **新增监听器 / Observer**：无。不引入任何事件总线或新订阅接口。
- **新增生命周期 / 线程池**：无。复用 `LlmConfiguration` 既有 `llmTimers`（`ScheduledThreadPoolExecutor`）与 `ProviderClient`（`destroyMethod = "close"`）。
- **新增外部客户端**：无。所有 4 类推理端点均通过既有 `ProviderClient` 发送 HTTP 请求。

### 3.3 防上帝类拆分方案（核心结构决策）

若将 `GET /v1/models`、方言翻译、多模态校验、SSE 归一以及 embeddings/rerank/images 全部塞进 `LlmExecutor` 和 `ChatCompletions`，必然触发 `AGENTS.md` 的复杂度停止线（单一类承担多类变化原因、测试必须搭建无关子系统）。本次按能力明确拆分为小而深的单职责类（均位于 `com.pppp.argusgate.core.llm` 及其子包）：

| 类 / 接口 | 唯一职责 | 依赖范围 |
| --- | --- | --- |
| `LlmDispatcher` | 极薄终端分发器：根据 `Route.target()` / `pathPattern` 将请求路由至 `LlmCatalogResponder` 或对应的 `LlmOperation` + `LlmExecutionSupport` | `LlmCatalogResponder`、`LlmExecutionSupport`、4 个 `LlmOperation` |
| `LlmCatalogResponder` | 响应 `GET /v1/models`：从 `GatewayConfigSnapshot` 筛选当前 `ApiKey` 授权的 `UpstreamTarget.Llm` 路由模型，结合 `CircuitBreakerRegistry.stateOf` 序列化标准目录 JSON | `CircuitBreakerRegistry`（单测零外部依赖） |
| `LlmExecutionSupport` | 封装跨 4 类推理端点的**通用运行状态机**（总时长预算、Redis `TokenQuota` 预扣/结算/释放、熔断准入与记录、primary→fallback 首字节前切换、取消与账务收敛），通过窄接口 `LlmOperation` 回调具体协议 | `ProviderRegistry`、`ProviderClient`、`TokenQuota`、`CircuitBreakerRegistry`、`LlmMetrics` |
| `LlmOperation`（包内窄接口） | 定义单端点协议契约：`parse(GatewayRequest, UpstreamTarget.Llm)`、`endpointKind()`、`prepareDeploymentBody(req, deployment, provider)`、`decodeSuccess(reply, req, provider)`、`decodeErrorUsage(body)`、`sseNormalizer(provider)` | 纯协议值对象，不依赖 Redis/熔断/Netty |
| `ChatCompletions`（`implements LlmOperation`） | 聚焦 Chat Completions 请求校验（含多模态 `image_url`、`reasoning_effort`、Base64 精准预扣）、阻塞响应解码与 `usage` 提取 | `ReasoningProtocolTranslator`、`SseEventNormalizer` |
| `ReasoningProtocolTranslator` | 纯函数方言翻译表：将统一 `reasoning_effort`、多轮 `messages[].reasoning_content` 与阻塞响应 `message.reasoning` 按 `ProviderDialect` + `LlmModel.Capabilities` + `ThinkingBudgets` 做双向无状态转换 | `LlmModel`、`ProviderRegistry`（纯单测，无需 HTTP/Spring） |
| `SseEventNormalizer` | 纯函数 SSE 增量归一化器：对已返回 `delta.reasoning_content` 的方言提供**零开销直通（`IDENTITY`）**；对输出 `delta.reasoning` 的方言（如 OpenRouter）仅改写单帧 JSON data 并保留原 SSE framing 与 `[DONE]` | 仅 Jackson（纯单测） |
| `EmbeddingsOperation` | `POST /v1/embeddings` 请求校验、预扣估算、响应解码与 `model` 回写 | 纯协议编解码 |
| `RerankOperation` | `POST /v1/rerank` 请求校验（含 `top_n` 安全截断）、标准/DashScope 请求响应翻译与结果排序校验 | 纯协议编解码 |
| `ImageGenerationsOperation` | `POST /v1/images/generations` 请求校验（`n`/`size`/`quality` 能力校验）、OpenAI 兼容同步生图编解码与图片张数结算 | 纯协议编解码 |

> 原 `LlmExecutor` 可保留为委托至 `LlmDispatcher` 的轻量外立面（或直接重构为 `LlmDispatcher` + `LlmExecutionSupport` 并在 `LlmConfiguration` 装配），确保既不保留死代码也不破坏既有单测可读性。

### 3.4 保持不变的外部契约

1. **`schemaVersion: 1` 与既有 `013` 配置 100% 兼容**：未填写 `display-name`、`model-type`、`capabilities`、`spec` 的旧 LLM 路由可直接解析为 `modelType = CHAT`、默认最小能力，且 `GatewayConfigJsonCodec.write(...)` **省略全部默认可选字段**，确保旧配置的规范化 JSON 与 SHA-256 摘要字节级不变。
2. **既有 HTTP / Service / Dubbo / Gray / RateLimit / HTTP SSE 转发**：完全不受影响；`RouteRequestSizeHandler` 与 `RequestBodyBudget` 机制原样复用。
3. **既有错误码响应体结构**：保持 `{"error":{"code":"...","message":"...","traceId":"..."}}`；仅新增 `INVALID_CAPABILITY(400)`。
4. **`token-quota-v1.lua` 与 Redis Key 前缀**：零改动。

---

## 4. 领域模型与配置契约设计（`gateway-model` / `gateway-core` / `gateway-center`）

### 4.1 路由目标与路径规则（`UpstreamTarget` & `Route`）

YAML 路由目标键由三选一扩展为**四选一**（对应 `UpstreamTarget` 密封接口五选一，同一路由只能声明其中一种）：
1. `upstream-uri`（`UpstreamTarget.Static` / `UpstreamTarget.Service`）
2. `dubbo`（`UpstreamTarget.Dubbo`）
3. `llm`（`UpstreamTarget.Llm`）
4. **`llm-catalog: true`（新增 `UpstreamTarget.LlmCatalog`）**

`Route.java` 对 LLM 相关路由的校验矩阵如下：

| 目标类型 | 允许的 `path-pattern` | 允许的 `methods` | `auth-policy` | `strip-prefix` | `gray` | `max-request-size-bytes` | 路由内 `LlmModel.modelType` 约束 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `UpstreamTarget.Llm` | `/v1/chat/completions` | `[POST]` | 必须 `API_KEY` | 必须 `0` | 禁止 | **允许正整数**（支持多模态 Base64 图片） | 全部模型必须为 `CHAT` |
| `UpstreamTarget.Llm` | `/v1/embeddings` | `[POST]` | 必须 `API_KEY` | 必须 `0` | 禁止 | **允许正整数**（支持批量文本向量化） | 全部模型必须为 `EMBEDDING` |
| `UpstreamTarget.Llm` | `/v1/rerank` | `[POST]` | 必须 `API_KEY` | 必须 `0` | 禁止 | **允许正整数**（支持长文档候选集） | 全部模型必须为 `RERANK` |
| `UpstreamTarget.Llm` | `/v1/images/generations` | `[POST]` | 必须 `API_KEY` | 必须 `0` | 禁止 | 禁止（仅文本 prompt，使用默认限制） | 全部模型必须为 `IMAGE_GEN` |
| `UpstreamTarget.LlmCatalog` | `/v1/models` | `[GET]` | 必须 `API_KEY` | 必须 `0` | 禁止 | 禁止 | 无（跨路由动态聚合） |

补充规则：
- `RouteRequestSizeHandler` 无需改逻辑即可对配置了 `max-request-size-bytes` 的 LLM 路由生效（此前仅被 `Route` 构造器禁止）。
- `RequestContext.llmRoute()` 调整为：
  ```java
  public boolean llmRoute() {
      return routeMatch != null && (routeMatch.route().target() instanceof UpstreamTarget.Llm
              || routeMatch.route().target() instanceof UpstreamTarget.LlmCatalog);
  }
  ```
  从而 `ApiKeyFilter` 自动对 `/v1/models` 与全部 4 个推理端点统一支持 `Authorization: Bearer <key>` 和 `X-API-Key: <key>`。

### 4.2 `LlmModel` 扩展（`gateway-model`）

在 `com.pppp.argusgate.model.route.LlmModel` 中扩展不可变嵌套 Record，全部新增字段可选并带安全默认值（提供兼容旧 5 参构造器以减少既有测试改动）：

```java
public record LlmModel(
        String name,
        String displayName,        // 可选，null/blank 时回退 name；长度 <= 128，禁止控制字符
        ModelType modelType,       // 可选，默认 CHAT
        Deployment primary,
        Deployment fallback,
        Quota quota,
        Failover failover,
        Capabilities capabilities, // 可选，null 时按 modelType 生成默认 Capabilities
        Spec spec                  // 可选，null 时为 Spec.EMPTY
)
```

为了守住独立网关的领域边界，明确区分 **运行时强校验字段** 与 **目录声明式技术能力字段**：
- **运行时强校验字段**（直接参与请求入口拦截、方言翻译或参数校验）：`modelType`、`capabilities.inputModalities`、`capabilities.thinking.{mode, supportedEfforts, defaultEffort}`、`spec.{dimension, maxDocuments, sizes, qualities, maxImages}`。
- **目录声明式技术能力字段**（行业通用的模型技术画像，供 `GET /v1/models` 与控制台展示，本阶段网关不在热路径对其做请求体拦截）：`displayName`、`capabilities.{outputModalities, contextWindow, maxOutputTokens, toolCalling, structuredOutput, webSearch, thinking.compatibleWithTools}`。

各子模型精确规范：

1. **`ModelType` 枚举**（YAML / JSON 配置及 `/v1/models` 统一使用小写字符串）：
   - `CHAT` ↔ `"chat"`
   - `EMBEDDING` ↔ `"embedding"`
   - `RERANK` ↔ `"rerank"`
   - `IMAGE_GEN` ↔ `"image_gen"`
   - 配置中省略时默认 `CHAT`；`LlmRouteJsonCodec.write` 在缺省全部新增字段时省略它们，保证既有 `013` 配置规范化输出字节级不变。
2. **`Quota` 兼容性调整**：
   - `Quota(Dimension dimension, Window window, long tokenLimit, Integer maxOutputTokens)`：
   - 当 `modelType == CHAT` 时，`maxOutputTokens` 必填且 `> 0`（完全保持 `013` 校验）。
   - 当 `modelType != CHAT` 时，`maxOutputTokens` 允许省略（`null`）；若填写了则仍须 `> 0`。
   - 对 `IMAGE_GEN` 模型，`tokenLimit` 的计量单位明确为**每日生图张数上限**（如 `200` 表示每日最多 200 张），复用 `RedisTokenQuota` 零改动。
3. **`Capabilities` 与 `Thinking` Record**：
   ```java
   public record Capabilities(
           List<String> inputModalities,     // 仅允许 "text", "image"；默认 ["text"]
           List<String> outputModalities,    // 仅允许 "text", "image"；CHAT/EMB/RERANK 默认 ["text"]，IMAGE_GEN 默认 ["image"]
           Integer contextWindow,            // 可选，>= 0，默认 0
           Integer maxOutputTokens,          // 可选，>= 0；CHAT 若未填可由 /v1/models 回退 quota.maxOutputTokens
           boolean toolCalling,              // 默认 false
           List<String> structuredOutput,    // 仅允许 "json_object", "json_schema"；默认 []
           boolean webSearch,                // 默认 false
           Thinking thinking                 // 默认 Thinking.NONE
   )
   ```
   `Thinking` 强校验不变量（**配置加载与配置中心草稿校验双端拦截，拒绝脏配置**）：
   - `mode`：`NONE` | `OPTIONAL` | `ALWAYS_ON`（默认 `NONE`）。
   - `supportedEfforts`：元素仅允许 `"low"` | `"medium"` | `"high"`，不允许重复。
   - `defaultEffort`：仅允许 `"none"` | `"low"` | `"medium"` | `"high"`（默认 `"none"`，与请求侧 `reasoning_effort` 取值集合完全统一）。
   - `compatibleWithTools`：boolean（默认 `true`）。
   - 联动规则：
     - `mode == NONE` ⇒ `supportedEfforts.isEmpty()` 且 `"none".equals(defaultEffort)`；
     - `mode == ALWAYS_ON` ⇒ `!supportedEfforts.isEmpty()` 且 `supportedEfforts.contains(defaultEffort)`（禁止 `"none"`）；
     - `mode == OPTIONAL` ⇒ `!supportedEfforts.isEmpty()` 且 `("none".equals(defaultEffort) || supportedEfforts.contains(defaultEffort))`。
4. **`Spec` Record（强类型、有界，拒绝任意未知键值）**：
   ```java
   public record Spec(
           Integer dimension,        // 仅 EMBEDDING 允许，> 0 且 <= 65536
           Integer maxDocuments,     // 仅 RERANK 允许，> 0 且 <= 1024（运行时缺省 256）
           List<String> sizes,       // 仅 IMAGE_GEN 允许，如 ["1024x1024", "1024x1536"]，每项匹配 \d{2,5}x\d{2,5}
           List<String> qualities,   // 仅 IMAGE_GEN 允许，如 ["low", "medium", "high", "standard", "hd", "auto"]
           Integer maxImages         // 仅 IMAGE_GEN 允许，1..10（运行时缺省 4）
   )
   ```
   - 跨类型防错：在 `LlmModel` 构造期校验 `spec` 字段必须匹配 `modelType`（例如给 `CHAT` 模型配 `spec.dimension` 直接报 `InvalidField("spec.dimension")`）。
5. **配置序列化与 YAML Schema 同步**：
   - `LlmRouteJsonCodec`（`gateway-model`）：使用 kebab-case 键名与既有配置风格一致（`display-name`、`model-type`、`capabilities.{input-modalities, output-modalities, context-window, max-output-tokens, tool-calling, structured-output, web-search, thinking.{mode, supported-efforts, default-effort, compatible-with-tools}}`、`spec.{dimension, max-documents, sizes, qualities, max-images}`）。严格拒绝未知字段与重复字段；规范化写出时列表按约定确定性输出，默认空对象省略。
   - `GatewayConfigJsonCodec`（`gateway-model`）：解析与写出 `"llm-catalog": true`（仅允许 `VALUE_TRUE`，传 `false` 或同时配置 `llm`/`upstream-uri`/`dubbo` 严格拒绝）。
   - `GatewayConfigValidator`（`gateway-model`）：
     - `UpstreamTarget.LlmCatalog` 要求 `capabilities.llm()` 为 `true`。
     - 同一 `ApiKey.allowedRoutes()` 覆盖的多条 `UpstreamTarget.Llm` 路由中，**不得存在同名逻辑模型（`model.name`）跨路由重复**，防止 `/v1/models` 目录出现二义性条目（报清晰路径错误）。
   - `LlmRouteProperties`、`GatewayProperties` 与 `RouteYamlSchema`（`gateway-core`）：
     - `RouteYamlSchema.ROUTE_FIELDS` 增加 `"llm-catalog"`；
     - 扩展 `RouteYamlSchema.LLM_PROPERTY` 覆盖新增 `display-name`、`model-type`、`capabilities.*`、`spec.*` 合法路径（使用结构化段匹配或分段正则并配完整单测，拒绝任何拼写错误或越界字段）。
   - `gateway-center`：确认 `ConfigurationValidationService` 与 `CenterJson` 直接复用 `gateway-model` 的 `GatewayConfigJsonCodec` + `GatewayConfigValidator`，不复制第二套规则，补充针对新字段的中心端草稿创建/发布/回滚测试。

### 4.3 `ProviderRegistry` 启动配置扩展（`gateway-core`）

扩展 `com.pppp.argusgate.core.llm.ProviderRegistry.Provider`（全部新字段可选，保持既有 `application-llm.yml` 零改动启动）：

| 新增属性（YAML kebab-case） | 类型 | 默认值 | 校验与语义 |
| --- | --- | --- | --- |
| `dialect` | `ProviderDialect` 枚举 | `OPENAI` | Phase 1：`OPENAI`、`DEEPSEEK`、`DASHSCOPE`、`OPENROUTER`、`OLLAMA`、`VLLM`（Phase 2 预留 `ANTHROPIC`、`GEMINI`） |
| `thinking-budgets` | `ThinkingBudgets(low, medium, high)` | `{low: 1024, medium: 4096, high: 16384}` | 须满足 `0 < low <= medium <= high <= 1_000_000`；用于 `DASHSCOPE` `thinking_budget` 等按 token 预算控制的方言 |
| `endpoint-paths` | `EndpointPaths(chat, embeddings, rerank, images)` | 见下方表 | 可选相对路径（必须以 `/` 开头、无 query/fragment/控制字符）；覆盖非标上游路径（如 DashScope rerank） |
| `image-price-microunits-per-image` | `Long` | `0L` | 非负整数，每张生成图片的成本（microunits） |
| `rerank-price-microunits-per-call` | `Long` | `0L` | 非负整数，每次重排调用的固定成本（microunits）；为 `0` 时按 `input-price-microunits-per-million` × `usage.total_tokens` 计算 |
| `max-response-bytes` | `Integer` | `4_194_304` (4 MiB) | `65_536` ～ `33_554_432` (32 MiB)；仅作用于非流式响应体上限，供含 `b64_json` 的生图响应使用 |
| `supports-reasoning-history` | `Boolean` | 按方言默认 | 可选覆盖项，控制是否向上游透传多轮 `messages[].reasoning_content`（默认 `DEEPSEEK`/`DASHSCOPE`/`OPENROUTER`/`OLLAMA`/`VLLM` 为 `true`，普通 `OPENAI` 兼容服务为 `false` 或按配置开启） |

**`Provider.endpoint(LlmEndpointKind)` 路径拼接规范（杜绝 `/v1/v1/...`）**：
- 默认相对路径：
  - `CHAT` → `/v1/chat/completions`
  - `EMBEDDING` → `/v1/embeddings`
  - `RERANK` → `/v1/rerank`（`DASHSCOPE` 方言默认可配 `/api/v1/services/rerank/text-rerank/text-rerank`）
  - `IMAGE_GEN` → `/v1/images/generations`（可通过 `endpoint-paths.images` 按需覆盖）
- 拼接规则：去除 `baseUrl` 末尾 `/`；若 `baseUrl` 已以 `/v1` 结尾且 `relativePath` 以 `/v1/` 开头，则去重 `/v1`，绝不拼出 `/v1/v1/...`。
- `Provider.toString()` 仍严格返回 `"Provider[redacted]"`，绝不泄露 `apiKey`。

### 4.4 通用参考配置示例（`deploy/llm/application-llm.yml`）

> 本示例仅作为独立网关的通用模板（展示多端点配置与多应用权限隔离）。外部业务系统接入时，应在各自仓库或独立部署配置中挂载自己的路由、模型与 API Key，不修改网关源码或内置示例。

```yaml
argusgate:
  redis:
    enabled: true
    host: ${LLM_REDIS_HOST}
    password: ${LLM_REDIS_PASSWORD}
  llm:
    enabled: true
    providers:
      openai-primary:
        dialect: OPENAI
        base-url: ${LLM_OPENAI_BASE_URL}
        api-key: ${LLM_OPENAI_API_KEY}
        connect-timeout: 5s
        first-byte-timeout: 30s
        idle-timeout: 60s
        max-duration: 10m
        input-price-microunits-per-million: 150000
        output-price-microunits-per-million: 600000
        image-price-microunits-per-image: 40000
        max-response-bytes: 16777216
      dashscope-primary:
        dialect: DASHSCOPE
        base-url: ${LLM_DASHSCOPE_BASE_URL}
        api-key: ${LLM_DASHSCOPE_API_KEY}
        connect-timeout: 5s
        first-byte-timeout: 30s
        idle-timeout: 60s
        max-duration: 10m
        thinking-budgets:
          low: 1024
          medium: 4096
          high: 16384
        input-price-microunits-per-million: 100000
        output-price-microunits-per-million: 400000
        rerank-price-microunits-per-call: 1000
  routes:
    - route-id: llm-models
      path-pattern: /v1/models
      methods: [GET]
      auth-policy: API_KEY
      llm-catalog: true

    - route-id: llm-chat
      path-pattern: /v1/chat/completions
      methods: [POST]
      auth-policy: API_KEY
      max-request-size-bytes: 23068672 # 22 MiB，支持多模态图片 Base64
      llm:
        models:
          - name: gpt-5.4-mini
            display-name: GPT-5.4 Mini
            model-type: chat
            primary: {provider: openai-primary, model: gpt-5.4-mini}
            quota:
              dimension: OWNER
              window: DAILY
              token-limit: 10000000
              max-output-tokens: 16384
            capabilities:
              input-modalities: [text, image]
              output-modalities: [text]
              context-window: 272000
              max-output-tokens: 16384
              tool-calling: true
              structured-output: [json_object, json_schema]
              web-search: false
              thinking:
                mode: OPTIONAL
                supported-efforts: [low, medium, high]
                default-effort: none
                compatible-with-tools: true

    - route-id: llm-embeddings
      path-pattern: /v1/embeddings
      methods: [POST]
      auth-policy: API_KEY
      llm:
        models:
          - name: text-embedding-3-small
            display-name: Text Embedding 3 Small
            model-type: embedding
            primary: {provider: openai-primary, model: text-embedding-3-small}
            quota:
              dimension: OWNER
              window: DAILY
              token-limit: 50000000
            capabilities:
              input-modalities: [text]
              output-modalities: [text]
              context-window: 8191
            spec:
              dimension: 1536

    - route-id: llm-rerank
      path-pattern: /v1/rerank
      methods: [POST]
      auth-policy: API_KEY
      llm:
        models:
          - name: gte-rerank-v2
            display-name: GTE Rerank v2
            model-type: rerank
            primary: {provider: dashscope-primary, model: gte-rerank-v2}
            quota:
              dimension: OWNER
              window: DAILY
              token-limit: 5000000
            spec:
              max-documents: 256

    - route-id: llm-images
      path-pattern: /v1/images/generations
      methods: [POST]
      auth-policy: API_KEY
      llm:
        models:
          - name: gpt-image-1
            display-name: GPT Image 1
            model-type: image_gen
            primary: {provider: openai-primary, model: gpt-image-1}
            quota:
              dimension: OWNER
              window: DAILY
              token-limit: 200
            capabilities:
              input-modalities: [text]
              output-modalities: [image]
            spec:
              sizes: ["1024x1024", "1024x1536", "1536x1024"]
              qualities: ["low", "medium", "high"]
              max-images: 4

  api-keys:
    - key-id: llm-app-default
      owner: default-app
      key-hash: ${LLM_CLIENT_KEY_SHA256}
      status: ACTIVE
      allowed-routes: [llm-models, llm-chat, llm-embeddings, llm-rerank, llm-images]
    - key-id: llm-app-chat-only
      owner: chat-app
      key-hash: ${LLM_CHAT_CLIENT_KEY_SHA256}
      status: ACTIVE
      allowed-routes: [llm-models, llm-chat]
```

---

## 5. `GET /v1/models` 授权逻辑模型目录契约

本端点由 ArgusGate 定义为 **OpenAI 兼容模型列表（L1）+ 能力目录扩展（L2）** 的标准输出契约：

### 5.1 请求与鉴权规则

- 方法与路径：`GET /v1/models`（若带非空 query 参数返回 `400 BAD_REQUEST`）。
- 鉴权：经 `ApiKeyFilter`，支持 `Authorization: Bearer <key>` 或 `X-API-Key: <key>`；无权访问 `llm-models` 路由返回 `403 FORBIDDEN`，无效/过期/禁用 Key 返回 `401 UNAUTHORIZED`。
- 限流：可按需挂接 `RateLimitPolicy`，与普通路由一致。
- 追踪：沿用 `X-Trace-Id` 响应头与访问日志，不消耗 Redis Token 配额。

### 5.2 聚合、脱敏与健康态规则

1. 从当前请求绑定的不可变 `context.snapshot().routes().routes()` 中筛选：
   - `route.target() instanceof UpstreamTarget.Llm llm`
   - 且 `context.allowedRoutes().contains(route.routeId())`
2. 按路由顺序与 `model.name()` 稳定排序输出（保证响应确定性）。
3. **绝对脱敏**：绝不输出 `primary.model`（真实上游物理模型名）、`fallback`、provider `baseUrl`、`apiKey`、单价或配额内部配置；`owned_by` 仅输出安全的 provider ID（`model.primary().provider()`）。
4. `status` 派生自 `CircuitBreakerRegistry.stateOf(route.routeId())`：
   - `CLOSED` 或 `DISABLED` → `"healthy"`
   - `OPEN` 或 `HALF_OPEN` → `"degraded"`
   - **严禁在 `/v1/models` 请求链路中发起任何上游网络探测**，响应延迟恒定在内存级（< 5 ms）。

### 5.3 精确 JSON 响应契约（snake_case）

```json
{
  "object": "list",
  "data": [
    {
      "id": "gpt-5.4-mini",
      "object": "model",
      "owned_by": "openai-primary",
      "display_name": "GPT-5.4 Mini",
      "model_type": "chat",
      "status": "healthy",
      "capabilities": {
        "input_modalities": ["text", "image"],
        "output_modalities": ["text"],
        "context_window": 272000,
        "max_output_tokens": 16384,
        "tool_calling": true,
        "structured_output": ["json_object", "json_schema"],
        "web_search": false,
        "thinking": {
          "mode": "OPTIONAL",
          "supported_efforts": ["low", "medium", "high"],
          "default_effort": "none",
          "compatible_with_tools": true
        }
      },
      "spec": {}
    },
    {
      "id": "text-embedding-3-small",
      "object": "model",
      "owned_by": "openai-primary",
      "display_name": "Text Embedding 3 Small",
      "model_type": "embedding",
      "status": "healthy",
      "capabilities": {
        "input_modalities": ["text"],
        "output_modalities": ["text"],
        "context_window": 8191,
        "max_output_tokens": 0,
        "tool_calling": false,
        "structured_output": [],
        "web_search": false,
        "thinking": {
          "mode": "NONE",
          "supported_efforts": [],
          "default_effort": "none",
          "compatible_with_tools": true
        }
      },
      "spec": {
        "dimension": 1536
      }
    }
  ]
}
```

契约分层说明：
- **L1 标准 OpenAI 字段**：`object`（`"list"`）、`data[].id`（逻辑模型名）、`data[].object`（`"model"`）、`data[].owned_by`（provider ID）——保证所有标准 OpenAI SDK 开箱即用。
- **L2 ArgusGate 扩展字段**：
  - `display_name`：展示名称（缺省回退 `model.name()`）；
  - `model_type`：`"chat"` | `"embedding"` | `"rerank"` | `"image_gen"`；
  - `status`：`"healthy"` | `"degraded"`；
  - `capabilities.*`：全 snake_case；`thinking.mode` 为大写 `"NONE"` / `"OPTIONAL"` / `"ALWAYS_ON"`，`thinking.default_effort` 为 `"none"` / `"low"` / `"medium"` / `"high"`；
  - `spec`：恒为 JSON 对象，空时为 `{}`；embedding 含 `dimension`，rerank 含 `max_documents`，image_gen 含 `sizes` / `qualities` / `max_images`。

---

## 6. `POST /v1/chat/completions` 协议归一化、多模态与思考计量

### 6.1 `reasoning_effort` 校验与方言翻译（`ReasoningProtocolTranslator`）

#### 请求入口校验与默认值解析

1. 请求体可选字段 `reasoning_effort`：
   - 存在时必须为字符串且属于 `{"none", "low", "medium", "high"}`（严格区分类型，非字符串或未知值返回 `400 BAD_REQUEST`）。
2. 与 `model.capabilities().thinking()` 一致性校验（配置侧 `default_effort` 与请求侧 `reasoning_effort` 统一使用同一取值域 `none` / `low` / `medium` / `high`）：
   - `thinking.mode == NONE`：
     - 请求省略或为 `"none"` → 生效策略为 `NONE`（不向不支持思考的上游注入思考字段）；
     - 请求为 `"low" | "medium" | "high"` → 返回 **`400 INVALID_CAPABILITY`**（不预扣配额、不记熔断失败）。
   - `thinking.mode == ALWAYS_ON`：
     - 请求显式为 `"none"` → 返回 **`400 INVALID_CAPABILITY`**（不可关闭的推理模型拒绝关闭请求）；
     - 请求为 `"low" | "medium" | "high"` 但不在 `supportedEfforts` 内 → 返回 **`400 INVALID_CAPABILITY`**；
     - 请求省略 → 按 `thinking.defaultEffort` 生效。
   - `thinking.mode == OPTIONAL`：
     - 请求为 `"none"` → 生效策略为 `NONE`；
     - 请求为 `"low" | "medium" | "high"` 且在 `supportedEfforts` 内 → 生效对应档位；否则返回 **`400 INVALID_CAPABILITY`**；
     - 请求省略 → 若 `defaultEffort == "none"` 生效 `NONE`，否则生效对应档位。
   - **安全红线**：`ChatCompletions.CONTROL_FIELDS` 继续禁止客户端注入 `provider`/`base_url`/`api_key`/`extra_body`/`headers` 等穿透字段。

#### 方言翻译矩阵（请求改写，基于深拷贝 `ObjectNode`，按实际部署 `deployment` 各自翻译以支持异构主备切换）

> 关键设计：**翻译必须在 `forDeployment(deployment, provider)` 阶段执行，而非在 `parse` 阶段固化**，这样主部署（如 `OPENAI`）失败切换到备部署（如 `DASHSCOPE`）时，同一请求会被各自正确翻译成目标方言。

| `ProviderDialect` | 生效 `NONE`（`reasoning_effort="none"` 或 `default_effort="none"`） | 生效 `low / medium / high` | 多轮 `messages[].reasoning_content` |
| --- | --- | --- | --- |
| `OPENAI` | 若模型 `mode == OPTIONAL` 透传 `"reasoning_effort": "none"`；若 `mode == NONE` 移除 `reasoning_effort` 字段（防止非推理老模型报 400） | 保留 `"reasoning_effort": "<effort>"` | 默认剥离（除非 `provider.supportsReasoningHistory == true`） |
| `DEEPSEEK` | 移除 `reasoning_effort`，写入 `"thinking": {"type": "disabled"}`（`mode == NONE` 时仅移除 `reasoning_effort`） | 移除 `reasoning_effort`，写入 `"thinking": {"type": "enabled"}` | **默认透传**（DeepSeek 工具调用多轮依赖 `assistant.reasoning_content`） |
| `DASHSCOPE` | 移除 `reasoning_effort`，写入 `"enable_thinking": false`（`mode == NONE` 时不写） | 移除 `reasoning_effort`，写入 `"enable_thinking": true` 与 `"thinking_budget": provider.thinkingBudgets().forEffort(effort)` | **默认透传** |
| `OPENROUTER` | 移除 `reasoning_effort`，写入 `"reasoning": {"enabled": false}`（`mode == NONE` 时不写） | 移除 `reasoning_effort`，写入 `"reasoning": {"effort": "<effort>"}` | **默认透传** |
| `OLLAMA` | 移除 `reasoning_effort`，写入 `"think": false`（`mode == NONE` 时不写） | 移除 `reasoning_effort`，写入 `"think": true` | **默认透传** |
| `VLLM` | 移除 `reasoning_effort`，写入 `"chat_template_kwargs": {"enable_thinking": false}`（保留用户已有非冲突键；`mode == NONE` 时不写） | 移除 `reasoning_effort`，写入 `"chat_template_kwargs": {"enable_thinking": true}` | **默认透传** |
| `ANTHROPIC`（Phase 2） | 见停止点 #2：原生 `/v1/messages` 关闭 thinking | 映射 `thinking: {type: "enabled", budget_tokens: ...}` 且保证 `max_tokens > budget_tokens` | 转换为 `thinking` content block |
| `GEMINI`（Phase 2） | 见停止点 #2：原生 `thinking_budget = 0` | 映射 `thinking_budget` / `thinking_level` | 转换为 thought part |

补充：`ChatCompletions.parse` 中当前 `if (limit == null) { root.put("max_completion_tokens", output); }` 在 Phase 1 保持对 `OPENAI` 注入 `max_completion_tokens`（与 `013` 现有测试 100% 兼容）；若某方言不识别 `max_completion_tokens`，可在对应方言翻译器中按需映射为 `max_tokens` 并在测试中固定行为。

### 6.2 阻塞响应与 SSE 流式思考增量归一化（`SseEventNormalizer`）

1. **阻塞响应（`ChatCompletions.answer`）**：
   - 遍历 `choices` 数组：若 `choices[i].message` 不含非空 `reasoning_content` 但含文本字段 `reasoning`（如 OpenRouter），则将其写入 `choices[i].message.reasoning_content` 并移除冗余的 `reasoning`。
   - 保留 `content`、`tool_calls`、`finish_reason` 与完整 `usage`（含 `completion_tokens_details`）。
2. **流式 SSE（`ProviderExchange` + `SseEventNormalizer`）**：
   - **零开销快路径（`SseEventNormalizer.IDENTITY`）**：对已原生输出 `choices[].delta.reasoning_content` 的方言（`OPENAI`、`DEEPSEEK`、`DASHSCOPE`、`VLLM`、`OLLAMA`），**完全不反序列化/重编码 SSE 载荷**，沿用 `013` 原字节逐帧转发，保持零额外 GC 与延迟。
   - **归一化路径（如 `OPENROUTER` 输出 `choices[].delta.reasoning`）**：
     - 当单帧 SSE `payload` 为 JSON 且包含 `"reasoning"`（通过廉价子串/字段预检跳过普通正文帧）时，将 `choices[i].delta.reasoning` 规范写为 `choices[i].delta.reasoning_content`，按标准 `data: <json>\n\n` 重新编码输出。
     - 完整保留注释心跳（`: keep-alive\n\n`）、`[DONE]` 帧、单帧 `SseEventDecoder.MAX_EVENT_BYTES`（256 KiB）上限、单批 `MAX_STREAM_BATCH_BYTES` 背压上限、空闲超时与客户端断开取消语义。

### 6.3 多模态图片输入、能力校验与 Base64 预扣防爆

1. **新增错误码（`GatewayErrorCode.java`）**：
   ```java
   INVALID_CAPABILITY(400, "invalid capability"),
   ```
   - 触发场景：向不支持 `image` 输入的模型发送 `image_url`；向不支持/不可关闭思考的模型发送不合法 `reasoning_effort`；向 `embedding` 模型传入超 `spec.dimension` 的 `dimensions`；向 `image_gen` 模型发送不在 `spec.sizes`/`spec.qualities` 允许集合中的参数。
   - 熔断语义：与 `BAD_REQUEST` 同属客户端参数/能力误用，**不记为上游故障，不触发主备切换、不打开熔断器**。
2. **`ChatCompletions.parse` 多模态校验规则**：
   - 当 `message.content` 为数组时，允许两类 part：
     - `{"type": "text", "text": "..."}`（既有规则）；
     - `{"type": "image_url", "image_url": {"url": "...", "detail": "auto"|"low"|"high"}}`（`detail` 可选）：
       - **先校验能力**：若 `!model.capabilities().supportsImageInput()`，立即抛 `GatewayException(GatewayErrorCode.INVALID_CAPABILITY)`；
       - **角色约束**：仅允许 `role == "user"` 携带 `image_url`（拒绝 `system`/`assistant`/`tool` 注入图片）；
       - **URL 校验**：
         - Phase 1 严格限定仅放行 `data:image/(png|jpeg|jpg|webp|gif|bmp);base64,<payload>`，校验 `<payload>` 非空且字符集/长度合法（无空白控制字符，单张解码大小不超过 20 MiB）；
         - 严禁 `file://`、`javascript:`、`data:text/html`、`http://`（非 HTTPS）与未授权公网/内网 URL（杜绝网关 SSRF；若后续需要公网 `https://` 图片域名白名单，见停止点 #3）；
       - **数量上限**：单请求所有消息累计 `image_url` 数量默认上限 `10`（超限返回 `400 BAD_REQUEST`）。
3. **关键缺陷修复：Base64 图片 Token 预扣防爆**：
   - **现状问题**：`ChatCompletions.java` 使用 `(input.body().length + 3) / 4 + 16 + output`。一张 2 MiB PNG 经 Base64 编码后约 2.7 MiB，会直接预扣 ~700,000 Token，极易误触发 `429 LLM_QUOTA_EXCEEDED` 或挤占其他并发请求配额。
   - **修正算法**：在校验 `messages` 时累计所有 `image_url.url` 字符串的 UTF-8 字节数 `imageUrlBytes` 与图片张数 `imageCount`：
     ```java
     long textBytes = Math.max(0L, input.body().length - imageUrlBytes);
     long imageEstimatedTokens = Math.multiplyExact((long) imageCount, ESTIMATED_TOKENS_PER_IMAGE); // 1024
     long reserved = (textBytes + (BYTES_PER_TOKEN - 1L)) / BYTES_PER_TOKEN
             + STRUCTURE_TOKENS + imageEstimatedTokens + output;
     ```
   - 响应结束后仍以 provider 返回的真实 `usage.prompt_tokens + usage.completion_tokens` 结算，彻底消除 Base64 误杀且保证保守兜底有界。
4. **大请求体准入**：
   - 配合 `Route.maxRequestSizeBytes`（例如 `23068672` = 22 MiB），直接走 `S1-A` 已落地的 `RouteRequestSizeHandler` + `RequestBodyBudget` 进程级在途字节配额，超单请求上限返回 `413 PAYLOAD_TOO_LARGE`，超并发内存预算返回 `503 SERVICE_UNAVAILABLE` 并释放预留。

### 6.4 `reasoning_tokens` 解析、不重复计费不变量与观测扩展

1. **`TokenUsage.java` 扩展**：
   ```java
   record TokenUsage(long prompt, long completion, long reasoning, boolean inconsistent)
   ```
   - 提取路径：优先读取 `usage.completion_tokens_details.reasoning_tokens`；若不存在则回退读取 `usage.output_tokens_details.reasoning_tokens`；均不存在时为 `0L`。
   - 校验：若字段存在但非合法非负整数，或 `reasoning > completion`，置 `inconsistent = true`（非法负值/非整数视为 `0L` 而非丢弃整条 usage）。
   - **不重复计费核心不变量（必须配单测锁死）**：
     - OpenAI / DeepSeek / DashScope / OpenRouter 规范中，`completion_tokens` **已包含** `reasoning_tokens`。
     - 因此 `total()` 恒为 `prompt + completion`，`cost(inputPrice, outputPrice)` 恒为 `price(prompt, inputPrice) + price(completion, outputPrice)`，Redis 配额结算恒为 `total()` —— **绝不可把 `reasoning` 再加一遍**。
2. **日志与 Micrometer 指标**：
   - `LlmMetrics.Result` 新增 `String endpoint`（`"chat"`/`"embedding"`/`"rerank"`/`"image_gen"`）与 `Long reasoning`。
   - `LlmMetrics.Result.logFields(...)` 追加 `llmEndpoint=<endpoint> reasoningTokens=<n|->`（保持原有字段名不变，防止既有日志解析器回归）。
   - `LlmMetricsRecorder`：当 `r.reasoning() != null && r.reasoning() > 0` 时增记 `argusgate.llm.tokens{route, model, deployment, stream, kind="reasoning"}`（`kind="total"` 仍只记 `prompt + completion`，与账单一致）。

---

## 7. 非聊天端点统一路由设计

三个非聊天端点全部复用 `LlmExecutionSupport`（共享超时预算、Redis `TokenQuota`、熔断器、首字节前主备切换、客户端取消、`X-Trace-Id` 透传、访问日志与 Micrometer 指标），各自独立实现窄接口 `LlmOperation`。

### 7.1 `POST /v1/embeddings`（`EmbeddingsOperation`）

遵循标准 OpenAI Embeddings API（兼容 OpenAI SDK / LangChain4j / Spring AI 等标准客户端）：

- **请求校验**：
  - `Content-Type: application/json`，无 query/fragment，封锁 `CONTROL_FIELDS`。
  - `model` 必为当前路由已声明的 `EMBEDDING` 模型。
  - `input` 必填：允许非空 `string`、非空 `string[]`（每项非空文本，项数上限默认 `2048`）、非空 `int[]` 或非空 `int[][]`。
  - `encoding_format` 可选，存在时仅允许 `"float"` 或 `"base64"`。
  - `dimensions` 可选，存在时须为正整数；若模型 `spec.dimension` 已配置且传入 `dimensions > spec.dimension`，返回 `400 INVALID_CAPABILITY`。
- **上游转发**：`POST provider.endpoint(EMBEDDING)`，改写 `model` 为 `deployment.model()`，透传 `X-Trace-Id`。
- **响应解码与计量**：
  - 校验响应含 `data` 数组且无非空 `error`；读取 `usage.prompt_tokens`（回退 `usage.total_tokens`），构造成 `TokenUsage(prompt, 0, 0, inconsistent)`；
  - 将响应顶层 `model` 改写回逻辑模型名；
  - 预扣估算：`(input.body().length + 3) / 4 + 16`；成本：`ceil(prompt * inputPriceMicrounitsPerMillion / 1_000_000)`；
  - 失败切换：遵循 `model.failover` 策略在首字节前切换 `fallback`。

### 7.2 `POST /v1/rerank`（`RerankOperation`）

遵循行业事实标准 Rerank API（兼容 Cohere / Jina / SiliconFlow / vLLM 等客户端与上游）：

- **统一请求契约**：
  ```json
  {
    "model": "gte-rerank-v2",
    "query": "查询文本",
    "documents": ["文档1", "文档2"],
    "top_n": 5
  }
  ```
  - 校验：`model` 为当前路由 `RERANK` 模型；`query` 非空字符串；`documents` 为非空字符串数组且 `documents.size() <= effectiveMaxDocuments`（取 `spec.maxDocuments`，默认 `256`）。
  - **`top_n` 通用兼容规则**：`top_n` 可选；存在时须为正整数（`>= 1`，传 `<= 0` 或非整数返回 `400 BAD_REQUEST`）。当 `top_n > documents.size()` 时**不拒绝请求**，而是由网关向下截断有效值为 `Math.min(top_n, documents.size())` 后发往上游（同时兼容提前截断与直接传期望上限的各类客户端）。
  - 封锁 `CONTROL_FIELDS`。
- **统一响应契约**：
  ```json
  {
    "id": "rerank-...",
    "model": "gte-rerank-v2",
    "results": [
      { "index": 0, "relevance_score": 0.9521 },
      { "index": 2, "relevance_score": 0.8104 }
    ],
    "usage": {
      "total_tokens": 320
    }
  }
  ```
- **上游方言适配**：
  - **标准方言（`OPENAI`/`OPENROUTER`/`VLLM`/`OLLAMA` 等兼容 Jina/Cohere/SiliconFlow/BGE 接口）**：直发 `POST provider.endpoint(RERANK)`（改写 `model` 为 `deployment.model()`，若传入 `top_n` 则写入截断后的有效值）；解码时校验 `results` 数组，每个元素 `0 <= index < documents.size()`，兼容 `relevance_score` 或 `score` 统一输出为 `relevance_score`，按 `relevance_score` 降序。
  - **`DASHSCOPE` 方言**：
    - 请求改写：`{"model": deployment.model(), "input": {"query": query, "documents": documents}, "parameters": {"top_n": effectiveTopN, "return_documents": false}}`；
    - 响应改写：从 `output.results[].{index, relevance_score}` 提取结果列表，从 `usage.total_tokens` 提取 token 数，封装回上述标准响应 JSON。
- **配额与计费**：
  - 预扣：`(input.body().length + 3) / 4 + 16`；
  - 结算：若响应含 `usage.total_tokens`（或 `usage.prompt_tokens`）则按实际 token 结算，否则按预扣保守结算；
  - 成本：若 `provider.rerankPriceMicrounitsPerCall > 0` 按单次固定价计费，否则按 `inputPriceMicrounitsPerMillion` × token 计费。

### 7.3 `POST /v1/images/generations`（`ImageGenerationsOperation`）

遵循标准 OpenAI Images Generations API：

- **统一请求契约**：
  ```json
  {
    "model": "gpt-image-1",
    "prompt": "一只戴眼镜的柴犬在写代码",
    "n": 1,
    "size": "1024x1024",
    "quality": "medium",
    "response_format": "url",
    "user": "caller-opaque-id"
  }
  ```
  - 校验：
    - `model` 为当前路由 `IMAGE_GEN` 模型；
    - `prompt` 非空字符串（长度上限默认 `16384`）；
    - `n` 可选默认 `1`，必须满足 `1 <= n <= effectiveMaxImages`（取 `spec.maxImages`，默认 `4`）；
    - `size` 可选，存在时若 `spec.sizes` 非空则必须包含于 `spec.sizes`，否则返回 `400 INVALID_CAPABILITY`；
    - `quality` 可选，存在时若 `spec.qualities` 非空则必须包含于 `spec.qualities`，否则返回 `400 INVALID_CAPABILITY`；
    - `response_format` 可选，存在时仅允许 `"url"` 或 `"b64_json"`；
    - 封锁 `CONTROL_FIELDS`。
- **统一响应契约**：
  ```json
  {
    "created": 1735689600,
    "data": [
      { "url": "https://...", "revised_prompt": "..." }
    ]
  }
  ```
  （当 `response_format == "b64_json"` 时返回 `data[].b64_json`）。
- **上游方言适配**：
  - **Phase 1（同步 OpenAI 兼容生图上游：`OPENAI` / `OPENROUTER` / 各厂商 OpenAI 兼容生图端点）**：直发 `POST provider.endpoint(IMAGE_GEN)`（改写 `model` 为 `deployment.model()`），校验响应 `data` 为非空数组且无 `error`，原样返回标准 OpenAI Images JSON。
  - **异步任务轮询协议（默认不纳入 Phase 1，见停止点 #3）**：如未来确需直连无同步接口的异步生图服务（如 DashScope 原生 Wanx 异步任务接口），须经停止点 #3 单独确认有界轮询间隔、总时长预算与状态机隔离方案后再扩展，不污染 Phase 1 无状态转发链路。
- **响应体大小与配额计费**：
  - 调用 `ProviderClient.send(...)` 时传入 `provider.maxResponseBytes()`（默认 4 MiB，生图 provider 可配至 16～32 MiB），避免 `b64_json` 被硬编码 4 MiB 截断成 502。
  - **配额**：预扣 `n` 单位；成功后按实际生成张数 `actualImages = data.size()` 结算；失败未生图时释放。
  - **成本**：`Math.multiplyExact(actualImages, provider.imagePriceMicrounitsPerImage())`（整数 microunits，带溢出保护，绝不用浮点数）。

### 7.4 上游 `X-Trace-Id` 透传

- `ProviderClient.send(...)` 在构造上游 `HttpRequest` 时，若 `traceId` 非空则附加请求头 `X-Trace-Id: <traceId>`（已经过 `GatewayRequestProcessor.traceId(...)` 严格校验 `[A-Za-z0-9_-]{1,64}`，支持任意外部调用方按需注入端到端追踪标识，无头注入风险）。

---

## 8. `gateway-console` 最小同步（仅必要视图）

遵循最小改动原则，不重做控制台页面布局，仅同步确保新配置与新能力可观测、可调试：

1. `gateway-console/src/api/types.ts`：
   - `RouteSummary` 的 `targetKind` 联合类型增加 `'LLM_CATALOG'`；
   - `LlmModelSummary` 增加可选字段 `displayName`、`modelType`、`capabilities`、`spec`。
2. `gateway-core` `ConfigSnapshotEndpoint.java`：
   - 识别 `UpstreamTarget.LlmCatalog` 输出 `targetKind: "LLM_CATALOG"`（无敏感字段）。
   - `UpstreamTarget.Llm` 维持输出安全模型摘要（含 `modelType`、`displayName`、`capabilities`、`spec`，绝不含 provider 密钥/地址）。
3. `gateway-console/src/views/routes/index.vue` 与 `views/snapshot/index.vue`：
   - 展示 `LLM_CATALOG` 标签与模型类型/能力摘要徽标（如 `chat` / `image` / `thinking`）。
4. `gateway-console/src/components/playground/LlmPlayground.vue` 与 `utils/sse.ts`：
   - 增加可选的 `reasoning_effort` 下拉选择器（默认不传 / `none` / `low` / `medium` / `high`）；
   - `utils/sse.ts` 识别并分开渲染 `delta.reasoning_content` 思考区与 `delta.content` 正文区，并在摘要区显示 `reasoning_tokens`（若有）。

---

## 9. 停止点（Stop Points）

实施过程中遇到以下任一情况，必须**立即停下来向用户报告并等待确认**，不得自行假设或扩大范围：

1. **停止点 #1（向后兼容红线）**：若任何既有 `013` 测试夹具或未声明 `model-type`/`capabilities`/`spec` 的旧配置无法无改动通过解析，或规范化 JSON / SHA-256 发生变化，立即暂停并定位根因。
2. **停止点 #2（Phase 2 原生异构协议审批）**：Anthropic 原生 `/v1/messages` 与 Gemini 原生 `generateContent` 的协议适配默认归入 Phase 2；完成 Phase 1 后暂停确认是否需要开启 Phase 2，不在 Phase 1 擅自引入异构 SSE 状态机。
3. **停止点 #3（厂商异步生图轮询 & 图片公网 URL 安全策略）**：
   - Phase 1 默认仅支持同步 OpenAI 兼容生图端点；若存在无法走同步兼容层的上游并要求在网关内置异步任务提交+轮询状态机，先暂停确认轮询策略与预算边界；
   - Phase 1 Chat 多模态 `image_url.url` 默认严格限定仅放行 `data:image/*;base64,...`（彻底杜绝网关 SSRF 风险）；若需按白名单放行特定 `https://` 域名，须暂停确认安全策略。
4. **停止点 #4（真实上游 / 生产配置变更）**：任何涉及真实收费模型冒烟、生产 Nacos 发布或真实流量切换的操作，均须当次明确批准。
5. **停止点 #5（复杂度护栏与独立性边界触发）**：若实现中发现 `LlmExecutor`/`ChatCompletions`/`GatewayConfigStore` 出现 `AGENTS.md` 列出的复杂度信号，或出现向网关引入特定业务项目私有字段/命名的倾向，先停止并收敛结构再继续。

---

## 10. 分阶段实施顺序与提交拆分

实施前从基线切出工作分支：`git switch -c feat/r5-a-llm-protocol-and-catalog`。
每次动手前先列出该子阶段拟新增/修改文件清单；按以下 6 个逻辑提交顺序推进（遵循 Conventional Commits 英文类型与范围 + 中文摘要）：

| 顺序 | 建议提交说明 | 核心改动文件（预计） | 阶段自检目标 |
| --- | --- | --- | --- |
| **R5-A1** | `feat(model): 扩展 LLM 模型类型、能力契约与模型目录路由目标` | `gateway-model`: `UpstreamTarget`, `Route`, `LlmModel`, `LlmRouteJsonCodec`, `GatewayConfigJsonCodec`, `GatewayConfigValidator`<br>`gateway-core`: `LlmRouteProperties`, `GatewayProperties`, `RouteYamlSchema`, `GatewayRouteYamlValidator`<br>`gateway-center`: 校验回归测试 | `013` 旧配置解析与 SHA-256 100% 不变；新字段（含 `default-effort: none` 统一语义）与非法组合严格报错；`gateway-model` & `gateway-center` 全测通过 |
| **R5-A2** | `feat(core): 新增 /v1/models 授权逻辑模型目录端点与路由健康状态` | `ApiKeyAuthenticator`, `ApiKeyFilter`, `RequestContext`, `CircuitBreakerRegistry`, `LlmCatalogResponder`, `LlmDispatcher`, `GatewayConfiguration`, `LlmConfiguration`, `ConfigSnapshotEndpoint` | `GET /v1/models` 鉴权、授权交集过滤、熔断 `healthy`/`degraded` 派生、脱敏与 L1+L2 JSON 契约单测+集成测试全绿 |
| **R5-A3** | `feat(core): 实现推理强度方言翻译、统一思考流与 reasoning_tokens 计量` | `ProviderRegistry`, `ReasoningProtocolTranslator`, `SseEventNormalizer`, `TokenUsage`, `ChatCompletions`, `LlmAccounting`, `LlmMetrics`, `LlmMetricsRecorder`, `ProviderClient`, `ProviderExchange`, `LlmExecutor` | 6 大方言 `reasoning_effort` 双向翻译、多轮 `reasoning_content` 透传/剥离、SSE 零拷贝快路径与 `delta.reasoning` 归一、`reasoning_tokens` 不重复计费、上游 `X-Trace-Id` 透传全绿 |
| **R5-A4** | `feat(core): 支持 Chat 多模态图片输入、能力校验与 Base64 预扣修正` | `GatewayErrorCode`, `ChatCompletions`, `LlmExecutor` / `LlmExecutionSupport` | `image_url` data URI 白名单校验、无识图能力 `400 INVALID_CAPABILITY`（不扣配额不熔断）、2 MiB Base64 预扣不误触 429、22 MiB 请求体配额集成测试全绿 |
| **R5-A5** | `feat(core): 新增 /v1/embeddings、/v1/rerank 与 /v1/images/generations 统一路由` | `LlmExecutionSupport`, `LlmOperation`, `EmbeddingsOperation`, `RerankOperation`, `ImageGenerationsOperation`, `LlmDispatcher`, `ProviderClient`, `ProviderExchange` | 3 个非聊天端点成功、主备切换、配额扣减/释放、整数成本计量、`/v1/rerank` `top_n` 截断与 DashScope 适配、`b64_json` > 4 MiB 响应、客户端取消全绿 |
| **R5-A6** | `feat(console): 同步 LLM 模型目录展示、思考强度调试与配置文档` | `gateway-console/src/{api/types.ts,views/routes/index.vue,views/snapshot/index.vue,components/playground/LlmPlayground.vue,utils/sse.ts}`, `deploy/llm/application-llm.yml`, `docs/config-reference.md`, `docs/architecture.md` | Console build/lint/test/e2e 通过，配置参考与架构文档对齐代码且零业务耦合 |

---

## 11. 验收标准与实测矩阵

> 验收以真实假上游（fake provider）端到端行为与断言为准，不接受空实现、占位页或仅 mock 内部方法充数。

### 11.1 功能与契约验收清单

| 编号 | 验收项 | 可观察断言（均在隔离环境用本地 fake provider 验证） |
| --- | --- | --- |
| **AC-1** | `013` 向后兼容与哈希稳定 | 原 `013` YAML 与 Nacos JSON 不作任何修改可正常启动加载；`GatewayConfigJsonCodec.write` 输出与基线字节级一致，SHA-256 不变 |
| **AC-2** | `/v1/models` 授权隔离与健康态 | Key-A 仅授权 `[llm-models, llm-chat]` 时只看到 chat 模型，看不到 embedding/rerank/image；Key-B 授权全部 5 条路由时看到完整目录；无 `llm-models` 权限返回 403；某路由熔断打开后对应模型 `status` 变为 `"degraded"`，关闭后恢复 `"healthy"`；响应不含任何 provider URL/Key/单价；输出严格符合第 5.3 节 L1+L2 契约且 `thinking.default_effort` 统一使用 `"none"` / `"low"` / `"medium"` / `"high"` |
| **AC-3** | 推理强度跨方言翻译与主备异构切换 | 同一 `reasoning_effort: "medium"` 请求分别路由至 `OPENAI`/`DEEPSEEK`/`DASHSCOPE`/`OPENROUTER`/`OLLAMA`/`VLLM` 假上游时，上游收到的请求体精确匹配第 6.1 节矩阵；主部署（`OPENAI`）返回 503 切换到备部署（`DASHSCOPE`）时，备部署收到 `enable_thinking: true` + `thinking_budget: 4096` 而非原字段；不支持思考的模型传 `"high"`、或 `ALWAYS_ON` 模型传 `"none"` 均返回 `400 INVALID_CAPABILITY` 且不扣配额 |
| **AC-4** | 多轮 `reasoning_content` 与思考流归一 | 请求历史 assistant 消息携带 `reasoning_content` 时，`DEEPSEEK`/`DASHSCOPE` 上游完整收到，普通 `OPENAI`（未开 `supports-reasoning-history`）上游收到已剥离该字段的干净消息不报 400；阻塞与 SSE 流式响应中 `OPENROUTER` 的 `reasoning` 均被归一为标准 `reasoning_content`；`OPENAI`/`DEEPSEEK` SSE 快路径逐字节透传心跳与 `[DONE]` 且保持背压与客户端断开即时取消 |
| **AC-5** | `reasoning_tokens` 计量与不重复计费 | 上游返回 `prompt_tokens=100, completion_tokens=500, completion_tokens_details={reasoning_tokens: 350}` 时：响应完整透传 `completion_tokens_details`；访问日志输出 `promptTokens=100 completionTokens=500 totalTokens=600 reasoningTokens=350`；Redis 配额结算为 `600`（**绝非 950**）；成本按 `100*in + 500*out` 计算；Micrometer 指标 `kind="reasoning"` 增加 `350` |
| **AC-6** | 多模态图片闭环与 Base64 防爆 | 携带 2 MiB `data:image/png;base64,...` 请求识图模型：路由配 `max-request-size-bytes: 23068672` 且配额 `token-limit: 10000` 时成功返回 200（证明未因 Base64 字节数误扣 ~524k 触发 429）；向纯文本模型发图返回 `400 INVALID_CAPABILITY`；发 `file:///etc/passwd` 或 `data:text/html;base64,...` 返回 `400 BAD_REQUEST`；超 `max-request-size-bytes` 返回 `413 PAYLOAD_TOO_LARGE` |
| **AC-7** | `/v1/embeddings` 端到端 | `POST /v1/embeddings`（单串与数组输入）正确改写逻辑/物理模型名，返回标准向量响应，透传 `X-Trace-Id`，按 `prompt_tokens` 扣减 Redis 配额与成本，主部署 503 时切换备部署；传入超 `spec.dimension` 的 `dimensions` 返回 `400 INVALID_CAPABILITY` |
| **AC-8** | `/v1/rerank` 端到端（含 DashScope） | `POST /v1/rerank` 接受 `{model, query, documents, top_n}`，标准上游与 `DASHSCOPE` 假上游均返回标准 `{model, results: [{index, relevance_score}], usage}`（降序排列）；`top_n > documents.size()` 自动向下截断至 `documents.size()` 并返回 200；`top_n <= 0`、非整数或超 `max-documents` 返回 `400 BAD_REQUEST` |
| **AC-9** | `/v1/images/generations` 端到端 | `POST /v1/images/generations` 校验 `n`/`size`/`quality`（非法尺寸/质量返回 `400 INVALID_CAPABILITY`），返回标准 `url` 或 >4 MiB 的 `b64_json`（不触发 4 MiB 截断 502），按张数结算配额与整数 microunits 成本，失败释放预扣 |
| **AC-10** | 配置中心发布与回滚演练 | `gateway-center` 接受含新 5 条 LLM 路由的草稿创建、校验、发布与回滚；非法 `thinking` 组合（如 `NONE` + `supported-efforts: [low]`、`ALWAYS_ON` + `default-effort: none` 或未知取值 `"off"`）在草稿阶段即被拒绝；回滚至 `013` 旧版配置恢复正常服务 |

### 11.2 必跑自动化验收命令

全部命令须在本地实跑并记录真实通过/失败/跳过数（目标全部 0 失败、0 错误、0 跳过）：

| 目录 | 命令 | 验收目标 |
| --- | --- | --- |
| `ArgusGate` | `mvn -B -ntp clean verify` | 含 `gateway-model`、`gateway-core`、`gateway-center`、`gateway-sdk`、`demo-provider` 全量单测与集成测试 |
| `ArgusGate` | `lua5.1 gateway-core/src/test/lua/token-quota-contract.lua` | 确认 Redis Lua 原子配额契约无回归 |
| `ArgusGate/gateway-console` | `npm run build && npm run lint && npm test` | 控制台类型检查、构建、Lint 与单测全绿 |
| `ArgusGate/gateway-console` | `npm run test:e2e -- --trace off` | 涉及 Playground / Snapshot / Routes 页面变更时，隔离栈 E2E 全绿 |

### 11.3 独立网关隔离端到端演练（多客户端通用验收）

本任务自动化验收通过后，在本地隔离环境启动 ArgusGate + 本地 fake provider（无需任何真实收费上游），按独立产品视角完成以下端到端验证：
1. **L1 标准 OpenAI 客户端零改造接入**：使用标准 OpenAI HTTP 请求形态（`Authorization: Bearer <key>`），验证 `GET /v1/models`、流式与非流式 `POST /v1/chat/completions`、`POST /v1/embeddings`、`POST /v1/images/generations` 全链路正常响应，不依赖任何自定义头或私有字段。
2. **L2 目录能力与多应用权限隔离**：分别使用全权限 Key 与仅聊天权限 Key 调用 `GET /v1/models`，核对返回模型子集、结构化 `capabilities`/`spec`、`default_effort: "none"` 及熔断降级态 `status: "degraded"`，确认响应与日志均无密钥/物理模型/上游地址泄露。
3. **思考强度与多模态实测**：依次携带 `none` / `low` / `medium` / `high` 调用多方言假上游，确认 SSE 思考区（`reasoning_content`）与正文分离输出、`reasoning_tokens` 计量无重复计费；使用识图与纯文本两类模型验证图片放行与 `400 INVALID_CAPABILITY` 拒绝。
4. **全链路追踪与控制台**：携带自定义合规 `X-Trace-Id` 调用 4 类推理端点，核对响应头、访问日志与假上游收到一致的 `X-Trace-Id`；通过 `gateway-console` 验证路由/快照能力摘要展示与 Playground 思考强度流式调试。

> **跨项目集成边界**：外部业务系统接入 ArgusGate 所需的专属路由清单、业务侧防腐层适配以及业务自身数据迁移/切流门禁，统一由对应业务系统仓库独立维护，并通过 ArgusGate 的发布版本或固定提交号进行跨仓联调验收。
