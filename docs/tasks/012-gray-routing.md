# 任务 012：灰度路由

## 1. 背景与目标

ArgusGate 已完成任务 001～011：网关具备动态路由、鉴权、Redis 限流、Nacos 服务发现与配置热更新、负载均衡、超时重试、熔断、Dubbo 泛化调用、SDK 自动注册，以及带版本、审计和回滚的配置中心。

当前所有同一服务的健康实例都进入同一个选择池。新版本实例一旦注册，就会按实例权重直接承接流量，无法先让少量稳定用户验证新版本，也无法在指标异常时只把灰度流量切回旧版本。

本任务实现一条可解释、可热更新、可观测的灰度链路：

1. 下游实例通过既有 SDK 元数据 `argusgate.service.version` 声明服务版本；
2. 路由配置声明基线版本、候选版本、候选流量比例和稳定分流键；
3. 同一分流键在比例不变时始终进入同一版本；
4. 提高比例时只新增进入候选版本的分流键，不让已有候选用户来回跳版本；
5. 每个逻辑请求只决定一次灰度归属，重试不跨版本；
6. 候选版本无可用实例时按显式策略回退基线或失败；
7. 日志和指标能区分基线、候选与回退流量，但不记录原始分流键；
8. 配置中心可以发布、审计和回滚灰度比例，网关热更新后新请求使用新比例，在途请求保持原快照和原归属。

## 2. 当前基线

- 当前 `main` 基线为 011.1 合并提交 `32a2baf5`。
- 任务 001～011 已按各自验收边界关闭；011 的真实 Compose / PostgreSQL / Nacos 发布演练仍未执行。
- SDK 已支持注解 `version`，非空时写入 Nacos 元数据 `argusgate.service.version`，并禁止用户手工覆盖该保留键。
- 网关服务目录目前只保留实例的服务名、实例 ID、地址、端口、权重、健康状态和 `scheme`，尚未保留服务版本。
- 路由目标已有静态 HTTP、`lb://` 服务和 Dubbo 三类；服务选择、恢复探测、重试排除、实例摘除和熔断已经存在。
- 共享配置 JSON 编解码与整份校验位于 `gateway-model`，`gateway-core` 与 `gateway-center` 共用。
- 本任务不授权启动真实 Compose、向真实 Nacos 发布配置、注册真实实例或修改服务器环境。真实演练仍需用户当次明确批准。

## 3. 范围与非目标

### 3.1 本任务范围

- 路由级灰度策略模型、YAML 与 Nacos JSON 配置、规范化输出和整份校验；
- 实例服务版本元数据的读取、校验和目录保留；
- 基于 API Key ID、owner 或指定请求头的稳定分桶；
- HTTP 服务路由与 Dubbo 服务路由的版本过滤；
- 候选无可用实例时的显式回退策略；
- 与负载均衡、恢复探测、重试、熔断、实例摘除和配置热更新的协作；
- 配置快照、访问日志和低基数指标中的灰度信息；
- demo 服务版本配置和示例灰度路由；
- 自动化测试与文档同步。

### 3.2 非目标

- 不实现多候选版本同时灰度；一条路由最多一个基线版本和一个候选版本。
- 不实现按地域、机房、客户端版本、Cookie、查询参数或请求体字段分流。
- 不实现自动扩缩灰度比例、自动回滚、实验平台、A/B 测试统计或特征开关平台。
- 不根据响应内容做影子流量、流量镜像或双写。
- 不改变 SDK 注册协议；继续使用既有 `argusgate.service.version`。
- 不把灰度请求头当作身份认证或授权依据。
- 不实现 LLM 模型灰度；任务 013 再处理模型路由、配额、计量和 SSE。
- 不引入 Spring Cloud Gateway、Sentinel、服务网格、Kubernetes 或新的配置中心。
- 不执行真实 Compose / Nacos / Redis / PostgreSQL 演练。

## 4. 灰度策略模型

### 4.1 配置形态

路由新增可选字段 `gray`。未配置时行为与当前版本完全一致。

YAML 示例：

```yaml
routes:
  - route-id: demo-echo
    path-pattern: /api/demo/**
    methods: [GET]
    upstream-uri: lb://demo-provider
    strip-prefix: 2
    auth-policy: API_KEY
    gray:
      baseline-version: v1
      candidate-version: v2
      candidate-basis-points: 1000
      key: API_KEY_ID
      fallback: BASELINE
```

