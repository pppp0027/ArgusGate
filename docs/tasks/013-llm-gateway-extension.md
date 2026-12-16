# 任务 013：LLM 网关扩展

## 1. 背景与目标

任务 001～012 已完成普通 API 网关、Dubbo 泛化、SDK 自动注册、配置中心和灰度路由。当前请求与响应仍以完整 `byte[]` 为中心，`GatewayHttpHandler` 一次写出完整响应，普通 HTTP 上游也聚合完整响应体。这适合普通 API，但不适合 LLM 长响应：流式输出会被聚合延迟，客户端取消不能及时传到模型服务，Token 用量和成本也无法在请求生命周期内可靠结算。

本任务把 ArgusGate 扩展为一个边界明确的 LLM 网关核心链路：

- 对外只提供 OpenAI 兼容的 `POST /v1/chat/completions` 语义；
- 路由配置声明逻辑模型、主备部署、Token 配额和故障切换策略；
- 模型服务地址与凭据只来自启动配置和环境变量，动态配置只引用 provider ID；
- 请求发送前在 Redis 中原子预扣 Token 配额，响应结束后按真实 usage 校正；
- 按部署配置的输入/输出单价计算成本，成本使用整数最小单位，不用浮点数记账；
- 非流式响应完整解析 usage；流式响应逐事件透传 SSE，不聚合完整正文；
- SSE 支持背压、客户端取消、上游取消、空闲超时和总时长上限；
- 主部署在首字节前失败时可切换备用部署；已经向客户端输出内容后不得拼接另一模型响应；
- 日志、指标和配置快照能回答模型、部署、Token、成本、配额拒绝、故障切换和流式取消情况，但不记录提示词、模型输出或凭据。

完成后，ArgusGate 应能讲清一条完整链路：

```text
API Key 鉴权
  → 逻辑模型路由
  → 请求校验与 Token 估算
  → Redis 配额预扣
  → 主部署调用
  → 非流式 usage / SSE 逐事件透传
  → 失败时首字节前切换备用部署
  → 配额校正与成本计量
  → 访问日志和指标
```

## 2. 范围与非目标

### 2.1 本任务范围

- OpenAI 兼容 Chat Completions 请求与响应。
- 一个逻辑模型对应一个主部署和至多一个备用部署。
- provider 静态注册表：provider ID、基础地址、凭据环境变量、超时和价格。
- Token 配额预扣、校正、释放和过期回收。
- 输入 Token、输出 Token、总 Token 与成本计量。
- 非流式与 SSE 流式两种响应。
- 首字节前故障切换；流式开始后只终止当前流。
- YAML、Nacos JSON、配置中心共用同一 LLM 路由契约和校验。
- 本地假模型服务集成测试、Redis Lua 单元/契约测试和部署示例。

### 2.2 明确非目标

- 不实现 Anthropic、Gemini 等异构协议转换；provider 必须提供 OpenAI 兼容接口。
- 不实现 Embeddings、Images、Audio、Responses API、Assistants、Batch 或 Fine-tuning。
- 不做提示词模板、RAG、Agent 编排、内容审核、提示词缓存或语义缓存。
- 不做多候选模型竞速、并行请求多个模型后择优返回。
- 不做按内容、复杂度或用户等级的智能模型选择；逻辑模型由路由配置决定。
- 不实现个人订阅凭据提取、账号池轮换、绕过厂商限额或把个人订阅包装成 API。只允许使用有权使用的官方 API 凭据或自建模型服务凭据。
- 不把 provider API Key 写入 YAML 路由、Nacos 配置、配置中心版本、日志、指标或配置快照。
- 不新增管理前端、账单系统、支付、发票、用户注册或多租户计费后台。
- 不承诺配额是财务级账本。Redis 配额用于网关准入和近实时治理；精确对账仍以 provider 账单和持久化审计系统为准。
- 不在本任务启动真实 Compose、调用真实收费模型、发布 Nacos 配置或注册实例。真实演练需用户当次明确批准。

## 3. 路由与配置契约

### 3.1 LLM 目标

路由目标继续三选一扩展为四选一：现有 `upstream-uri`、Dubbo `dubbo`、新增 LLM `llm`。同一路由只能声明一种目标。

示例：

```yaml
routes:
  - route-id: chat-default
    path-pattern: /v1/chat/completions
    methods: [POST]
    auth-policy: API_KEY
    llm:
      models:
        - name: chat-default
          primary:
            provider: provider-a
            model: model-a
          fallback:
            provider: provider-b
            model: model-b
          quota:
            dimension: OWNER
            window: DAILY
            token-limit: 1000000
            max-output-tokens: 4096
          failover:
            enabled: true
            statuses: [408, 429, 500, 502, 503, 504]
```

字段规则：

