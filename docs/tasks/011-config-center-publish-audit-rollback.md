# 任务 011：配置中心发布、审计、历史版本与回滚

## 1. 背景与目标

任务 001～010 已完成。`gateway-core` 已能从 Nacos 读取一份完整 JSON 配置，严格校验后原子发布为进程内快照；非法更新保留旧快照。`gateway-center` 目前只有 Spring Boot 启动类和端口 `8081`，尚无配置管理能力。当前发布仍依赖人工在 Nacos 控制台或脚本中修改 `argusgate-gateway.json`，缺少发布前校验、版本历史、并发保护、审计和可控回滚。

本任务实现独立的配置管理上下文：

1. 管理员通过受保护的 HTTP API 创建不可变配置草稿版本；
2. 草稿在发布前使用与网关相同的严格 JSON 解析和整份配置校验；
3. 发布通过 PostgreSQL 事务、乐观并发控制和 Outbox 记录期望版本，再由发布工作器写入 Nacos；
4. 写入已有 Nacos 配置时使用 CAS，防止人工修改或另一个发布者静默覆盖；
5. 每次创建、发布、回滚、导入和失败尝试都留下不可变审计记录；
6. 回滚不修改历史，而是复制目标版本内容创建一个新版本并走同一发布流水线；
7. 能查询版本列表、版本详情、当前期望版本、发布状态和审计记录；
8. 本地 Compose 增加 `gateway-center` 与 PostgreSQL，但真实容器和 Nacos 发布演练仍需当次明确授权。

完成后，`gateway-center` 是配置的期望状态与历史所有者，Nacos 是向网关分发完整配置的通道，`gateway-core` 仍是运行时快照所有者。三者不互相调用内部类。

## 2. 明确不做

- 不做管理端前端、用户注册、登录页面、OAuth、RBAC、多租户或审批流；
- 不做灰度路由、按实例发布、配置差异合并或增量补丁；每次仍发布完整配置；
- 不做 LLM 配额、模型路由或任务 013 的配置字段；
- 不把配置中心放进请求转发热路径，不让 `gateway-core` 依赖 `gateway-center`；
- 不轮询网关 `/actuator/configsnapshot` 来宣称所有实例已应用；本任务的“发布成功”只表示 Nacos 已接受并可回读目标内容；
- 不自动接管或覆盖已有的、来源不明的手工 Nacos 配置；首次接入必须显式导入或显式处理冲突；
- 不删除历史版本，不提供修改已创建版本内容的 API；
- 不把 API Key 明文引入中心；配置仍只保存现有 `key-hash`；
- 不引入 Spring Cloud、Spring Cloud Alibaba、Kubernetes、消息队列或分布式锁服务；
- 不在自动化测试中连接真实 Nacos、PostgreSQL、Docker、固定外部端口或公网；
- 未经用户当次明确批准，不启动真实 Compose、不向真实 Nacos 发布配置、不导入现有配置。

## 3. 总体设计

```text
管理员
  -> gateway-center 管理 API（Bearer 管理令牌）
  -> 严格解析 + 整份校验 + 规范化 JSON
  -> PostgreSQL
       config_version（不可变内容与摘要）
       publication_state（当前期望版本，单行）
       publish_outbox（待发布任务）
       audit_event（追加式审计）
  -> 发布工作器
  -> Nacos ConfigService.publishConfigCas(...)
  -> Nacos argusgate-gateway.json
  -> gateway-core 监听、校验、原子替换运行时快照
```

### 3.1 所有权

- `gateway-model`：跨上下文共享的完整配置契约、严格 JSON 编解码和纯整份校验规则；
- `gateway-center`：草稿、版本、发布期望、审计、Outbox、管理 API 和 Nacos 发布适配；
- `gateway-core`：继续拥有运行时快照编译、服务目录协调、指标和请求处理；只消费 Nacos 配置；
- PostgreSQL：版本、当前期望、审计和 Outbox 的持久化事实来源；
- Nacos：当前已分发内容的事实来源，但不是历史和审计的事实来源。