Nacos JSON 使用相同 kebab-case 字段：

```json
{
  "route-id": "demo-echo",
  "path-pattern": "/api/demo/**",
  "methods": ["GET"],
  "upstream-uri": "lb://demo-provider",
  "strip-prefix": 2,
  "auth-policy": "API_KEY",
  "gray": {
    "baseline-version": "v1",
    "candidate-version": "v2",
    "candidate-basis-points": 1000,
    "key": "API_KEY_ID",
    "fallback": "BASELINE"
  }
}
```

请求头分流示例：

```yaml
gray:
  baseline-version: v1
  candidate-version: v2
  candidate-basis-points: 500
  key: HEADER
  header-name: X-User-Id
  fallback: FAIL
```

### 4.2 字段规则

- `baseline-version`：必填，基线服务版本。
- `candidate-version`：必填，候选服务版本，必须与基线不同。
- `candidate-basis-points`：必填整数，范围 `0..10000`。`1000` 表示 10%，`1` 表示 0.01%。不接受小数、字符串或百分比符号，避免浮点误差和配置歧义。
- `key`：必填，只允许 `API_KEY_ID`、`OWNER`、`HEADER`。
- `header-name`：仅 `key=HEADER` 时必填；其他分流键出现该字段必须拒绝，不能静默忽略。
- `fallback`：可选，只允许 `BASELINE`、`FAIL`，缺省为 `BASELINE`。规范化输出应显式写出最终值，避免缺省与显式默认值产生不同摘要。
- 版本值长度为 1～128，不得包含空白或控制字符；不裁剪、不截断、不做大小写折叠。版本比较区分大小写。
- 请求头名称必须是合法 HTTP token，长度 1～64；配置中保留原大小写，读取时按 HTTP 规则不区分大小写。`X-Trace-Id` 会进入访问日志与错误响应，禁止用作灰度分流头。
- `gray` 只能用于服务发现目标：
  - `upstream-uri: lb://...` 可以配置；
  - Dubbo 目标可以配置；
  - 静态 HTTP/HTTPS 目标配置 `gray` 必须在整份校验阶段拒绝。
- 配置灰度路由时必须启用服务发现能力。启动配置或配置中心能力门禁不满足时，整份配置拒绝，旧快照继续生效。
- `key=API_KEY_ID` 或 `key=OWNER` 时，路由 `auth-policy` 必须是 `API_KEY`。未鉴权路由不能假装能按可信身份分流。
- `key=HEADER` 可以用于 `NONE` 或 `API_KEY` 路由，但文档必须明确：请求头由客户端提供，只能用于灰度分桶，不能用于授权、计费或安全隔离。
- 未知字段、重复字段、错误类型、缺失必填字段和非法枚举必须严格拒绝，并给出安全字段路径。
- 同一语义配置在字段顺序、空白和 `fallback` 缺省/显式默认值不同的情况下，规范化 JSON 与 SHA-256 必须一致。
- 配置中心创建草稿、发布前复核和回滚时使用同一套共享校验；不能在中心复制第二套灰度规则。

### 4.3 模型边界

- 灰度策略是路由配置契约，应位于 `gateway-model`，不依赖 Netty、Nacos、Redis、Dubbo 或 Spring。
- 路由模型继续不可变；配置热更新通过完整快照原子替换，不原地修改正在使用的策略。
- 灰度配置、指标和新增访问日志字段不得记录请求头值、API Key ID 或 owner。按 §16.2 方案 A 保留既有认证日志字段。

## 5. 实例版本元数据

### 5.1 读取与校验

- 网关从 Nacos 实例元数据读取 `argusgate.service.version`，并在服务目录实例模型中保留。
- 元数据缺失时实例版本为“未声明”，不能猜测为基线版本。
- 版本值存在但为空、过长、包含空白或控制字符时，该实例不得参与灰度路由选择；是否继续参与非灰度路由应保持现有兼容行为，并在日志中只记录过滤数量，不记录元数据原文。
- 其他未知元数据继续忽略，不能把全部 Nacos 元数据复制进网关实例模型、日志或指标。
- 实例排序、去重和健康状态键必须考虑版本变化：
  - 同一实例 ID、地址和协议但版本变化时，不能把旧版本的摘除/恢复状态无条件继承给新版本；
  - 版本变化应视为可区分的实例状态，旧状态按目录替换规则退休；
  - 不能出现同一实例同时以两个版本参与选择。