- `llm.models` 是非空列表，各项 `name` 在 Route 内唯一。`name` 是对外逻辑模型名，必填，长度 1～128，不含空白和控制字符，大小写敏感。
- `primary.provider`、`primary.model` 必填；provider ID 只允许安全标识字符，模型名按上述版本名规则校验。
- `fallback` 可选；存在时 provider/model 必填，且不能与 primary 的 provider+model 完全相同。
- `quota.dimension` 只允许 `API_KEY_ID`、`OWNER`；LLM 路由必须使用 `auth-policy: API_KEY`。
- `quota.window` 第一版只允许 `DAILY`，按 UTC 自然日划分。不要用本地时区造成多实例窗口不一致。
- `quota.token-limit` 为正整数，设置合理上限并防止 `long` 溢出。
- `quota.max-output-tokens` 为正整数，是单请求输出上限和预扣上限的一部分。
- `failover.enabled` 缺省为 `false`；只有配置 fallback 且 enabled 为 true 时才允许切换。
- `failover.statuses` 只允许明确列出的可重试 HTTP 状态集合，拒绝重复、未知和 2xx/3xx 状态；规范化输出排序去重。
- LLM 路由不得同时配置灰度策略。模型主备切换与服务版本灰度是两种不同语义，第一版不叠加。
- LLM 路由不得使用服务发现目标；provider 地址来自启动注册表，不从 Nacos 实例目录选择。
- `strip-prefix` 对 LLM 路由必须为 0 或省略。网关固定调用 provider 的 `/v1/chat/completions`，客户端不能借路径改写访问 provider 其他接口。
- 未知字段、重复字段、错误类型、缺失必填字段必须严格拒绝，并返回安全字段路径。
- 相同语义配置在字段顺序、空白和缺省值写法不同时，规范化 JSON 与 SHA-256 必须一致。
- 配置中心草稿、发布复核和回滚复用共享校验；中心不能复制第二套 LLM 规则，也不能保存 provider 凭据。

### 3.2 Provider 注册表

启动配置新增 `argusgate.llm`：

```yaml
argusgate:
  llm:
    enabled: true
    providers:
      provider-a:
        base-url: ${LLM_PROVIDER_A_BASE_URL}
        api-key: ${LLM_PROVIDER_A_API_KEY}
        connect-timeout: 5s
        first-byte-timeout: 30s
        idle-timeout: 60s
        max-duration: 10m
        input-price-microunits-per-million: 150000
        output-price-microunits-per-million: 600000
```

规则：

- `enabled=false` 时不创建 LLM 客户端和配额组件；任何 LLM 路由在启动或热更新时被拒绝，旧快照保留。
- provider ID 在启动配置内唯一，路由引用的 provider 必须存在；热更新引用未知 provider 时拒绝整份配置。
- `base-url` 必须是 HTTP/HTTPS origin 或固定基础路径，不含用户信息、查询和片段。生产示例默认 HTTPS；本地假服务测试可使用 HTTP。
- API Key 只能从环境变量或安全配置注入。缺失、空白或仍为占位值时启动失败；异常和 `toString()` 不得回显值。
- 价格为非负整数，单位是“每百万 Token 的微货币单位”。币种由部署文档声明，第一版不做汇率转换。
- 超时必须有界：连接、首字节、流空闲和总时长分别配置，不能用一个无限超时覆盖全部阶段。
- provider 注册表在进程启动时固定；动态路由只能在已注册 provider 间切换。新增 provider 或轮换凭据需要重启或滚动发布，第一版不做凭据热更新。
- 配置快照只显示逻辑模型、provider ID、部署模型名、配额维度和上限，不显示 base URL、API Key、价格明细中的敏感合同信息或请求内容。

### 3.3 能力门禁

- 共享配置能力增加 `llm`。
- 网关与配置中心的能力配置必须一致；中心认为可发布但网关未启用 LLM 的配置不得进入发布流程。
- LLM 配额依赖 Redis。启用 LLM 时 Redis 必须启用；Redis 不可用时按第 6 节的失败策略处理，不能静默跳过配额。
- 现有普通 HTTP、Dubbo、灰度路由行为不得因 LLM 能力开关改变。

## 4. 请求校验与模型改写

### 4.1 入口约束

- 只接受 `POST` 和 `application/json`。
- 请求体沿用网关现有大小上限；超限返回 413，不预扣配额。
- JSON 必须严格解析：拒绝重复字段、尾随内容、非对象根节点和非法 UTF-8。
- `model` 必填且必须等于路由逻辑模型；不允许客户端绕过路由直接指定 provider 模型。
- `messages` 必填且为非空数组。第一版只校验结构边界，不理解或改写消息语义。
- `stream` 缺省为 `false`；存在时必须是布尔值。
- `max_tokens` 与 `max_completion_tokens` 至多出现一个；存在时必须是正整数且不超过路由 `max-output-tokens`。两者都缺失时，网关注入 `max_completion_tokens=quota.max-output-tokens`，避免无界输出和无界预扣。
- 其他 OpenAI 兼容字段原则上原样透传，包括 tools、temperature、response_format 等；但必须拒绝会改变目标、凭据或计费边界的字段注入。至少禁止客户端设置 provider、base URL、API Key 等非标准控制字段。
- LLM 客户端使用 `Authorization: Bearer` 或 `X-API-Key`，重复或并用拒绝，复用 Route 授权，凭据绝不能转发给 provider。provider 请求只使用注册表凭据。
- 客户端请求头只转发安全白名单；不得转发 Cookie、内部身份头、任意 `X-` 控制头或 provider 专用凭据头。
- 查询参数不参与 LLM 调用；存在查询参数时拒绝，避免把控制参数透传到 provider。