### 3.2 期望状态与实际状态

必须在 API、日志和文档中区分：

- **期望版本**：PostgreSQL `publication_state` 指向的版本；
- **Nacos 已确认版本**：发布工作器写入成功并回读摘要一致的版本；
- **网关已应用版本**：某个 `gateway-core` 进程实际加载的快照，本任务不采集。

发布请求被接受只表示期望状态和 Outbox 已持久化，不等于 Nacos 已更新，更不等于所有网关实例已应用。API 必须返回发布状态，不能用一个布尔值混淆三者。

## 4. 共享配置契约下沉到 gateway-model

当前严格 JSON 解析器位于 `gateway-core`，整份校验位于 `GatewayConfigCompiler`。`gateway-center` 不能依赖 `gateway-core`，也不能复制第二套校验规则。

### 4.1 移动与拆分

将纯配置契约能力下沉到 `gateway-model`，建议包结构：

```text
com.pppp.argusgate.model.config
  GatewayConfigCandidate
  GatewayConfigCapabilities
  GatewayConfigValidator
  GatewayConfigJsonCodec
  GatewayConfigDocument
```

命名可按现有代码风格微调，但职责必须清楚：

- `GatewayConfigJsonCodec.parse(String)`：严格解析现有 `schemaVersion=1` JSON，拒绝未知/重复字段、尾随内容、错误类型和超限内容；
- `GatewayConfigJsonCodec.write(GatewayConfigCandidate)`：输出确定性规范 JSON；
- `GatewayConfigValidator.validate(candidate, capabilities)`：执行整份规则，包括路由非空、路由 ID 唯一、路径与方法重叠、受保护路由必须有 Key、Key ID/哈希唯一、权限引用存在，以及能力门禁；
- `GatewayConfigDocument`：不可变规范内容、SHA-256 摘要、Nacos CAS 所需 MD5、路由数和 Key 数；`toString()` 不得输出完整内容。

`gateway-core` 的 `GatewayConfigCompiler` 改为先调用共享校验器，再构建 `RouteTable`、`ApiKeyAuthenticator` 和运行时快照。不得保留一份中心专用、核心专用的重复整份校验逻辑。

### 4.2 依赖边界

- `gateway-model` 只可新增 Jackson Core，用于流式严格解析和规范输出；
- 不引入 Spring、Nacos、Netty、Redis、Dubbo 或 Jackson Databind 到 `gateway-model`；
- `gateway-center` 依赖 `gateway-model`，不依赖 `gateway-core`、`gateway-sdk`；
- `gateway-core` 继续依赖 `gateway-model`，不依赖 `gateway-center`；
- Nacos 类型只出现在 `gateway-center` 的发布适配层和 `gateway-core` 现有配置适配层。

### 4.3 规范 JSON

创建草稿时先解析为 `GatewayConfigCandidate`，再输出规范 JSON 并保存规范内容。规范化规则必须确定且可测试：

- 顶层字段顺序固定为 `schemaVersion`、`routes`、`api-keys`；
- 路由按 `route-id` 排序，API Key 按 `key-id` 排序；
- 方法、允许路由等集合按字典序输出；
- 对象字段顺序固定，省略与显式默认值归一为同一种表示；
- 数字、布尔和字符串使用标准 JSON 编码，UTF-8 输出；
- 规范内容重新解析后必须得到与原候选语义等价的候选；
- 相同语义、仅空白或字段顺序不同的输入产生相同规范内容和 SHA-256；
- 规范内容仍不得超过现有 1 MiB 上限。

不得通过字符串拼接手工转义 JSON。序列化失败不得保存草稿。

### 4.4 能力门禁

中心校验需要知道目标网关启用了哪些能力：

```yaml
argusgate:
  center:
    gateway-capabilities:
      service-discovery: true
      dubbo: true
      rate-limit: true
```