- SDK 侧继续使用既有注解 `version` 和保留元数据键，不新增第二套版本字段。

### 5.2 版本匹配

- 灰度路由只选择版本与当前归属完全相等的实例。
- 未声明版本的实例不参与灰度路由的基线或候选选择。
- 非灰度路由保持现有行为：只要协议、健康和启用状态满足，就可以选择任意版本或未声明版本实例。
- 协议过滤继续优先于版本过滤：
  - HTTP 服务路由只选择 `http` / `https` 实例；
  - Dubbo 路由只选择 `dubbo` 实例；
  - 同服务名下协议不匹配的实例不能因为版本相同而被选中。

## 6. 稳定分桶

### 6.1 分流键来源

- `API_KEY_ID`：使用鉴权成功后得到的可信 API Key ID，不使用原始 API Key。
- `OWNER`：使用鉴权成功后得到的可信 owner。
- `HEADER`：使用配置指定的请求头值。
  - 请求头缺失、为空、过长或包含控制字符时，归入基线；
  - 多个同名请求头无法无歧义确定单一值时，归入基线；
  - 不使用查询参数、Cookie 或 `X-Forwarded-For` 代替；
  - 分流头是否转发给下游保持现有普通请求头行为，但网关不得把客户端伪造的内部身份头当作可信身份。
- API Key ID 或 owner 在鉴权成功后仍缺失时，归入基线并记录低基数原因指标；不能随机分流。
- 分流决定必须在鉴权之后、第一次上游尝试之前完成。鉴权失败的请求不进入灰度选择，也不消耗候选流量。

### 6.2 哈希与单调扩量

- 每个逻辑请求计算一个 `0..9999` 的稳定桶号。
- 桶号输入至少包含路由 ID、分流键类型和分流键值，并使用无歧义的长度前缀或域分隔。
- 哈希算法必须跨进程、跨重启、跨网关实例稳定。不能使用 Java `Object.hashCode()`、随机种子或进程内盐。
- 建议使用 SHA-256，取固定字节序的无符号整数再映射到 `0..9999`；实施时必须用固定测试向量锁定算法，避免以后无意改变导致用户整体换版本。
- 当 `bucket < candidate-basis-points` 时归入候选，否则归入基线。
- 因此：
  - 比例为 0 时全部进入基线；
  - 比例为 10000 时全部进入候选；
  - 从 5% 提高到 10% 时，原候选分流键继续留在候选，只新增桶号位于 `[500, 1000)` 的分流键；
  - 降低比例时，只移出桶号最高的那部分候选分流键。
- 修改路由 ID 会改变分桶，应在文档中明确。修改基线/候选版本名称不改变桶号，但会改变桶对应的实际版本。
- 原始分流键和完整哈希不得写入日志、指标、配置快照或错误响应。

### 6.3 请求内固定归属

- 灰度归属在逻辑请求开始时根据请求固定快照决定一次，并保存在请求上下文中。
- 同一逻辑请求的重试只能在同一归属版本内选择其他实例，不能因为第一次失败就跳到另一版本。
- 配置热更新只影响新请求；在途请求继续使用原快照、原比例和原归属。
- 客户端取消不记录下游失败，也不改变已决定的归属。

## 7. 实例选择与容错协作

### 7.1 正常选择

- 先决定基线或候选归属，再在该版本实例集合内执行现有平滑加权负载均衡。
- 实例权重只在当前版本集合内生效。基线与候选的实例数量和权重不能改变配置的灰度比例。
- 不同版本、不同协议的选择状态不能互相污染：
  - 候选实例的平滑加权轮询状态不能推进基线实例状态；
  - HTTP 与 Dubbo 实例即使服务名相同，也不能共享错误的选择状态；
  - 非灰度路由的现有选择行为不能因灰度实现被无意改变。
- 恢复探测只在当前归属版本内进行。候选实例到期探测不能占用基线请求的探测机会，反之亦然。
- 已尝试实例排除、实例摘除、恢复探测单飞和健康状态记录继续按实例执行。

### 7.2 候选无可用实例

候选归属请求在以下情况下视为候选不可用：