### 4.2 请求改写

- 网关把请求 `model` 改写为当前部署的真实模型名。
- 流式请求强制设置 `stream_options.include_usage=true`；若客户端已设置 `stream_options`，保留其他合法字段并覆盖 `include_usage`。这样最终 SSE 事件可提供 usage。
- 非流式请求不注入 `stream_options`。
- 改写后重新序列化 JSON；字段顺序不要求与客户端一致，但未知合法字段和数值精度不得丢失。实施时应使用树模型或等价无损方式，并用大整数、小数和嵌套 tools 结构测试。
- 提示词和工具参数只在内存中处理，不写访问日志、指标标签、异常消息或配额键。

### 4.3 Token 估算

预扣需要一个保守且可解释的估算：

```text
estimatedInputTokens = ceil(requestBodyUtf8Bytes / 4) + 固定结构开销
reservedTokens = estimatedInputTokens + effectiveMaxOutputTokens
```

- 估算算法、固定开销和取整规则必须写成常量并用测试锁定。
- 这是准入估算，不是 tokenizer 精确计数；文档必须明确它可能高估或低估。
- 若估算输入已经超过 provider/路由可接受范围，仍由 provider 返回参数错误；网关不能伪装成配额不足。
- 预扣量不得超过配额窗口剩余量；不足时不调用 provider。

## 5. 部署选择与故障切换

### 5.1 正常选择

- 每个逻辑请求先尝试 primary。
- 不做随机分流；fallback 只用于故障切换，不承担灰度或负载均衡。
- 同一逻辑请求最多尝试 primary 和 fallback 各一次。现有普通路由重试策略不直接套用到 LLM，避免重复生成和重复计费。
- LLM 路由配置了普通 resilience 时，只复用总截止时间和熔断语义中明确兼容的部分；不得因 `max-attempts > 1` 对同一部署重复发送生成请求。实施文档必须写清取舍并测试。

### 5.2 可切换失败

只有同时满足以下条件才可切换：

- fallback 已配置且 failover enabled；
- primary 尚未向客户端输出任何响应正文或 SSE 事件；
- 失败属于连接失败、连接超时、首字节超时、provider 明确返回配置中的可切换状态，或响应头已到但正文尚未开始且连接中断；
- 总截止时间仍有剩余；
- 配额预扣仍有效。切换不重复预扣。

以下情况不得切换：

- 400 参数错误、401/403 provider 凭据错误、404 模型不存在等配置或请求错误；
- 客户端取消；
- 非流式响应已完整收到但 usage 缺失或格式异常；
- SSE 已输出任意事件；
- primary 已产生可计费 usage 且错误发生在生成完成之后；
- 总预算不足以完成一次有意义的 fallback 首字节等待。

### 5.3 错误映射

- 配额不足：`429`，错误码 `LLM_QUOTA_EXCEEDED`，带 `Retry-After` 到 UTC 次日窗口开始的秒数。
- 请求格式或模型不匹配：`400 BAD_REQUEST`。
- provider 参数错误：透传安全的 400 类语义，但不透传 provider 内部堆栈、请求 ID 中的敏感信息或完整错误体中的凭据。
- provider 凭据/权限错误：对客户端映射为 `502 BAD_GATEWAY`，日志只记录 provider ID 和状态类别，不记录凭据。
- 主备都不可用：`503 SERVICE_UNAVAILABLE`。
- 首字节或总时长超时：`504 GATEWAY_TIMEOUT`。
- 流式开始后上游中断：关闭当前 SSE 流；不能再改 HTTP 状态，也不能拼接 fallback 内容。日志和指标记录 `stream_aborted`。
- 客户端取消：不写错误响应，不记录 provider 失败，不触发 fallback。

## 6. Redis Token 配额

### 6.1 数据模型

配额键只包含不可逆摘要，不包含原始 owner、API Key ID 或逻辑模型明文组合：

```text
argusgate:llm-quota:{sha256(routeId|logicalModel|dimension|identity|windowStart)}
```

Redis Hash 或等价结构至少保存：

- `limit`：窗口上限；
- `used`：已结算 Token；
- `reserved`：尚未结算的预扣总量；
- `windowEnd`：窗口结束时间；
- 预扣记录：reservation ID、预扣量、创建时间、过期时间、状态。

实现可以使用 Hash + Sorted Set，或单 Hash 中编码预扣记录；但所有检查、预扣、结算、释放和过期回收必须由 Lua 脚本原子完成，不能用多次 Redis 命令在客户端拼事务。

### 6.2 预扣

Lua 原子执行：