- 通过 Nacos 发布 `lb://` 或 Dubbo 路由时，服务发现必须为真；
- Dubbo 路由要求 `dubbo=true`；
- 带限流策略的路由要求 `rate-limit=true`；
- 默认值与当前 Compose 目标一致，但文档必须说明它必须与实际网关启动配置一致；
- 能力不匹配在创建草稿和发布前都拒绝，不能等网关收到后才失败；
- 发布前重新校验已保存内容，防止能力配置变化后发布旧草稿。

## 5. gateway-center 配置

建议配置前缀为 `argusgate.center`：

```yaml
argusgate:
  center:
    admin-token-hash: ${ARGUSGATE_CENTER_ADMIN_TOKEN_HASH:}
    actor: admin
    nacos:
      server-addr: ${NACOS_SERVER_ADDR:127.0.0.1:8848}
      namespace: ${NACOS_NAMESPACE:public}
      username: ${NACOS_USERNAME:}
      password: ${NACOS_PASSWORD:}
      data-id: argusgate-gateway.json
      group: ARGUSGATE
      timeout: 5s
    publish:
      poll-interval: 1s
      lease-duration: 30s
      max-attempts: 8
      initial-backoff: 1s
      max-backoff: 30s
    gateway-capabilities:
      service-discovery: true
      dubbo: true
      rate-limit: true

spring:
  datasource:
    url: ${ARGUSGATE_CENTER_DB_URL:jdbc:postgresql://127.0.0.1:5432/argusgate_center}
    username: ${ARGUSGATE_CENTER_DB_USERNAME:}
    password: ${ARGUSGATE_CENTER_DB_PASSWORD:}
```

规则：

- 管理令牌只保存 SHA-256 小写十六进制哈希，不提供默认令牌或默认哈希；
- 令牌哈希、数据库用户名/密码、Nacos 用户名/密码缺失时启动失败；
- `actor` 是审计主体标识，长度和字符集受限，不接受请求头伪造主体；
- Nacos 地址、命名空间、Data ID、分组和超时沿用现有严格校验思路；
- 发布轮询、租约、退避和最大尝试次数必须有明确上下界；
- 所有密码、令牌和完整连接串不得出现在日志、异常、审计详情或 `toString()`；
- 中心默认监听 `8081`。端口分离不是鉴权，管理 API 仍必须校验令牌；
- 健康端点如需暴露，只允许无敏感详情的 liveness/readiness；不得暴露 Actuator 环境、Bean、日志级别等端点。

## 6. 持久化模型

使用 PostgreSQL、Spring JDBC 和 Flyway。迁移脚本进入仓库，应用启动时自动迁移；测试使用隔离的内存或嵌入式数据库验证仓储行为，不依赖真实 PostgreSQL。

至少包含四张表。

### 6.1 `config_version`

不可变版本内容：

| 字段 | 说明 |
|---|---|
| `id` | UUID 或数据库生成的不透明 ID |
| `version_number` | 单调递增的人类可读版本号，唯一 |
| `content` | 规范 JSON 全文 |
| `content_sha256` | 规范内容 SHA-256，唯一索引可用于去重查询但不强制内容全局唯一 |
| `content_md5` | Nacos CAS 使用的 MD5 |
| `route_count` / `api_key_count` | 安全摘要 |
| `source_version_id` | 回滚或导入来源，可空 |
| `change_reason` | 管理员填写的变更原因，长度受限 |
| `created_by` | 审计主体 |
| `created_at` | 带时区时间 |

版本一旦创建不得更新内容、摘要、来源或原因。回滚复制内容并创建新行。

### 6.2 `publication_state`

单行当前期望状态：

| 字段 | 说明 |
|---|---|
| `id` | 固定单例键 |
| `desired_version_id` | 当前期望版本，可空表示尚未接管 |
| `confirmed_version_id` | 最近一次 Nacos 回读确认版本，可空 |
| `state_revision` | 每次期望变更递增的乐观并发修订号 |
| `updated_by` / `updated_at` | 最近变更主体与时间 |