- 没有候选版本实例；
- 候选实例全部不健康、被禁用、协议不匹配或版本元数据非法；
- 候选实例全部被本地摘除且没有可领取的恢复探测；
- 重试时候选实例已全部尝试或排除。

处理规则：

- `fallback=BASELINE`：
  - 允许该逻辑请求改走基线版本；
  - 一旦回退，后续重试继续留在基线，不再返回候选；
  - 必须记录回退指标和访问日志字段，避免把候选故障伪装成正常基线流量；
  - 如果基线也无可用实例，返回现有 `503 SERVICE_UNAVAILABLE`。
- `fallback=FAIL`：
  - 不改走基线；
  - 返回现有 `503 SERVICE_UNAVAILABLE`；
  - 不把无实例记录为下游实例失败或熔断失败。
- 基线归属请求无基线实例时，不自动溢出到候选版本。候选是未完全验证版本，不能在基线故障时被动承接全部流量。
- 候选请求已经实际调用候选实例并收到失败后，重试仍留在候选；只有候选集合耗尽且策略允许时才回退基线。回退尝试仍受总超时、重试次数、幂等限制和熔断规则约束，不能额外增加重试预算。

### 7.3 熔断与健康

- 路由级熔断继续按逻辑请求记录一次结果，不因灰度归属拆成两套熔断器。
- 无可用实例不计熔断失败，保持现有语义。
- 实例连接失败、超时和 5xx 继续记录到实际被调用实例的健康状态。
- 候选故障不能摘除基线实例，基线故障不能摘除候选实例。
- 灰度比例调整不重置实例健康、摘除或熔断状态。

## 8. 配置热更新与配置中心

- 灰度策略属于完整配置快照。YAML 静态配置、Nacos JSON 和配置中心规范化 JSON 必须语义一致。
- 发布新比例时，配置中心仍按既有版本、期望修订号、Outbox、CAS 和回滚流程工作；本任务不新增中心专用发布通道。
- 网关收到新配置后：
  - 校验通过才原子发布新快照；
  - 校验失败保留旧快照和旧灰度比例；
  - 新请求使用新比例；
  - 在途请求保持旧归属；
  - 服务目录实例列表不因配置比例变化被清空。
- 回滚到旧配置版本后，新请求恢复旧比例和旧版本映射。
- 配置快照接口可以展示灰度摘要：基线版本、候选版本、候选基点、分流键类型和回退策略；不得展示请求头值、API Key ID、owner 或分桶结果。

## 9. 可观测性

### 9.1 访问日志

灰度路由的访问日志至少增加低基数字段：

- `grayCohort=baseline|candidate|none`
- `grayVersion=<最后实际派发版本或 ->`
- `grayFallback=true|false`

要求：

- 非灰度路由使用 `none`、`-`、`false` 或等价固定值，保持日志字段稳定；
- 新增灰度字段不记录原始分流键、请求头值、API Key、owner 或完整哈希。既有认证字段遵循 §16.2 方案 A。
- 回退到基线时，归属仍能看出原候选意图，并通过 `grayFallback=true` 区分；
- 日志字段顺序和解析兼容性要有测试，不能破坏 ArgusTriage 后续日志聚合。

### 9.2 指标

- 请求指标增加低基数灰度维度，至少能按路由区分基线、候选和回退结果。
- 标签值只能来自配置中的基线/候选版本或固定枚举，不能使用请求头值、API Key ID、owner、实例 ID 或原始路径。
- 路由删除或灰度版本改名后，旧指标序列不能继续冒充当前状态；沿用现有指标生命周期和墓碑规则。
- 指标记录失败不能改变业务响应。
- 至少能回答：
  - 候选实际承接了多少请求；
  - 候选与基线的成功率、5xx 和延迟差异；
  - 多少候选请求因无可用实例回退基线；
  - 比例调整后流量是否按预期变化。

具体指标名应在实施时与现有指标契约对齐，并在 `docs/observability.md` 中冻结。不能为了灰度新增高基数标签或第二套不一致的请求计数。

## 10. Demo 与部署示例