1. 回收已过期且未结算的预扣；
2. 校验窗口和上限；
3. 判断 `used + reserved + requested <= limit`；
4. 足够时创建 reservation 并增加 `reserved`；
5. 不足时不改变状态并返回剩余量。

- reservation ID 使用不可预测随机值；日志只记录其短摘要或不记录。
- 预扣过期时间必须覆盖最大流时长和结算宽限，但不能无限期占用配额。
- 同一 reservation 重复结算或释放必须幂等，不能重复扣减或重复释放。
- 配置热更新降低上限后，已有 `used + reserved` 可以暂时超过新上限；新预扣必须拒绝，直到用量低于新上限。不能删除已有结算记录来“修正”超额。
- 路由删除或逻辑模型改名后，旧窗口键自然过期；新请求使用新键。文档必须说明改名会开启新配额窗口。

### 6.3 结算与释放

- 成功且 usage 完整：按 `prompt_tokens + completion_tokens` 结算，释放预扣与实际用量的差额。
- 实际用量超过预扣：仍按实际用量结算，允许 `used` 超过 limit；后续请求被拒绝。不能因为估算偏低而少记真实用量。
- provider 在生成前明确拒绝且 usage 为零或不存在：释放全部预扣。
- 确定请求未发送且未切换成功时释放。已发送后首事件超时、是否计费不明且未切换成功时保守结算。
- fallback 成功：只按最终成功部署 usage 结算一次。
- primary 失败但 provider 可能已经计费、usage 不可得：按预扣量保守结算，并记录 `usage_unknown=true`。不能默认释放造成配额绕过。
- SSE 正常结束但最终 usage 缺失：按已观察输出事件估算或按预扣量保守结算；实施时二选一并写清。推荐按预扣量结算，避免低估。
- 客户端中途取消：若尚未发送则释放已确认的预扣，否则立即取消上游；若已收到 usage 则按 usage 结算，否则按预扣量保守结算。不能因为取消就释放全部配额。
- 网关进程在预扣后崩溃：reservation 到期后由后续 Lua 调用回收；文档说明这段时间内配额会被保守占用。
- Redis 在预扣时不可用：返回 503，不调用 provider。配额是准入条件，不能 fail-open。
- Redis 在结算时短暂不可用：响应已经产生，不能改写客户端结果；必须有有界重试和告警指标，reservation 过期回收作为最后兜底。不得无限重试或阻塞 SSE 写出。

### 6.4 并发语义

- 多个并发请求争抢同一配额时，成功预扣总量不得超过 limit。
- 预扣、结算、释放和过期回收并发交错时，`used`、`reserved` 不得为负，同一 reservation 只能从 reserved 转入 used 或释放一次。
- 测试必须用确定性并发或 Lua 脚本级用例验证，不依赖任意 sleep。
- 自动化测试不依赖真实 Redis 时，应把 Lua 脚本作为资源独立审查，并用假适配器验证网关状态机；真实 Redis 脚本执行留到批准后的演练或本地可选集成测试。

## 7. 成本计量

- 每个部署按 provider 注册表中的输入/输出单价计算：

```text
costMicrounits =
  ceil(promptTokens * inputPricePerMillion / 1_000_000)
+ ceil(completionTokens * outputPricePerMillion / 1_000_000)
```

- 使用 `long` 和溢出检查；乘法溢出时记录计量错误并饱和到 `Long.MAX_VALUE`，不能回绕为负数。
- usage 缺失时成本记为未知，不伪造为 0。指标中用结果标签区分 `usage_missing`。
- 成本只进入指标和访问日志的数值字段，不进入 Redis 配额键。
- 价格变更只影响新进程启动后的请求；在途请求使用开始时部署价格快照。
- 文档必须声明价格是部署配置，不保证与 provider 实时账单一致。

## 8. 非流式响应

- provider 响应体设置独立大小上限；超限视为上游协议错误，不把超大正文完整转发或写入日志。
- 成功响应必须是 JSON 对象，并包含 `usage.prompt_tokens`、`usage.completion_tokens`、`usage.total_tokens` 的非负整数。
- 校验 `total_tokens` 与输入+输出一致；不一致时以输入+输出为结算依据并记录协议异常，或拒绝响应。实施时固定一种语义并测试，推荐前者，避免因 provider 统计口径差异中断业务。
- 响应 `model` 可以保留 provider 返回值；是否改回逻辑模型必须固定。推荐改回逻辑模型，避免向客户端暴露部署细节，并在响应头 `X-ArgusGate-Deployment` 只暴露 `primary`/`fallback`，不暴露 provider ID。
- 只转发安全响应头；删除 provider Cookie、内部请求头和可能包含凭据的头。
- usage 解析失败不能导致重复调用或 fallback；按第 6 节保守结算。

## 9. SSE 流式响应与背压

### 9.1 响应抽象

当前完整 `GatewayResponse(byte[])` 不足以表达流式响应。本任务需要引入明确的流式响应边界，例如密封类型：

```text
GatewayResponse
  ├─ Full(status, headers, body)
  └─ Streaming(status, headers, publisher, completion)
```