发布事务必须锁定该行或使用等价的原子比较更新。两个并发发布只能有一个基于同一 `expectedRevision` 成功。

### 6.3 `publish_outbox`

每个发布期望对应一条可恢复任务：

| 字段 | 说明 |
|---|---|
| `id` | 任务 ID |
| `version_id` | 目标版本 |
| `previous_confirmed_version_id` | 发布开始时期望覆盖的已确认版本，可空 |
| `status` | `PENDING`、`PUBLISHING`、`PUBLISHED`、`FAILED`、`CONFLICT` |
| `attempt_count` | 已尝试次数 |
| `next_attempt_at` | 下次可尝试时间 |
| `lease_owner` / `lease_until` | 工作器租约 |
| `last_error_code` | 安全错误分类，不保存外部异常原文 |
| `created_at` / `updated_at` / `completed_at` | 时间 |

同一时刻只允许一个未完成发布任务成为当前期望的执行者。旧任务被新期望取代时必须明确标记或在领取时因版本不再是当前期望而停止，不能迟到覆盖新版本。

### 6.4 `audit_event`

追加式审计：

| 字段 | 说明 |
|---|---|
| `id` | 事件 ID |
| `occurred_at` | 时间 |
| `actor` | 主体 |
| `action` | `CREATE_DRAFT`、`VALIDATE`、`PUBLISH_REQUESTED`、`PUBLISH_SUCCEEDED`、`PUBLISH_FAILED`、`ROLLBACK_REQUESTED`、`IMPORT_CURRENT` 等 |
| `version_id` / `source_version_id` | 相关版本，可空 |
| `result` | `SUCCEEDED`、`REJECTED`、`FAILED`、`CONFLICT` |
| `request_id` | 请求追踪 ID |
| `detail_code` | 安全分类或字段路径，不保存配置全文、Key 哈希和凭据 |

审计表只追加，不提供更新或删除 API。认证失败只记录安全事件分类和请求 ID，不记录提交的令牌。

### 6.5 幂等记录

创建草稿、发布、回滚和导入接口支持 `Idempotency-Key`：

- 同一主体、同一接口、同一幂等键和相同请求摘要返回原结果；
- 同一幂等键对应不同请求摘要返回 `409`；
- 幂等记录与业务变更在同一数据库事务提交；
- 幂等键长度和字符集受限，不把原始键写入普通日志。

可以使用独立 `idempotency_record` 表，或在相应业务表保存请求摘要与结果引用；不得只靠进程内缓存。

## 7. 管理 API

所有 `/api/v1/**` 接口要求：

```http
Authorization: Bearer <admin-token>
```

令牌先计算 SHA-256，再与配置哈希做常量时间比较。缺失、格式错误或不匹配统一返回 `401`，不区分原因。请求体大小不得超过 1 MiB 加上明确的管理字段余量；超限返回 `413`。

错误响应统一为安全结构，例如：

```json
{
  "code": "CONFIG_VALIDATION_FAILED",
  "message": "configuration validation failed",
  "requestId": "...",
  "field": "$.routes[0].upstream-uri"
}
```

不得回显完整配置、Key 哈希、令牌、数据库或 Nacos 异常原文。

### 7.1 创建草稿

```http
POST /api/v1/config-versions
Idempotency-Key: ...
Content-Type: application/json

{
  "changeReason": "add demo route",
  "configuration": { "schemaVersion": 1, "routes": [], "api-keys": [] }
}
```

- `configuration` 必须是完整现有配置对象；
- 严格解析、整份校验和规范化成功后才保存；
- 返回 `201`、版本 ID、版本号、摘要、路由/Key 数量和创建时间；
- 列表和创建响应不返回配置全文；
- 非法配置返回 `400`，不创建版本，但记录安全审计事件；
- 与当前期望内容完全相同仍可创建草稿，发布时按无变化处理并明确返回状态。

### 7.2 查询版本