- demo 服务通过既有 SDK 注解版本或环境变量声明服务版本，不手工拼装 Nacos 元数据。
- 建议增加 `DEMO_SERVICE_VERSION` 环境变量，缺省为 `v1`；Compose 中两个 demo 实例可分别配置为 `v1`、`v2`，用于后续真实演练。
- 示例配置增加一条灰度路由，默认候选比例应保守，例如 10% 或更低；不能让示例配置在未说明的情况下把全部流量切到候选。
- 文档说明如何通过配置中心逐步调整比例、观察指标、回退和回滚。
- 本任务只更新部署文件和操作说明，不实际启动 Compose、不发布 Nacos 配置、不注册实例。

## 11. 结构影响

- `gateway-model`：新增灰度策略契约和共享校验，不依赖基础设施。
- `gateway-core`：
  - 服务目录保留实例版本并按协议、版本过滤；
  - 请求上下文保存一次决定的灰度归属；
  - 目标解析或独立的灰度决策组件负责分桶和回退，不把哈希、请求头解析和实例选择全部塞进熔断编排器；
  - `GatewayConfigStore` 只发布完整快照，不新增灰度流量决策职责。
- `gateway-center`：只通过共享契约校验和规范化灰度配置，不直接参与请求分流。
- `gateway-sdk`：原则上不改注册协议；如 demo 需要版本环境变量，只在 demo 配置中接入既有注解版本。
- 不新增通用规则引擎、表达式语言、反射扫描或事件总线。
- 建议拆成三个逻辑提交：
  1. `feat(model): 增加灰度路由策略与共享校验`
  2. `feat(core): 实现稳定分桶与版本实例选择`
  3. `docs(gray): 同步灰度配置、观测与部署说明`
- 每个提交应能独立编译并通过相关测试。

### 11.1 复评修订的结构影响

- `ServiceDirectory.Entry` 仍拥有每个服务的实例、健康状态与轮询分数。普通路由与灰度路由分别保留分数，灰度路由按精确版本和协议过滤。分数随当前实例增删，不按路由、历史版本或比例累积。两类选择共用原有健康状态和探测单飞约束。
- `GrayRoutingFilter` 只写归属，`UpstreamTargetResolver` 提供选择结果，`ResilientUpstreamExecutor` 在已有派发确认点写实际版本和回退标记，沿用尝试结束后的锁外指标记录。`GatewayRequest` 保留请求头的字节映射方式，仅对指定分流头严格解码 UTF-8。保持方案 A 的既有身份字段和指标名，尝试计数器增加固定布尔标签 `initial` 和 `http_5xx`。沿用原有目录锁、监听器、生命周期和外部客户端，配置中心仅增加本地集成测试。

## 12. 测试要求

### 12.1 配置与模型

- YAML 与 JSON 都能解析完整灰度策略；
- 缺省 `fallback` 与显式 `BASELINE` 规范化结果一致；
- 比例边界 `0`、`1`、`9999`、`10000` 合法，负数和 `10001` 非法；
- 基线与候选相同、版本非法、未知字段、重复字段、错误类型被拒绝；
- 静态目标配置灰度被拒绝；
- 未启用服务发现时灰度配置被拒绝；
- `API_KEY_ID` / `OWNER` 与 `auth-policy=NONE` 组合被拒绝；
- `HEADER` 缺少 `header-name`、其他分流键携带 `header-name` 被拒绝；
- 配置中心草稿、发布复核和回滚使用同一校验结果。

### 12.2 分桶

- 固定测试向量锁定哈希算法和桶号；
- 同一路由、同一分流键多次计算结果一致；
- 不同路由 ID 的分桶相互独立；
- 比例从低到高时，原候选集合是新候选集合的子集；
- 比例为 0 时无候选，比例为 10000 时全部候选；
- 大量合成键的候选占比接近配置比例，但不能用随机测试或宽松断言代替确定性测试向量；
- 缺失或非法分流键稳定进入基线；
- 原始分流键不出现在日志、指标和错误响应中。

### 12.3 实例选择与容错

- 基线请求只选择基线实例，候选请求只选择候选实例；
- 未声明版本实例不参与灰度选择，但仍可参与非灰度路由；
- HTTP / Dubbo 协议过滤与版本过滤同时生效；
- 版本内权重分布符合平滑加权负载均衡，跨版本状态不互相污染；
- 重试不跨版本，已尝试实例继续被排除；
- 恢复探测只发生在当前归属版本；
- 候选无实例且 `fallback=BASELINE` 时回退并记录；
- 候选无实例且 `fallback=FAIL` 时返回 503；
- 基线无实例时不溢出候选；
- 候选调用失败后先在候选内重试，集合耗尽后才按策略回退；
- 回退不增加总重试次数和总超时预算；
- 实例版本变化后健康状态不错误继承；
- 配置热更新后新请求使用新比例，在途请求保持旧归属；
- 无效灰度配置更新失败时旧快照继续生效。