具体类型由实施决定，但必须满足：

- 普通 HTTP、Dubbo 和非流式 LLM 继续走完整响应；
- 流式响应预取首个有界完整事件后才提交响应头和首事件，不等待完整正文，透传心跳也算提交；
- 请求处理器、访问日志和指标在流真正结束、失败或取消后才结算；
- 流的完成状态只能结算一次；
- 取消信号能从 Netty channel 传到上游 HTTP 请求；
- 背压信号能从 Netty channel writability 传到上游读取；
- 不把 SSE 事件无限缓存在内存中。

### 9.2 SSE 解析与透传

- provider 响应 `Content-Type` 必须是 `text/event-stream`；否则视为协议错误。
- 按 SSE 事件边界解析，支持跨网络分片、`\n` 与 `\r\n`、注释行、空行分隔和 `[DONE]`。
- 单事件大小有上限；超限终止流并记录协议错误，不能无限扩容。
- 原样透传 `data:` 内容，不改写增量文本；只解析最终 usage 事件和 `[DONE]`。
- 最终 usage 事件可能没有 choices；不能因为 choices 为空而丢弃或报错。
- 收到 `[DONE]` 后正常结束；provider 未发 `[DONE]` 就关闭连接时记录异常结束。
- 心跳注释可以透传或过滤，但行为必须固定并测试。推荐透传，保持客户端连接活跃。
- 响应头设置 `Content-Type: text/event-stream`、`Cache-Control: no-cache`，并禁用代理缓冲的等价头；不设置 `Content-Length`。
- Keep-Alive 语义必须明确：流结束后连接可复用或关闭均可，但不能让后续请求读到残留事件。第一版推荐流结束后关闭连接，降低管线化复杂度，并在文档中说明。

### 9.3 背压与取消

- Netty channel 不可写时暂停上游读取；恢复可写后继续请求数据。
- 上游读取使用有界 demand，不一次性请求无限事件。
- 客户端断开、channel inactive、写失败或网关停机时，取消上游请求并结算配额。
- 上游空闲超过 `idle-timeout` 时终止流；总时长超过 `max-duration` 时终止流。
- 取消和超时竞态只能产生一个最终状态；迟到事件不得继续写客户端。
- ByteBuf 必须在成功、失败、取消和 channel 关闭路径全部释放。
- 优雅停机先停止接受新请求，再给在途流有界收尾时间；超时后取消上游并关闭 channel。

### 9.4 首字节与 fallback 边界

- “首字节”指第一个已写给客户端的 SSE 事件，而不是 provider 响应头。
- provider 返回错误状态且尚未输出事件时，可以按策略 fallback。
- provider 返回 200 但在第一个事件前断开或首字节超时，可以 fallback。
- 一旦任意事件写出成功，后续失败只能终止流，不能 fallback。
- 写出失败但不确定客户端是否收到时，按已经开始输出处理，不 fallback。

## 10. 日志、指标与快照

### 10.1 访问日志

LLM 请求在现有单行 `key=value` 日志中追加低敏字段：

```text
llmModel=<logical-model>
llmDeployment=primary|fallback|none
llmStream=true|false
promptTokens=<n|->
completionTokens=<n|->
totalTokens=<n|->
costMicrounits=<n|->
quotaResult=reserved|rejected|settled|released|unknown
failover=true|false
streamResult=completed|aborted|cancelled|idle_timeout|max_duration|none
```

- 不记录 messages、提示词、模型输出、tools 参数、provider API Key、客户端原始 API Key 或完整 reservation ID。
- owner、apiKeyId 沿用现有日志契约；配额身份摘要不新增到日志。
- 流式日志在流结束后只写一次，耗时覆盖完整流时长。
- 取消请求不伪造 HTTP 状态；若响应头已发出，记录实际状态和 `streamResult=cancelled`。

### 10.2 指标

新增或扩展低基数指标，标签只允许 route、logical model、deployment、stream、result、reason 等配置内有限值。禁止 owner、API Key ID、provider 凭据、提示词、请求 ID 作为标签。

至少能回答：

- LLM 请求数、成功率和延迟，按逻辑模型与主备部署拆分；
- 输入、输出、总 Token 计数；
- 成本微单位计数；
- 配额拒绝数和 Redis 配额故障数；
- fallback 次数与原因；
- SSE 活跃流数、正常结束、取消、空闲超时和异常中断数；
- usage 缺失和保守结算次数；
- 首字节延迟与完整流时长分布。

指标记录失败不能改变业务响应或阻止配额结算。删除路由或模型改名后，旧序列按现有指标生命周期规则退休，不能冒充当前状态。

### 10.3 配置快照

- 快照显示 LLM 路由的逻辑模型、主备 provider ID、部署模型名、配额维度、窗口、Token 上限、输出上限和 failover 开关。
- 不显示 provider base URL、API Key、价格、当前配额用量或任何请求内容。

## 11. 结构影响