```http
GET /api/v1/config-versions?page=0&size=20
GET /api/v1/config-versions/{versionId}
GET /api/v1/config-versions/{versionId}/content
```

- 列表按版本号倒序，分页大小有上限；
- 详情返回摘要、来源、原因、创建主体、时间和发布状态；
- 只有单独的 `/content` 接口在管理员鉴权后返回规范配置全文；
- 不存在的版本返回 `404`；
- 列表不得包含配置全文或 Key 哈希。

### 7.3 校验已有版本

```http
POST /api/v1/config-versions/{versionId}/validate
```

按当前中心能力配置重新解析和整份校验，返回摘要与校验结果，不改变期望状态，不写 Nacos。校验失败返回安全字段路径并写审计。

### 7.4 发布版本

```http
POST /api/v1/config-versions/{versionId}/publish
Idempotency-Key: ...

{
  "expectedRevision": 12,
  "changeReason": "release demo route"
}
```

- `expectedRevision` 必须等于当前 `publication_state.state_revision`，否则返回 `409`；
- 发布前重新校验版本内容；
- 数据库事务内更新期望版本、递增修订号、创建 Outbox 和审计事件；
- 返回 `202 Accepted`、目标版本、修订号和发布任务状态；
- 不在 HTTP 请求线程内直接等待 Nacos 发布完成；
- 重复发布当前已确认且内容一致的版本返回明确的无变化结果，不创建重复 Outbox；
- 已有未完成发布时，新的发布仍须通过期望修订号并发控制；旧任务不得在新期望提交后覆盖 Nacos。

### 7.5 回滚

```http
POST /api/v1/config-versions/{versionId}/rollback
Idempotency-Key: ...

{
  "expectedRevision": 13,
  "changeReason": "rollback bad route"
}
```

- 目标版本可以是任意历史版本；
- 事务内复制目标规范内容创建新版本，`source_version_id` 指向目标；
- 新版本成为期望版本并创建 Outbox；
- 返回新版本 ID 和发布状态；
- 不把 `publication_state` 直接指回旧版本，不修改或删除中间历史；
- 回滚内容发布前仍按当前能力重新校验。

### 7.6 当前状态与审计

```http
GET /api/v1/publication
GET /api/v1/audit-events?page=0&size=20
```

当前状态至少返回：

- 期望版本 ID、版本号和摘要；
- Nacos 已确认版本 ID、版本号和摘要；
- `stateRevision`；
- 当前发布任务状态、尝试次数和安全错误分类；
- 最近更新主体和时间。

审计列表按时间倒序分页，不返回配置全文、令牌或外部异常原文。

### 7.7 导入当前 Nacos 配置

```http
POST /api/v1/publication/import-current
Idempotency-Key: ...

{
  "changeReason": "adopt existing gateway configuration"
}
```

仅当中心尚无期望版本时允许：

1. 从 Nacos 读取当前完整配置；
2. 严格解析、整份校验和规范化；
3. 创建基线版本；
4. 将其同时设为期望版本和已确认版本；
5. 写审计，不向 Nacos 回写。

若 Nacos 无配置、配置非法或中心已有期望版本，返回明确冲突或校验错误。导入不得静默覆盖数据库历史。

## 8. 发布工作器与 Nacos CAS

### 8.1 领取任务

- 工作器周期性领取到期 Outbox；
- 使用数据库行锁、租约或等价机制保证同一任务只有一个执行者；
- 进程崩溃后，租约过期的 `PUBLISHING` 任务可被重新领取；
- 领取后先确认任务版本仍是当前期望版本；不是则停止并记录被取代结果；
- 外部 Nacos 调用不得持有数据库事务或行锁；
- 关闭时停止领取新任务，已领取任务要么完成状态落库，要么保留可恢复租约，不能标记成功后丢失结果。

### 8.2 写入前检查

每次尝试先读取 Nacos 当前内容并计算摘要：