### 12.4 可观测性与部署静态检查

- 访问日志包含灰度归属、版本和回退字段，且不含原始分流键；
- 指标能区分基线、候选和回退，标签基数有界；
- 配置快照只展示灰度摘要，不展示分流键值；
- demo 版本环境变量和示例灰度配置有静态测试；
- 文档明确真实演练未执行。

自动化测试不得依赖真实 Nacos、Redis、PostgreSQL、Docker、固定外部端口或公网。并发与热更新测试使用确定性快照、latch 或可控假目录，不用任意 `sleep` 猜测时序。

## 13. 验收标准

满足以下条件后，012 才可按“代码与本地集成测试完成”关闭：

- 灰度策略在 YAML、Nacos JSON 和配置中心中语义一致，严格校验和规范化摘要稳定；
- 实例版本元数据被正确读取、校验和隔离；
- API Key ID、owner、请求头三种分流键均可稳定分桶；
- 比例扩量单调，不让已有候选分流键无故跳回基线；
- 每个逻辑请求只决定一次归属，重试不跨版本；
- 基线、候选、未声明版本和协议过滤边界正确；
- 候选不可用时严格按 `BASELINE` / `FAIL` 策略处理，基线故障不溢出候选；
- 负载均衡、恢复探测、熔断、实例摘除和配置热更新语义不回归；
- 日志、指标和配置快照能区分灰度流量且不泄漏原始分流键；
- demo 与部署示例能表达 `v1` / `v2` 灰度，但未实际执行真实演练；
- 全量 `mvn test` 通过，并记录各模块测试数、全仓总数、失败数、错误数和跳过数，模块汇总与总数能相加核对；
- `git diff --check` 通过；
- README、roadmap、架构、配置参考、观测和部署文档同步更新；
- 文档如实说明真实 Compose / Nacos 灰度演练未执行。

## 14. 后续真实演练边界

真实演练需用户当次明确批准，至少应覆盖：

1. 两个 demo 实例分别注册为 `v1`、`v2`；
2. 通过配置中心发布 0%、10%、50%、100% 候选比例；
3. 同一 API Key 或请求头在比例不变时稳定进入同一版本；
4. 提高比例时已有候选用户不跳回基线；
5. 停止候选实例后验证回退或失败策略；
6. 观察基线、候选、回退指标和访问日志；
7. 回滚配置后新请求恢复旧比例；
8. 记录源码提交、环境、命令、结果和未覆盖项。

未执行前，012 只能描述为代码与本地集成测试完成，不能宣称真实灰度发布已验证。

## 15. 实施交接

实施前先列出拟创建和修改的文件，确认后再开始。实施完成后提交并推送，评审时需要提供：

- 提交列表和每个提交的职责；
- 修改文件清单；
- 新增或修改的测试名称；
- 各模块 Surefire 汇总与全仓总数；
- `git diff --check` 结果；
- 是否执行真实 Compose / Nacos 灰度演练。未执行时必须明确写未执行。

## 16. 验收结果（2026-12-11）

状态：代码与本地自动化测试完成；真实 Compose / Nacos 灰度演练未执行，不能视为真实部署已验证。按项目规则未提交、未推送 Git。

### 16.1 自动化测试

执行 `mvn test`，全仓通过：

| 模块 | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| `gateway-model` | 234 | 0 | 0 | 0 |
| `gateway-core` | 953 | 0 | 0 | 0 |
| `gateway-center` | 85 | 0 | 0 | 0 |
| `gateway-sdk` | 98 | 0 | 0 | 0 |
| `demo-provider` | 25 | 0 | 0 | 0 |
| **合计** | **1395** | **0** | **0** | **0** |

`git diff --check` 通过。

新增或扩展的关键测试：