- `gateway-model`：新增 LLM 目标与配额/故障切换策略契约、共享 JSON 编解码和整份校验；不依赖 Spring、Redis、Netty 或 HTTP 客户端。
- `gateway-core`：
  - provider 注册表和凭据只在基础设施装配层；
  - 请求校验/改写、部署选择、配额状态机、usage 解析、成本计算分别有明确所有者；
  - Redis Lua 配额适配器隔离 Lettuce 类型；
  - 流式响应抽象贯穿 handler、processor、invoker、日志和指标，但普通完整响应路径保持兼容；
  - `GatewayConfigStore` 只发布完整快照，不承担配额、provider 调用或流管理；
  - `ResilientUpstreamExecutor` 不吸收 LLM 请求改写、Token 估算、配额结算和 SSE 解析全部职责；需要时新增 LLM 专用执行器并复用明确的熔断/截止时间组件。
- `gateway-center`：只复用共享校验和规范化，不保存 provider 凭据，不参与请求热路径。
- `gateway-sdk`：本任务不改注册协议。
- `demo-provider`：可增加本地假模型服务或测试夹具，但不能把真实 provider 凭据写入仓库。
- 不引入通用规则引擎、表达式语言、反射扫描或事件总线来隐藏边界。
- 若流式抽象需要修改普通响应类型，必须先用现有普通 HTTP/Dubbo 回归测试锁定行为，再接入 LLM。

### 11.1 实施决策与分阶段验收

- 013-A 共享契约。LLM 仅允许精确路径和 POST，按 `llm.models[].name` 匹配，共享 Route 授权。中心声明 llm 和 provider ID 白名单，部署方保证和网关同步，网关独立复核。验证 YAML、JSON、快照、热更新与中心校验。
- 013-B 请求生命周期。先回归完整响应。每个流独占终态和取消入口，单订阅，有界 demand。流完成前保持在途，停机超时取消。终态只发布一次，回调失败隔离，不新增全局事件总线。验证断连、背压、最后写出和停机。
- 013-C 协议。限文本消息及工具结构，拒绝多模态和 `n` 非整数 1。非流式模型名改回逻辑名，SSE 原样转发。LLM 路由内错误补充 OpenAI `error` 对象，沿用网关错误码。验证无损改写、估算、usage 与成本。
- 013-D 配额。独立 Redis Lua 适配，有限批回收，跨日按原窗口结算，TTL 覆盖最大流时长和宽限。验证并发、幂等、故障、过期和降额。
- 013-E 非流式。LLM 执行器独占请求级主备决策，一次预扣。路由 timeout 收紧主部署 max-duration 总预算，备部署不能重置预算，普通 retry 不参与，路由熔断只计最终可用性。验证假 Provider 主备和未知计费。主部署可能计费且切换成功时，记录未知风险，只按备部署已知 usage 计量。
- 013-F 流式。Provider 客户端管理 HTTP 订阅和超时，Netty 写出器管理可写性，终态驱动保守结算，流结束关闭连接。验证分片、首事件、取消、慢客户端、超时与停机。
- 013-G 观测和回归。指标适配器消费快照和终态，按配置退休序列。验证脱敏、指标、全仓测试、文档和部署示例。各阶段沿用现有模块职责和常规 HTTP/Dubbo 契约。

## 12. 测试要求

### 12.1 配置与请求

- YAML/JSON 解析、规范化、缺省值、未知/重复字段、非法 provider/model、配额边界、failover 状态集合。
- LLM 与灰度、静态目标、Dubbo 目标互斥；未知 provider、LLM 未启用、Redis 未启用时拒绝且保留旧快照。
- 配置中心草稿、发布复核、回滚使用同一校验；规范化内容不含凭据。
- 请求模型不匹配、messages 缺失、stream 类型错误、输出上限冲突、查询参数、控制字段注入和超大请求体。
- 模型改写、输出上限注入、流式 usage 选项注入、未知合法字段和数值精度保留。
- 客户端 Authorization、Cookie、内部身份头不转发；provider 只收到注册表凭据。

### 12.2 配额与成本

- 预扣足够、不足、恰好等于上限、并发争抢不超额。
- 成功校正、实际用量超过预扣、生成前拒绝释放、usage 未知保守结算、客户端取消结算。
- 重复结算、重复释放、结算与过期回收竞态、reservation 过期后回收。
- 热更新降低上限、路由改名、UTC 窗口切换。
- Redis 预扣失败不调用 provider；结算失败有界重试且不改写已产生响应。
- 成本计算、向上取整、零价格、价格快照和乘法溢出。
- 除第 10 节已有可信身份日志字段外，配额键、日志、指标和异常不泄露 owner、API Key、提示词或 provider 凭据。

### 12.3 非流式与故障切换

- 主部署成功、usage 完整、模型名改回逻辑模型、安全响应头过滤。
- usage 缺失、total 不一致、响应超限、非法 JSON。
- 连接失败、首字节超时、可切换状态触发 fallback；参数错误和凭据错误不切换。
- fallback 成功只结算一次；主备都失败返回 503；总截止时间不足不启动 fallback。
- 同一部署不因普通重试策略重复生成。