- 当前内容摘要等于目标摘要：视为已发布，进入回读确认；
- 当前内容等于已确认版本内容：允许 CAS 覆盖；
- 中心尚无已确认版本且 Nacos 无内容：允许首次创建；
- 当前内容既不是目标，也不是已确认版本：判定外部漂移，任务进入 `CONFLICT`，不得覆盖；
- 读取失败属于可重试基础设施错误，不判定漂移。

首次创建若 Nacos 在读取后被他人写入，仍可能存在竞态；写入后必须回读并记录冲突风险。已有内容时必须使用 `publishConfigCas(dataId, group, content, previousMd5)`，不得退回无条件 `publishConfig`。

### 8.3 写入与确认

1. 使用已确认版本的 MD5 作为 `casMd5`；
2. CAS 返回成功后回读 Nacos；
3. 回读内容规范化摘要与目标一致，才把任务标记 `PUBLISHED` 并更新已确认版本；
4. CAS 返回失败时重新读取：
   - 已是目标内容：按成功确认处理；
   - 已是其它内容：标记 `CONFLICT`；
   - 仍是原内容且错误可重试：按退避重试；
5. 调用抛异常时结果不确定，先回读再决定成功、冲突或重试；
6. 不记录 Nacos 异常原文、凭据或完整配置。

### 8.4 重试与失败

- 仅网络、超时和临时服务错误可重试；
- 使用有界指数退避和抖动，最大尝试次数可配置；
- 达到上限后任务进入 `FAILED`，期望版本保持不变，当前状态 API 能看到失败；
- 失败后管理员可重新发布同一版本或回滚到其它版本，仍须使用最新 `expectedRevision`；
- 不得因为发布失败自动把期望版本改回旧版本，否则审计和实际状态会失真；
- 冲突不自动重试覆盖，必须由管理员导入、重新发布或人工处理漂移。

## 9. 并发与一致性要求

- 两个管理员基于同一 `expectedRevision` 并发发布，只有一个成功，另一个得到 `409`；
- 创建草稿与发布并发时，草稿内容不可变，发布只引用已提交版本；
- 回滚与普通发布并发时，同样受期望修订号控制；
- 两个中心实例同时运行发布工作器时，同一 Outbox 只被一个租约所有者执行；
- 发布工作器执行旧任务期间提交新期望，旧任务在写入前或 CAS 阶段必须停止或冲突，不能覆盖新期望；
- 数据库提交成功但进程在领取 Outbox 前崩溃，重启后任务仍可执行；
- Nacos 写入成功但进程在落库前崩溃，重启后通过回读摘要识别目标已发布，不重复产生新版本；
- 审计、期望状态和 Outbox 的本地变更必须同事务提交；
- 幂等请求在响应丢失后重试，不重复创建版本、发布任务或回滚版本。

## 10. 安全与日志

- 管理 API 默认不允许匿名访问；
- 令牌比较使用摘要和常量时间比较；
- 令牌、数据库密码、Nacos 密码、完整配置和 Key 哈希不得进入普通日志；
- 版本详情和列表不返回配置全文，只有鉴权后的内容接口返回；
- 审计详情只保存安全分类、字段路径和摘要前缀；
- `changeReason` 限制长度并拒绝控制字符，避免日志注入；
- 请求 ID 由服务端生成或校验后透传，长度受限；
- 错误响应不包含堆栈、SQL、外部异常原文或连接串；
- 中心容器以非 root 用户运行，镜像不包含真实令牌、数据库密码或 Nacos 凭据；
- Compose 中中心端口和 PostgreSQL 端口只绑定 `127.0.0.1`，PostgreSQL 不对宿主机暴露时优先不映射端口。

## 11. 部署文件

新增或更新：

- `gateway-center/Dockerfile`：固定 Java 运行时版本、非 root、只包含中心应用；
- `deploy/docker-compose.yml`：增加 PostgreSQL 与 `gateway-center`；
- `deploy/.env.example`：增加中心管理令牌哈希、数据库和中心 Nacos 占位变量，不写真实值；
- 部署文档：说明首次导入、创建草稿、发布、查看状态和回滚的命令示例；
- PostgreSQL 使用固定镜像版本和命名卷，健康检查通过后中心才启动；
- 中心依赖 Nacos 与 PostgreSQL 健康状态，但中心启动不自动发布配置；
- 网关仍从 Nacos 读取配置，不直接依赖中心或 PostgreSQL。