- `GrayPolicyTest`、`GrayBucketTest`（固定哈希向量与单调扩量）、`GrayRoutingFilterTest`（缺失/空/多值/超长/控制字符、身份键、0/10000 边界）；
- `UpstreamTargetResolverTest`（HTTP/Dubbo 版本过滤、协议优先、候选回退、基线不溢出、FAIL）；
- `GrayRoutingResilienceTest`（同轮预算内回退、候选失败不跨版本、FAIL/基线不可用 503）；
- `InstanceHealthTest`（版本变化退休健康、版本变化重置该实例轮询分数、同 ID 不双版本）；
- `NacosServiceDiscoveryClientTest`（只读取保留元数据键、非法版本隔离、非灰度兼容）；
- `GatewayConfigJsonCodecTest`、`GatewayConfigValidatorTest`、`GatewayRouteYamlValidatorTest`、`GatewayPropertiesTest`、`GatewayConfigOriginTest`（严格解析、共享校验、静态目标/能力门禁、摘要）；
- `AccessLogFilterTest`、`MicrometerGatewayMetricsTest`、`ConfigSnapshotEndpointTest`、`DeploymentFilesTest`（日志/指标/快照/部署静态契约）。

### 16.2 与任务正文的约定

- 访问日志采用方案 A：保留既有 `apiKeyId`、`owner` 字段和值，仅追加 `grayCohort`、`grayVersion`、`grayFallback`；不新增任何原始分流键或完整哈希字段。
- `HEADER` 分流值上限取 `1024` 个 UTF-8 字节；同名多值、缺失、空值和控制字符均归基线。
- 配置快照只返回基线/候选版本、候选基点、分流键类型和回退策略，不返回请求头名/值、API Key ID、owner 或分桶结果。
- 示例 `demo-http` 灰度为 1000 基点（10%）、`API_KEY_ID`、`BASELINE` 回退；Compose 的 A/B demo 分别设置 `DEMO_SERVICE_VERSION=v1` / `v2`。

### 16.3 未执行项

- 真实 Compose 启动、Nacos 配置发布、两个 demo 实例的 `v1`/`v2` 注册与 0%/10%/50%/100% 灰度演练；
- 通过真实配置中心发布、回滚灰度比例并观察网关热更新；
- 真实停止候选实例后的回退/失败策略演练；
- 性能、容量、长稳和跨实例指标聚合验证。

上述项目需用户当次明确批准后按 §14 执行。

## 17. 复评与验收（2026-12-12）

**结论**　代码与本地集成测试完成。§16 保留初次验收结果。真实 Compose / Nacos 灰度演练未执行，§16.3 所列真实环境和性能验证仍未覆盖。

交接分支为 `feat/task-012-gray-routing`，基线为 `e4ad267`。提交按以下职责组织。

1. `34c032d` 新增共享灰度策略、配置校验与配置中心集成测试。
2. `2847f5c` 实现网关分流、版本选择、预算内回退和观测，包含配套测试与双版本部署示例。Java 接口迁移说明见该提交的 `BREAKING CHANGE` 页脚。
3. `docs(docs): 补充灰度路由配置、观测与验收记录` 同步架构、操作说明及本任务的复评结果。

### 17.1 复评修订

| 检查项 | 复评结果与证据 |
|---|---|
| 轮询与服务发现 | 修复前，交错选择时普通路由首个实例应为 `a`，实际为 `b`。现已隔离分数，协议族变化时重置分数，候选和回退在同一目录临界区内选择。`UpstreamTargetResolverTest` 验证两组加权序列、目录刷新和跨池恢复探测。 |
| 归属与实际调用 | 修复前，未选择实例时已记录 `v2`。现在由传输层开始调用时确认实际版本及回退，排队被拒不记回退。基线重试没有新实例时保留最后上游错误。按灰度策略返回无实例 503 时不计路由熔断失败，保留真实尝试的实例健康记录。 |
| 在途请求 | `GrayRoutingResilienceTest` 用未完成的 Future 和可控时钟验证新请求改走基线、旧请求先重试其他候选再回退，6 秒总预算消耗 750 毫秒后只剩 5250 毫秒。回退后重新出现的候选不会被再次选中。 |
| 配置闭环 | `GatewayConfigUpdaterTest` 覆盖解析拒绝、整份校验拒绝、合法扩量及旧映射恢复。`CenterApiIntegrationTest` 使用本地数据库和模拟远端，验证草稿、发布及回滚拒绝同一非法策略，并验证 10% → 50% → 10% 的规范化内容和 Outbox 发布。 |
| 分流输入 | 共享模型拒绝会公开回显的 `X-Trace-Id`。`GrayPolicyTest` 补齐 1 和 9999 基点。`GatewayHttpHandlerTest` 通过 Netty 内存通道验证 1024 与 1025 字节的多字节请求头、日志和错误响应。`InstanceHealthTest` 验证适配器不能把非法版本标为有效。 |
| 指标与演练 | `RequestMetricsIntegrationTest` 验证鉴权拒绝不分桶、候选 503、候选超时与基线成功的完整计数。尝试计数器的 `initial`、`http_5xx` 分别标记第一次派发和真实 5xx。演练说明要求先确认候选命中，再停候选实例。 |