### 12.4 SSE、背压与取消

- 事件跨分片、`\r\n`、注释心跳、最终 usage、`[DONE]`、无 `[DONE]` 关闭、单事件超限。
- 首事件前失败可 fallback；首事件后失败不 fallback、不拼接。
- 客户端取消传到上游；上游取消后迟到事件不写出。
- channel 不可写时暂停上游 demand，恢复后继续；慢客户端不造成无界内存增长。
- 空闲超时、总时长上限、优雅停机取消。
- ByteBuf 释放、连接关闭和后续请求不串流。
- 流式日志和指标只结算一次，Token/成本来自最终 usage。

### 12.5 测试边界

- 自动化测试使用本地假 provider、随机端口和假配额适配器，不依赖真实收费模型、真实 Nacos、PostgreSQL、Docker、固定外网端口或公网。
- Redis Lua 脚本需要脚本级审查；若本地可选集成测试使用真实 Redis，必须与默认离线测试分开并明确标记。
- 并发和取消测试使用 latch、barrier、可控 publisher 和假时钟，不依赖任意 sleep。
- 全仓 Maven 测试通过，逐模块测试数相加等于总数。
- `git diff --check` 通过。
- README、roadmap、architecture、config-reference、observability、deploy 文档同步，并诚实记录真实演练未执行。

## 13. 验收标准

任务 013 可按“代码与本地集成测试完成”关闭，当且仅当：

- OpenAI 兼容 Chat Completions 非流式与 SSE 流式链路完整；
- 逻辑模型、主备部署、provider 注册表和凭据边界清楚；
- Token 预扣、校正、释放、过期回收和并发不超额语义成立；
- 成本计量使用整数且 usage 未知时不伪造；
- 首字节前 fallback、首事件后不拼接、客户端取消和背压语义成立；
- YAML、Nacos JSON、配置中心共用同一契约，热更新不影响在途请求；
- 日志、指标、快照不泄露提示词、输出和凭据；
- 普通 HTTP、Dubbo、灰度路由无回归；
- 全仓测试和文档同步完成，真实收费模型与 Compose 演练状态如实记录。

## 14. 后续真实演练边界

以下步骤不在本任务自动执行范围内，需用户当次明确批准，并使用隔离配置、限额凭据和可控成本：

1. 配置一个官方 API provider 或自建 OpenAI 兼容服务，设置极低配额和输出上限。
2. 发送非流式请求，核对 usage、成本、配额校正和日志指标。
3. 发送流式请求，确认首事件延迟、逐事件输出、最终 usage 和取消传播。
4. 停止或阻断主部署，验证首字节前 fallback。
5. 流式输出开始后中断主部署，验证不拼接 fallback。
6. 并发请求争抢小配额，验证不超额预扣和 429。
7. 通过配置中心发布、回滚逻辑模型或配额，验证新请求生效、在途流不受影响。
8. 记录源码提交、环境、provider 类型、命令、结果、实际费用边界和未覆盖项；不记录凭据、提示词或模型输出全文。

## 15. 验收结果（2026-12-13）

任务 013 按代码与本地集成测试完成。使用 Java 17、Maven 3.9.12 运行 `mvn -o test`，构建成功。下表只统计 Maven 测试，独立 Lua 契约另计。

| 模块 | 测试 | 失败 | 错误 | 跳过 |
|---|---:|---:|---:|---:|
| `gateway-model` | 264 | 0 | 0 | 0 |
| `gateway-core` | 1040 | 0 | 0 | 0 |
| `gateway-center` | 88 | 0 | 0 | 0 |
| `gateway-sdk` | 98 | 0 | 0 | 0 |
| `demo-provider` | 25 | 0 | 0 | 0 |
| **合计** | **1515** | **0** | **0** | **0** |

`git diff --check` 通过。另核对任务范围内未跟踪文件的行尾空白与末尾换行。`nvim --headless -u NONE -i NONE -l gateway-core/src/test/lua/token-quota-contract.lua` 通过，使用 LuaJIT 执行生产脚本和内存 Redis 命令桩。脚本审查覆盖同槽键、每次最多回收 64 条及当前结算目标、原窗口结算、精确累计、幂等消费与绝对过期时间。

### 15.1 本地覆盖与演练边界

- 随机回环端口的 Netty 网关和假模型验证鉴权隔离、请求改写、主备切换、错误用量、路由熔断、SSE 心跳和结束、取消、时限、停机、日志与 Prometheus 抓取。可控通道验证背压、最后一次写失败、迟到事件与缓冲释放。
- 假配额适配器和并发屏障验证准入、过期、降额、重复结算、保守结算、Redis 故障与有限重试。中心测试使用本地测试库和假远端，验证同一校验规则应用于草稿、发布复核、回滚。
- 未调用真实收费模型，未启动真实 Compose，未向真实 Redis 执行脚本，未发布 Nacos 配置或注册实例。真实环境并发、实际费用和端到端部署仍需按第 14 节单独批准和验证。

### 15.2 任务文件清单