真实 Compose 启动、导入当前配置和向 Nacos 发布都属于外部状态变更，必须在演练当次得到用户明确批准。只修改部署文件和静态校验不等于真实演练完成。

## 12. 结构影响说明

- 新增状态所有者是 `gateway-center` 的发布状态与 Outbox；它不拥有网关运行时快照；
- `GatewayConfigStore` 不新增数据库、审计、发布工作器或管理 API 职责；
- 共享 JSON 编解码和整份校验下沉到 `gateway-model`，避免中心与核心规则漂移；
- `gateway-center` 内部按能力拆分：管理 API、版本服务、发布服务、审计、仓储、Nacos 发布适配和启动装配；
- Spring 配置类只选择实现、绑定配置和装配依赖，不承载发布状态机；
- 仓储接口只隔离持久化边界，Nacos 发布接口只隔离外部发布边界；不为每个类机械抽接口；
- 不引入通用事件总线、反射扫描框架或第二套配置模型；
- 不把 `gateway-center` 的版本、审计和 Outbox 类型放入 `gateway-model`；
- 若实现中发现共享校验下沉需要移动大量运行时类型，应停止并在任务记录中说明，不能让中心反向依赖核心作为捷径。

建议提交拆分：

1. `refactor(model): 下沉配置 JSON 编解码与整份校验`
2. `feat(center): 增加版本、审计与发布持久化`
3. `feat(center): 实现管理 API 与并发发布`
4. `feat(center): 实现 Nacos CAS 发布工作器与回滚`
5. `docs(center): 同步配置中心部署与使用说明`

每个提交都应能独立编译并通过相关测试。不要把全部实现压成一个大提交。

## 13. 测试要求

自动化测试不得依赖真实 Nacos、PostgreSQL、Docker、固定外部端口或公网。使用假 Nacos 发布客户端、隔离数据库和可控时钟。

### 13.1 共享契约

- 现有合法 HTTP、Dubbo、限流和容错 JSON 仍可解析；
- 未知/重复字段、尾随内容、错误类型、超限内容仍被拒绝；
- 规范输出字段顺序、集合排序和默认值归一确定；
- 规范内容往返解析语义等价；
- 相同语义不同空白和字段顺序产生相同 SHA-256；
- 整份校验覆盖路由冲突、Key 冲突、权限引用和能力门禁；
- `gateway-core` 原有配置更新、Nacos 热更新和快照行为不回归。

### 13.2 API 与鉴权

- 无令牌、错误令牌和格式错误统一 `401`；
- 正确令牌可创建、查询、发布和回滚；
- 列表不返回全文，内容接口只在鉴权后返回；
- 非法配置、超大请求、非法分页和不存在版本返回确定错误；
- 错误和日志不包含令牌、配置全文、Key 哈希或假外部异常敏感文本；
- 幂等键相同请求返回原结果，不同请求返回 `409`。

### 13.3 持久化与并发

- Flyway 迁移可从空库执行；
- 版本内容不可变，回滚创建新版本并保留来源；
- 两个并发发布使用同一 `expectedRevision` 时只有一个成功；
- 发布事务同时写期望、Outbox 和审计，任一失败全部回滚；
- 进程重启后未完成 Outbox 仍可领取；
- 两个工作器竞争同一任务时只有一个租约所有者；
- 旧任务在新期望提交后不能覆盖；
- 审计事件只追加，失败尝试也有记录。

### 13.4 Nacos 发布