### 17.2 全仓验收

在仓库根目录执行 `mvn test`，结果为 `BUILD SUCCESS`。Maven 汇总与 Surefire XML 统计相符，较初验新增 15 个用例。

| 模块 | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| `gateway-model` | 236 | 0 | 0 | 0 |
| `gateway-core` | 964 | 0 | 0 | 0 |
| `gateway-center` | 87 | 0 | 0 | 0 |
| `gateway-sdk` | 98 | 0 | 0 | 0 |
| `demo-provider` | 25 | 0 | 0 | 0 |
| **合计** | **1410** | **0** | **0** | **0** |

`git diff --check` 通过。另检查 13 个未跟踪的新文件，均无行尾空白且保留文件末尾换行。

### 17.3 任务 012 工作区文件清单

相对任务开始前的 Git 基线，共 70 个文件，含 57 个已跟踪修改和 13 个新增文件。Java 文件按类名列出。

- `gateway-model` 生产代码包括 `GrayPolicy`、`GrayKey`、`GrayFallback`、`Route`、`GatewayConfigJsonCodec`、`GatewayConfigValidator`。测试包括 `GrayPolicyTest`、`GatewayConfigJsonCodecTest`、`GatewayConfigValidatorTest`。
- `gateway-core` 配置及入口包括 `GatewayConfigOrigin`、`GatewayConfiguration`、`GatewayProperties`、`RouteYamlNodeValidator`、`RouteYamlSchema`、`GatewayHttpHandler`、`GatewayRequest`、`GatewayRequestProcessor`、`RequestContext`。
- `gateway-core` 分流、目录及调用包括 `GrayBucket`、`GrayCohort`、`GrayReason`、`GrayRoutingFilter`、`InstanceKey`、`ServiceDirectory`、`ServiceVersionStatus`、`SmoothWeightedRoundRobin`、`UpstreamInstance`、`NacosServiceDiscoveryClient`、`ResilientUpstreamExecutor`、`UpstreamResolution`、`UpstreamTargetResolver`。
- `gateway-core` 观测包括 `AccessLogFilter`、`ConfigSnapshotEndpoint`、`GatewayMetrics`、`MetricLabels`、`MetricsContract`、`MicrometerGatewayMetrics`、`RequestMetricsRecorder`。
- `gateway-core` 测试包括 `GatewayConfigOriginTest`、`GatewayConfigUpdaterTest`、`GatewayPropertiesTest`、`GatewayRouteYamlValidatorTest`、`GatewayHttpHandlerTest`、`GatewayRequestProcessorTest`、`GrayBucketTest`、`GrayRoutingFilterTest`、`InstanceHealthTest`、`NacosServiceDiscoveryClientTest`、`DubboGovernanceTest`、`GrayRoutingResilienceTest`、`UpstreamTargetResolverTest`、`AccessLogFilterTest`、`ConfigSnapshotEndpointTest`、`ManagementConfigurationTest`、`GatewayMetricsContractTest`、`MicrometerGatewayMetricsTest`、`RequestMetricsIntegrationTest`、`DeploymentFilesTest`。
- `gateway-center` 仅修改 `CenterApiIntegrationTest`。`demo-provider` 修改 `DemoEchoServiceImpl`、`EchoController`。`gateway-sdk` 无改动。
- 部署和文档包括 `deploy/docker-compose.yml`、`deploy/nacos/argusgate-gateway.json`、`deploy/README.md`、`README.md`、`docs/architecture.md`、`docs/config-reference.md`、`docs/observability.md`、`docs/roadmap.md`、`docs/tasks/012-gray-routing.md`。