以下包含接续实施前已有的任务改动，排除无关的开发工具配置。Java 文件按类名列出。

- `gateway-model` 的 `GatewayConfigCapabilities`、`GatewayConfigJsonCodec`、`GatewayConfigValidator`、`LlmRouteJsonCodec`、`LlmModel`、`Route`、`UpstreamTarget`、`LlmConfigTest`。
- `gateway-center` 的 `CenterProperties`、`CenterApiIntegrationTest`。
- `gateway-core` 的配置与快照包括 `GatewayConfigOrigin`、`GatewayConfiguration`、`GatewayProperties`、`LlmConfiguration`、`LlmRouteProperties`、`RouteYamlNodeValidator`、`RouteYamlSchema`、`ConfigSnapshotEndpoint`。
- 请求与流包括 `ApiKeyFilter`、`GatewayErrorCode`、`GatewayErrors`、`AccessLogFilter`、`FilterChain`、`GatewayHttpHandler`、`StreamWriter`、`InFlightRequests`、`RateLimitFilter`、`GatewayRequestProcessor`、`GatewayResponse`、`RequestContext`、`ResponseStream`、`StreamResult`。
- 模型与观测包括 `ChatCompletions`、`LlmExecutor`、`LlmAccounting`、`LlmMetrics`、`LlmMetricsRecorder`、`ProviderRegistry`、`TokenUsage`。传输包括 `ProviderClient`、`ProviderEventStream`、`ProviderExchange`、`ProviderReply`、`SseEventDecoder`、`TransportFailure`。
- 配额与适配包括 `QuotaExceededException`、`RedisTokenQuota`、`Reservation`、`TokenQuota`、`LettuceScriptExecutor`、`RedisRateLimitConfiguration`、`RedisRateLimitRuntime`、`RedisScriptExecutor`、`src/main/resources/llm/token-quota-v1.lua`。
- 核心测试包括 `LlmConfigurationTest`、`LlmStreamWriterTest`、`LlmGatewayIntegrationTest`、`LlmProtocolTest`、`LlmRedisQuotaTest`、`LlmTransportTest`、`src/test/lua/token-quota-contract.lua`。
- 文档与部署包括本任务文件、`README.md`、`docs/architecture.md`、`docs/config-reference.md`、`docs/observability.md`、`docs/roadmap.md`、`deploy/README.md`、`deploy/llm/README.md`、`deploy/llm/application-llm.yml`。

## 16. 014A/014B 后续真实环境演练结果（2026-12-15）

本节只追加后续事实，不改写第 15 节任务 013 收尾时的本地验收记录。源码快照为
`a603a77`，演练脚本和压测脚本为任务 014 工作分支改动；环境为隔离 Compose project
`argusgate-drill`，本地 fake provider 不访问外网、未调用任何真实收费模型。每项完整
证据、失败项和未执行项以[故障演练](../../docs/fault-drills.md)的 014A 章节为准，
压测数值与限制以[压测记录](../../docs/benchmark.md)为准。

| 014A/014B 场景 | 实际结果（2026-12-15） |
|---|---|
| 正常非流式 | 逻辑模型名/部署模型名隔离、usage 10/5/15、成本计算与日志字段通过；伪造 provider/地址/凭据控制字段被拒绝 |
| 配额与隔离 | 真实 Redis Lua 并发预扣不超额、配额耗尽不调用 provider、不同 owner 隔离、主备切换只结算实际部署成本；Redis 故障 fail-closed 与恢复由故障矩阵验证（详见演练记录） |
| 错误与 fallback | primary 503 只切换 fallback 一次；已返回 usage 的错误不触发第二次生成 |
| SSE | 首事件先于结束、心跳/usage/DONE 顺序正确；首字节超时或首事件前断开切换 fallback；已输出事件后断开不拼接；客户端取消取消 provider 且只结算一次；慢客户端背压、空闲超时、总时长上限、usage 缺失保守结算均通过 |
| 配置发布 | 真实中心/PostgreSQL/Nacos 发布、回滚、漂移冲突、审计和网关快照一致；PostgreSQL 重启持久化读取通过（脚本修复后复跑结果见 014A 记录） |
| 压测 | 8 类场景 × 3 轮有效，LLM 非流式约 93.8 rps / P50 42.9 ms（受 fake provider 等待限制，不是生产模型容量），SSE 2/8/16 流全部成功且连接释放 |
| 真实收费模型与第三方 provider | **未执行**；没有产生真实费用，也没有验证真实首字/生成延迟、限流重试和账单一致性 |
| 生产多实例/高并发/长时 soak | **未执行**；单机 4 vCPU、单中心、单 Nacos/Redis/PostgreSQL，结果不能外推生产 |

已知缺陷与契约偏差（修复另拆 014.1 等小任务，不在演练提交中重写生产模块）见
[故障演练](../../docs/fault-drills.md)的失败清单；截至本节编写时，演练记录列出了
Nacos 发现恢复、PostgreSQL 故障时中心错误码以及优雅关闭取消状态等偏差，后续以该文档
实际记录为准。