- 首次无配置时创建并回读确认；
- 已有已确认配置时使用正确 `casMd5`；
- 外部漂移时进入 `CONFLICT` 且不覆盖；
- CAS 失败但回读已是目标内容时确认成功；
- 发布调用抛异常但远端已接受时通过回读确认；
- 临时失败按退避重试，达到上限进入 `FAILED`；
- 发布失败不改变期望版本，重新发布可恢复；
- 回滚走同一 CAS 流水线；
- 导入当前配置不回写 Nacos，已有期望时拒绝再次导入。

### 13.5 部署静态校验

- Compose 包含中心和 PostgreSQL，镜像版本固定；
- 中心和数据库端口不公开绑定；
- `.env.example` 只有占位符；
- Dockerfile 非 root 且不包含真实凭据；
- 文档明确发布成功只到 Nacos 回读确认，不代表网关实例已应用。

并发测试使用 latch、barrier、可控假客户端和数据库约束固定交错，不依赖任意 `sleep` 猜测时序。

## 14. 文档同步

同步更新：

- `README.md`：配置中心定位、启动方式和最小发布流程；
- `docs/architecture.md`：配置管理上下文、期望/确认/应用状态边界和结构所有权；
- `docs/config-reference.md`：`argusgate.center`、数据库、能力门禁和 API；
- `docs/roadmap.md`：任务 011 状态和真实演练边界；
- `deploy/README.md`：中心与 PostgreSQL 环境变量、首次导入、发布和回滚示例；
- `docs/fault-drills.md`：只记录待演练项或真实执行结果，不把假客户端测试写成真实演练。

文档必须明确：

- 中心只发布完整配置，不生成路由；
- 发布成功表示 Nacos 已确认，不表示所有网关已应用；
- 外部手工修改 Nacos 会被识别为漂移并阻止覆盖；
- 回滚创建新版本，不删除历史；
- 管理令牌和数据库/Nacos 凭据必须由部署环境注入。

## 15. 手动演练边界

真实演练需要用户当次明确批准，因为它会启动容器、写数据库并向 Nacos 发布配置。

若批准，至少验证：

1. PostgreSQL、Nacos、中心和网关按依赖顺序启动；
2. 导入当前 Nacos 配置为基线版本；
3. 创建一个只改安全示例路由的草稿并发布；
4. 中心状态从待发布变为 Nacos 已确认；
5. 网关配置快照摘要变化且业务请求仍正常；
6. 手工修改 Nacos 后再次发布，中心识别漂移并拒绝覆盖；
7. 回滚到基线内容，生成新版本并恢复网关行为；
8. 重启中心后版本、审计和当前状态仍存在；
9. 日志和 API 响应不泄露令牌、密码或 Key 哈希。

演练记录必须包含源码提交、环境、命令、结果和未覆盖项。假客户端、嵌入式数据库和静态 Compose 检查不能替代真实演练。

## 16. 验收标准

满足以下条件后，任务 011 可以按“代码与本地集成测试完成”关闭：

- 中心与核心共用同一套严格 JSON 编解码和整份校验，无重复规则；
- 管理 API 有令牌鉴权，列表不泄露配置全文，错误和日志安全；
- 草稿版本不可变，历史可查询，内容可按权限读取；
- 发布使用期望修订号并发控制，冲突返回 `409`；
- 期望、Outbox 和审计同事务持久化，重启可恢复；
- 发布工作器使用租约和 Nacos CAS，外部漂移不被静默覆盖；
- 发布结果不确定时通过回读确认，临时失败有界重试；
- 回滚复制历史内容创建新版本并走同一发布流水线；
- 首次接入可显式导入当前 Nacos 配置，不自动接管未知状态；
- 当前状态能区分期望版本、Nacos 已确认版本和发布失败/冲突；
- `gateway-core` 不依赖中心，中心不依赖核心，网关热路径不访问中心或数据库；
- 全量 `mvn test` 通过，提交记录写明实际测试总数；
- `git diff --check` 通过；
- 文档如实记录真实 Compose/Nacos 发布演练是否执行。

真实部署验证仍是独立事项，不能由本地假客户端和嵌入式数据库测试推导。
