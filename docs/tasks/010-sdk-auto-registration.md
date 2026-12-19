# 任务 010：SDK 自动注册

## 1. 背景与目标

任务 009 已在 009.1 与 009.1.1 修复后按“代码与本地集成测试完成”关闭。当前 `gateway-sdk` 仍只有占位类 `SdkModule`，`demo-provider` 自己维护了两套 Nacos 注册逻辑：

- HTTP 实例在 `WebServerInitializedEvent` 后注册，元数据为 `scheme=http`；
- Dubbo 实例在服务导出后注册，元数据为 `scheme=dubbo`；
- 两者分别创建 Nacos `NamingService`，分别处理注销、客户端关闭和安全错误日志；
- 配置校验、实例构造和生命周期代码在 demo 内重复。

本任务把这项能力收进 `gateway-sdk`，形成下游 Spring Boot 应用可直接引入的自动注册 SDK：

1. 下游用 `@ArgusGateService` 声明要暴露的 HTTP、HTTPS 或 Dubbo 端点；
2. SDK 通过 Spring Boot 自动配置扫描注解；
3. 应用完全就绪后，SDK 用一个 Nacos 客户端注册全部端点；
4. 应用关闭时，SDK 先注销全部端点，再关闭客户端；
5. 注册元数据与网关现有服务发现契约兼容，网关无需为 SDK 改请求热路径；
6. `demo-provider` 删除自有注册实现，改为真实使用 SDK。

完成后，下游接入 ArgusGate 的最小动作是引入 `gateway-sdk`、标注端点并配置 Nacos 地址、账号和注册 IP，不再复制 Nacos 注册代码。

## 2. 范围与不做事项

### 2.1 本任务范围

- `gateway-sdk` 公开注解、协议枚举和 Spring Boot 自动配置；
- 注解扫描、占位符解析、端点校验和确定性排序；
- Nacos 临时实例注册、注销和客户端生命周期；
- 多端点共享一个 Nacos 客户端；
- 注册失败的 fail-fast 与 best-effort 两种确定语义；
- 部分注册失败回滚、重复事件幂等、关闭竞态和安全日志；
- `demo-provider` HTTP 与 Dubbo 注册迁移到 SDK；
- 配置、架构、路线图、部署和 README 文档同步；
- 自动化测试与手动演练说明。

### 2.2 明确不做

- 不自动生成或发布网关路由；路由仍由现有 YAML 或 Nacos 配置声明；
- 不做配置中心、灰度路由、LLM 网关或管理端；
- 不引入 Spring Cloud、Spring Cloud Alibaba、OpenFeign 或 Spring Cloud LoadBalancer；
- 不使用 Dubbo 注册中心、Dubbo Starter 或 Dubbo Cluster；
- 不扫描 Controller 路径并生成 OpenAPI、接口清单或路由元数据；
- 不做服务消费者、客户端负载均衡或服务调用 SDK；
- 不做注册失败后的后台周期重试、注册状态管理端点或指标平台；
- 不自动猜测注册 IP，不读取云厂商元数据服务；
- 不支持随机 Dubbo 导出端口自动回填；非 HTTP 端点必须声明实际端口；
- 不修改网关服务发现、负载均衡、熔断、指标或访问日志契约；
- 不执行真实 Compose、服务器容器、Nacos 配置发布或实例注册演练，除非用户当次明确批准。

## 3. 现有契约与兼容边界

### 3.1 网关服务发现契约

网关当前从 Nacos 实例读取：

- 服务名；
- 实例 ID；
- IP 与端口；
- 权重；
- healthy 与 enabled；
- 元数据 `scheme`。

`scheme` 只接受 `http`、`https`、`dubbo`；缺失时按旧实例兼容规则视为 `http`。SDK 必须始终显式写入小写 `scheme`，不能依赖缺省值。

HTTP 与 Dubbo 继续使用不同服务名和不同端口。同一进程可以注册多个端点，但每个 Nacos 实例只表达一个协议端点。

### 3.2 demo 现有行为

迁移后必须保持：

- HTTP 服务名默认 `demo-provider`；
- Dubbo 服务名默认 `demo-dubbo-provider`；
- HTTP 权重可由环境变量配置，Compose 中 A、B 分别为 `5.0` 与 `1.0`；
- 注册 IP、分组和 Nacos 账号继续由环境变量注入；
- HTTP 注册端口必须是 Web Server 实际监听端口；
- Dubbo 必须先导出、后注册；关闭时先注销、后取消导出；
- Nacos 客户端异常文本不得进入日志或启动异常；
- SDK 禁用时 demo 仍可本地启动 HTTP 服务；
- Dubbo 启用但 SDK 禁用时不得静默导出一个未注册服务，启动应明确失败。

现有环境变量名尽量保持不变，避免 Compose 和本地脚本无谓迁移：

- `ARGUSGATE_NACOS_ENABLED`
- `NACOS_SERVER_ADDR`
- `NACOS_NAMESPACE`
- `NACOS_USERNAME`
- `NACOS_PASSWORD`
- `DEMO_NACOS_SERVICE_NAME`
- `DEMO_NACOS_GROUP`
- `DEMO_NACOS_IP`
- `DEMO_NACOS_PORT`
- `DEMO_NACOS_WEIGHT`
- `DEMO_DUBBO_ENABLED`
- `DEMO_DUBBO_PORT`
- `DEMO_DUBBO_SERVICE_NAME`

## 4. SDK 公开 API

### 4.1 注解

在 `gateway-sdk` 提供公开注解：

```java
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Repeatable(ArgusGateServices.class)
public @interface ArgusGateService {
    String service();
    ArgusGateProtocol protocol() default ArgusGateProtocol.HTTP;
    String group() default "";
    String port() default "";
    String weight() default "";
    String version() default "";
    String[] metadata() default {};
}
```

同时提供容器注解 `ArgusGateServices` 与协议枚举：

```java
public enum ArgusGateProtocol {
    HTTP, HTTPS, DUBBO
}
```

注解属性都是字符串，是为了统一支持 Spring 占位符，例如：

```java
@ArgusGateService(
        service = "${DEMO_NACOS_SERVICE_NAME:demo-provider}",
        protocol = ArgusGateProtocol.HTTP,
        port = "${DEMO_NACOS_PORT:}")
@RestController
public class EchoController {
    // ...
}
```

```java
@ArgusGateService(
        service = "${DEMO_DUBBO_SERVICE_NAME:demo-dubbo-provider}",
        protocol = ArgusGateProtocol.DUBBO,
        port = "${DEMO_DUBBO_PORT:20880}")
@Component
public class DemoEchoServiceImpl implements DemoEchoService {
    // ...
}
```

注解只声明端点身份，不声明路由路径、接口方法、鉴权或限流策略。那些仍属于网关配置，避免 SDK 与配置中心职责混杂。

### 4.2 属性语义

- `service`：必填，解析占位符后必须匹配 `[A-Za-z0-9._-]+`；
- `protocol`：决定元数据 `scheme`，写入时转小写；
- `group`：为空时继承全局注册分组；
- `port`：
  - HTTP/HTTPS 为空时使用主 Web Server 实际端口；
  - HTTP/HTTPS 非空时必须是实际端口，否则启动失败；
  - DUBBO 必须非空且为 `1..65535`，`0` 表示随机端口时拒绝注册配置；
- `weight`：为空时继承全局权重；非空时必须是有限正数；
- `version`：解析占位符后为空时不写入；非空时写入元数据 `argusgate.service.version`，并遵守下述元数据值的长度和字符限制；纯空白值不视为空值，必须拒绝；
- `metadata`：每项使用 `key=value` 形式，以第一个 `=` 分隔键和值，声明数组最多 16 项；同一注解内重复键必须拒绝，不按声明顺序覆盖。

元数据键必须匹配 `[A-Za-z0-9._-]{1,64}`，值长度为 `1..128`，不得包含空白或控制字符。这些规则同时适用于全局默认元数据、注解元数据和非空 `version`，在占位符解析后校验，不通过裁剪或截断修正非法值。

全局默认元数据最多 16 项；按注解覆盖同名全局键后，每个端点的用户元数据最多 16 个不同键。SDK 保留项不占此额度，因此最终注册元数据最多 18 项，指定非空 `version` 时最多 19 项。必须先分别校验全局和注解元数据，再校验合并结果，不能用覆盖操作隐藏非法默认值。

以下保留键不得由用户在全局或注解元数据中声明，即使值与 SDK 生成值相同也必须拒绝：

- `scheme`
- `argusgate.sdk.version`
- `argusgate.service.version`

SDK 固定写入：

```text
scheme=http|https|dubbo
argusgate.sdk.version=1
```

`version` 非空时再写入 `argusgate.service.version`。元数据不得包含账号、密码、Token、API Key 或完整连接串。

### 4.3 注解扫描

SDK 启用后扫描当前应用上下文中的 Bean 定义：

- 只根据 Bean 类型预测和注解元数据扫描，不为扫描而提前实例化懒加载 Bean；
- 支持直接注解、元注解、重复注解、父类与接口上的注解；
- 代理 Bean 使用最终目标类判断；
- 同一端点因继承或接口重复出现时只保留一份；
- 扫描结果按 `service、protocol、group、port` 确定性排序；
- 占位符使用 Spring `Environment` 解析，未解析占位符必须启动失败；
- 启用 SDK 但没有扫描到任何端点时启动失败，避免误以为已经注册。

端点冲突规则：

- 服务、分组、IP、实际端口和协议相同，且最终权重、版本和合并后的元数据均相同：去重；元数据按键值比较，不受声明顺序影响；
- 同一服务、分组、IP、实际端口和协议对应不同的最终权重、版本或元数据：启动失败，不以 Bean、接口、父类或注解的扫描顺序选择胜出声明；
- 同一服务、分组、IP 和实际端口声明不同协议：启动失败，因为 Nacos 实例身份冲突；
- 同一服务和协议声明不同端口：允许，表示同一进程暴露多个端点；
- 同一服务声明 HTTP 与 Dubbo：必须使用不同端口，demo 继续使用不同服务名。

比较使用占位符解析、默认值继承和元数据合并后的有效属性；HTTP/HTTPS 未声明端口时，在获得主 Web Server 实际端口后完成最终去重与冲突检查。因此空端口与显式声明实际端口可以归并为同一端点，所有冲突必须在创建 Nacos 客户端前拒绝。

扫描器只生成不可变端点定义，不创建 Nacos 客户端，不执行网络调用。

## 5. SDK 配置

自动配置前缀为 `argusgate.sdk`：

```yaml
argusgate:
  sdk:
    enabled: false
    fail-fast: true
    nacos:
      server-addr: 127.0.0.1:8848
      namespace: public
      username: ${NACOS_USERNAME:}
      password: ${NACOS_PASSWORD:}
    registration:
      group: DEFAULT_GROUP
      ip: 127.0.0.1
      weight: 1.0
      metadata: {}
```

### 5.1 配置语义

- `enabled=false` 或缺省：不创建扫描器、注册器或 Nacos 客户端，不校验 Nacos 账号；
- `enabled=true`：自动配置生效并校验全部注册配置；
- `fail-fast=true`：任一端点注册失败都回滚已注册端点、关闭客户端并使启动失败；
- `fail-fast=false`：逐个尝试注册，成功端点保留，失败端点只记录安全警告，应用继续启动；
- `registration.ip` 必须显式配置为 IPv4 或 IPv6 字面量；
- `registration.group` 必须为 1～128 个安全字符；
- `registration.weight` 必须为有限正数；
- `registration.metadata` 是所有端点的默认元数据，注解元数据可覆盖同名非保留键；默认值、注解值和合并结果的校验与数量限制统一遵循 §4.2；
- Nacos 用户名和密码启用时必填，不提供可直接使用的默认凭据。

`server-addr` 沿用 demo 现有校验：一个或多个逗号分隔的 `host:port`，不得包含空白、用户信息、路径、查询或片段。命名空间、用户名和密码不得为空。

配置对象不得在 `toString()`、异常或日志中输出密码。SDK 不把完整 Nacos 地址、用户名或密码写入注册元数据。

### 5.2 自动配置

使用 Spring Boot 3 的：

```text
META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
```

注册 SDK 自动配置类。要求：

- 只在 `argusgate.sdk.enabled=true` 时生效；
- 用户已提供同类型注册器 Bean 时退让，避免重复注册；
- Nacos 客户端工厂是内部测试接缝，不要求下游实现；
- 自动配置不依赖 Web MVC、Dubbo 或 gateway-core；
- 下游没有 Web Server 但声明 HTTP/HTTPS 端点时明确失败；
- 下游只有 Dubbo 端点时不要求引入 Web 依赖。

`gateway-sdk` 依赖边界：

- 允许 Spring Boot 自动配置、Spring Context、SLF4J 和固定版本 Nacos Client `3.3.0`；
- 不依赖 `gateway-core`、`gateway-center`、Netty、Redis、Dubbo 或 Spring Cloud；
- 是否依赖 `gateway-model` 必须有真实共享契约理由；本任务优先不新增，避免模型模块膨胀；
- Nacos SDK 类型只出现在 SDK 基础设施适配层，不进入公开注解和端点定义。

## 6. 注册生命周期

### 6.1 启动顺序

注册器状态至少区分：

```text
NEW -> REGISTERING -> REGISTERED/PARTIAL -> CLOSING -> CLOSED
```

启动流程：

1. 自动配置绑定并校验 SDK 配置；
2. 扫描注解并生成不可变端点列表；
3. 捕获主应用上下文的 `WebServerInitializedEvent` 实际端口；
4. 等待 `ApplicationReadyEvent`，确认应用和 SmartLifecycle 已完成启动；
5. 创建一个 Nacos `NamingService`；
6. 按确定性顺序注册全部端点；
7. 全部成功进入 `REGISTERED`；best-effort 部分成功进入 `PARTIAL`。

不得在 Bean 构造、注解扫描或 Web Server 刚初始化时提前注册。Dubbo 服务导出属于 SmartLifecycle，必须在注册前完成；应用在注册前启动失败时不得发起注册，在注册期间或注册后启动失败时必须进入清理流程，远端清理保证遵循 §6.3。

管理端口等子上下文的 Web Server 事件不得覆盖主应用端口。HTTP/HTTPS 注解端口与实际端口不一致时，在创建 Nacos 客户端前失败。

重复收到 Ready 事件、重复调用注册方法或并发触发注册时，只允许一轮真实注册。

### 6.2 注册实例

每个端点转换为一个 Nacos 临时实例：

- `ip`：全局注册 IP；
- `port`：解析后的实际端点端口；
- `weight`：注解权重或全局权重；
- `ephemeral=true`；
- `enabled=true`；
- `healthy=true`；
- `metadata`：默认元数据、注解元数据和 SDK 保留元数据的合并结果。

SDK 不主动探活下游，不周期性修改 healthy 状态。进程异常退出时依赖 Nacos 临时实例心跳过期；正常关闭时主动注销。

Nacos Client 3.3.0 的临时实例 redo 记录按服务名和分组保存。为支持同一进程、同一服务的多个端口，SDK 必须按 `service、group` 分组调用 `batchRegisterInstance`，单端点组也使用相同调用方式，不能用连续单实例注册覆盖同组 redo 记录。注册组按 `service、group` 排序，组内按 `protocol、port` 排序；每组只尝试注册一次。这里的分组只是注册执行单位，不新增共享领域模型。

失败与清理语义以注册组为单位：批量调用成功才把整组计为成功；抛异常时整组结果均不确定，先对该组执行一次尽力注销。fail-fast 随后逆序清理此前成功组；best-effort 保留成功组并继续下一组，不重试失败组或拆组重试。正常关闭按成功组注册的相反顺序清理；组内按端点相反顺序尝试注销，单端点注销失败仍继续同组其它端点和其它组，最后关闭唯一客户端。Nacos 适配层必须使用兼容批量 redo 记录的注销操作，不能误删仍需保留的同服务其它端点。本节对“逐端点尝试、当前失败端点及逆序回滚”的批量执行解释同样适用于 §5、§6.3～§6.5 和测试、验收条目。

本任务不新增注册失败重试；Nacos 客户端自身的连接维护与成功注册 redo 属于客户端基础设施行为，不应误写为 SDK 周期重试。测试须覆盖批量调用、同组多端口和客户端 redo 列表，不能只凭假单实例调用成功就宣称多端口兼容。

### 6.3 注册失败

注册调用抛出异常不代表远端一定未注册：Nacos 可能已接受请求，但响应丢失。SDK 必须在调用前记录当前尝试端点；调用抛异常时，对该端点执行一次尽力注销，不把它计为成功端点。清理只针对本轮实际发起过注册调用的端点，不能注销尚未尝试的端点。

fail-fast 模式：

- 创建客户端或任一端点注册失败，停止继续注册；
- 注册失败时先尝试注销结果不确定的当前端点，再按相反顺序注销本轮已成功端点；创建客户端失败且未取得客户端时不执行端点注销；
- 单个注销失败只记录安全警告，继续处理其它端点，最后关闭 Nacos 客户端；
- 抛出固定、安全、无 SDK 异常 cause 的启动异常，清理异常不得覆盖该异常；
- 应用上下文关闭时不得重复注销或重复关闭客户端。

best-effort 模式：

- 每个端点只尝试注册一次，不启动后台重试线程；
- 注册失败时先对当前端点执行一次尽力注销，再继续尝试其余端点；注销失败只记录安全警告，不改变继续注册的策略；
- 成功端点保留并在关闭时注销；失败端点的清理尝试完成后，不在正常关闭时重复注销；
- 失败端点记录服务名、协议和端口，不记录 SDK 异常文本；
- 创建客户端失败时没有可用客户端，不再逐端点调用注册，记录安全警告后允许应用继续启动；
- 全部端点注册失败时关闭客户端，应用仍可启动；
- 文档必须说明该模式可能出现“应用健康但网关无实例”，需要靠日志和服务目录监控发现。

远端清理是尽力保证：注销或客户端关闭失败时，不能声称 Nacos 目录中实例已立即消失；临时实例最终移除依赖客户端会话终止和 Nacos 心跳过期。best-effort 部分成功时客户端仍在使用，失败端点若已被远端接受且注销也失败，其残留可能持续到会话终止或心跳过期。文档和测试应区分“SDK 已按约定执行清理”与“远端已确认移除”，不得把网络异常下的零残留作为本地状态机保证。

配置错误、注解冲突、HTTP 端口不匹配和无端点属于编程或部署配置错误，不受 `fail-fast=false` 豁免，始终启动失败。

### 6.4 关闭顺序

注册器使用高优先级 SmartLifecycle 阶段，在 Dubbo 导出生命周期和 Web Server 优雅关闭完成前先注销：

1. 状态切换为 `CLOSING`，拒绝新的注册尝试；
2. 按注册的相反顺序逐个注销成功端点；
3. 单个注销失败只记录安全警告，继续注销其它端点；
4. 最后关闭 Nacos 客户端；
5. 状态切换为 `CLOSED`。

重复关闭、关闭与 Ready 事件并发、注册失败回滚后关闭都必须幂等。客户端创建、注册、注销和客户端关闭均不得在持有注册器锁时执行网络调用；状态转换、在途操作认领和清理所有权转移在锁内完成，外部调用在锁外执行。

关闭后不得重新注册。迟到的 Ready 事件只能被忽略，不能复活客户端。

### 6.5 注册与关闭并发的所有权

注册器是客户端、在途注册操作和端点清理记录的唯一状态所有者。任一时刻只能有一个执行者负责实际清理；正常关闭、fail-fast 回滚与注册线程交还资源必须共用同一套所有权协议，不能各自复制待清理列表后独立注销。

- 创建客户端和每次注册前，必须在锁内检查状态并认领该操作。若关闭先进入 `CLOSING`，不得再认领新的创建或注册操作；已经认领的调用属于在途操作，允许其在锁外返回后交还结果。
- 关闭发生在客户端创建期间：保持 `CLOSING`；创建成功返回的客户端必须交给清理所有者关闭，不得发布为可继续注册的客户端，也不得开始首个端点注册。创建失败则结束该在途操作，不复活注册流程。
- 关闭发生在端点注册期间：停止认领后续端点，等待当前调用返回。成功结果必须纳入本轮清理；异常结果必须按 §6.3 处理结果不确定的当前端点；随后逆序清理此前成功端点，最后关闭客户端。
- 客户端关闭不得与在途创建或注册调用并行执行；同一端点的注销与同一客户端的关闭只能被一个执行者认领，清理调用即使抛异常也标记为已尝试，不因重复关闭再次执行。
- 进入 `CLOSING` 只表示已收到关闭请求。只有在途操作全部结束、应注销端点均已完成清理尝试、客户端关闭已完成尝试后，才能进入 `CLOSED`；`CLOSED` 不代表远端清理一定成功。
- `SmartLifecycle.stop(Runnable)` 的完成回调只能在进入 `CLOSED` 后执行，每次调用传入的回调恰好执行一次；同步 `stop()` 或销毁入口同样不能在清理完成前返回。等待必须释放注册器锁，不能阻塞在途调用交还结果。
- 注册器的停止阶段必须高于 Dubbo 导出生命周期和 Web Server 优雅关闭生命周期；不能在刚置为 `CLOSING` 时就通知 Spring 停止完成，否则会提前触发取消导出或 Web Server 关闭。

实现须说明等待与 Spring 停止阶段超时的关系：若底层调用尚未结束或 Spring 等待超时，不得提前标记 `CLOSED`、提前调用完成回调，或声称注销已先于取消导出完成；超时后框架可能继续关闭其它生命周期，严格顺序保证以清理在阶段超时前完成为前提。本任务不增加新的 SDK 超时配置或后台重试机制。

## 7. demo-provider 迁移

### 7.1 HTTP 端点

- `EchoController` 增加 `@ArgusGateService` HTTP 注解；
- 服务名和可选端口继续由现有环境变量控制；
- 删除 `DemoNacosRegistration` 的 HTTP 注册职责；
- SDK 禁用时 `/echo` 行为不变。

### 7.2 Dubbo 端点

- `DemoEchoServiceImpl` 改为仅在 Dubbo 启用时创建的 Spring Bean，并增加 Dubbo 注解；
- `DemoDubboServiceExport` 使用注入的服务实现，不再自行 `new`；
- `DemoDubboLifecycle` 只负责导出与取消导出，不再创建或关闭 Nacos 客户端；
- 删除 `DemoDubboRegistration`；
- Dubbo 启用时要求 SDK 启用，否则启动失败；
- Dubbo 服务名、端口和权重继续由现有环境变量控制；
- 关闭顺序保持 SDK 先注销、Dubbo 后取消导出。

现有底层 Dubbo 导出测试若使用端口 `0` 选择可用端口，只能验证导出能力；SDK 注册配置仍必须使用预先确定的 `1..65535` 实际端口。迁移测试不得把导出后的随机端口回填作为 SDK 支持的能力。

### 7.3 删除 demo 自有注册代码

迁移完成后删除或收敛：

- `DemoNacosConfiguration`
- `DemoNacosProperties`
- `DemoNacosRegistration`
- `DemoDubboRegistration`

`demo-provider` 不再直接依赖 Nacos Client；它只依赖 `gateway-sdk`、Spring Web 和 Dubbo。demo 代码中不得再出现 Nacos SDK 类型。

`application.yml` 改为把现有环境变量映射到 `argusgate.sdk`。Compose 环境变量名保持不变，因此部署文件原则上无需改名；如需同步注释或健康检查说明，只做最小修改。

## 8. 日志与安全边界

SDK 日志只允许包含：

- 服务名；
- 协议；
- 分组；
- 注册 IP 与端口；
- 权重；
- 成功、失败、注销和关闭结果。

不得记录：

- Nacos 用户名、密码、Token 或完整连接串；
- SDK 异常消息、cause 或堆栈中可能包含的凭据；
- 用户元数据的完整内容；
- API Key、Authorization 或请求内容。

注册失败异常使用固定文本。配置校验异常只指出字段和规则，不回显密码或完整服务端地址。

SDK 不把下游类名、方法名、文件路径或环境变量值自动写入元数据，避免泄露内部实现。

## 9. 自动化测试

自动化测试不得依赖真实 Nacos、Redis、Prometheus、Docker、固定外部端口或公网。Nacos 客户端使用假工厂和假 `NamingService`。

### 9.1 注解扫描与配置

至少覆盖：

- 直接注解、重复注解、元注解、父类和接口注解；
- 代理 Bean 的目标类注解；
- 占位符解析和未解析占位符失败；
- 启用但无端点失败；
- 最终属性完全相同的重复端点去重，包括继承默认值与显式声明同值、HTTP 空端口与显式声明实际端口、元数据声明顺序不同的情况；
- 同一实例身份及协议对应不同权重、版本或最终元数据时失败，且不受扫描顺序影响；
- 同一实例身份不同协议冲突；
- 服务名、分组、端口、权重和元数据非法值；
- 全局元数据、注解元数据各自最多 16 项，覆盖后用户元数据最多 16 个不同键，SDK 保留项不占额度；覆盖后仍超限时拒绝；
- 注解内重复元数据键拒绝，非法默认元数据不能被注解覆盖后隐藏；
- 非空 `version` 的长度、空白及控制字符校验；
- 全局和注解元数据均不可声明保留键，即使与 SDK 生成值相同也拒绝；
- SDK 禁用时不创建注册器、不扫描、不连接 Nacos；
- 用户自定义注册器 Bean 时自动配置退让。

### 9.2 注册生命周期

至少覆盖：

- Ready 前不注册，Ready 后按确定顺序注册全部端点；
- HTTP 使用实际 Web Server 端口，注解端口不匹配时失败；
- 管理子上下文事件不覆盖主端口；
- 多端点只创建一个 Nacos 客户端；
- 实例的 IP、端口、权重、ephemeral、enabled、healthy 和元数据正确；
- 重复 Ready 事件不重复注册；
- fail-fast 部分失败时先尽力注销结果不确定的当前端点，再逆序回滚成功端点，关闭客户端并使启动失败；未尝试端点不得被注销；
- 假客户端模拟“远端已接受注册但调用抛异常”，验证两种模式都清理当前端点；清理异常不覆盖安全启动异常或中断其它清理；
- best-effort 部分失败时保留成功端点，失败端点清理后继续尝试其余端点，全部失败时关闭客户端；创建客户端失败也允许继续启动且不发起端点注册；
- 配置错误不受 best-effort 豁免；
- 关闭时逆序注销、继续处理单个注销失败、最后关闭客户端；
- 重复关闭、关闭后迟到 Ready、注册与关闭并发时不复活、不重复注销；
- 分别阻塞客户端创建和端点注册，触发关闭后再放行，验证迟到客户端必被关闭、迟到注册结果必被清理、后续端点不再尝试；
- 注册失败回滚与关闭竞争时，当前失败端点、此前成功端点和客户端均只有一个清理执行者；清理抛异常后重复关闭也不再次执行清理；
- 在途调用或清理未结束时保持 `CLOSING`，停止完成回调不提前执行；清理结束后进入 `CLOSED`，每次停止请求的完成回调恰好执行一次；
- 同步停止入口在清理完成前不返回，异步完成回调允许 Spring 继续停止其它生命周期前已完成全部清理尝试；
- 客户端创建、注册、注销和客户端关闭均不在注册器锁内执行，等待在途操作时不持锁，客户端关闭不与在途注册并行；
- 日志和异常不包含假工厂抛出的敏感文本。

并发交错使用 latch、barrier 或可控假客户端固定，不依赖任意 `sleep` 猜测时序。

### 9.3 demo 迁移

至少覆盖：

- SDK 禁用时 demo HTTP 可启动且不创建 Nacos 客户端；
- SDK 启用时 HTTP 与 Dubbo 两个端点由同一客户端注册；
- Dubbo 启用但 SDK 禁用时启动失败；
- Dubbo 导出失败时不注册；
- 关闭时先注销两个端点，再取消 Dubbo 导出；
- demo 模块不再直接依赖 Nacos Client，生产代码不再引用 Nacos 类型；
- 现有 Echo、Dubbo 泛化调用和网关服务发现测试不回归。

### 9.4 回归

- HTTP 转发、鉴权、限流、Nacos 发现、负载均衡、熔断和实例健康；
- Dubbo 参数转换、固定超时、租约生命周期和关闭竞态；
- 指标、日志、健康、配置快照和优雅关闭；
- Compose 文件静态结构和环境变量映射。

## 10. 文档同步

同步更新：

- `README.md`：SDK 接入示例、注解和最小配置；
- `docs/architecture.md`：服务注册上下文从“后续实现”改为已实现边界；
- `docs/config-reference.md`：`argusgate.sdk` 配置、元数据契约和 fail-fast 语义；
- `docs/roadmap.md`：010 完成状态与真实演练边界；
- `deploy/README.md`：demo 通过 SDK 注册，环境变量保持兼容；
- 必要时更新 `docs/fault-drills.md` 的待演练清单，但不得把未执行演练写成已通过。

文档必须明确：SDK 只注册实例，不自动生成路由；注册 IP 必须由部署环境显式提供；best-effort 模式不重试。

## 11. 结构影响说明

- `gateway-sdk` 是服务注册上下文，拥有注解、端点定义、扫描、注册状态机和 Nacos 适配；
- `gateway-core` 继续只消费 Nacos 服务目录，不依赖 SDK；
- `demo-provider` 是 SDK 使用方，只声明端点和导出 Dubbo 服务；
- 注解扫描、配置校验、注册状态机、Nacos 适配和 Spring 自动配置按职责拆分，不做一个包办全部的 `SdkRegistrar` 上帝类；
- Spring 配置类只选择实现、装配依赖和声明生命周期；
- `DefaultServiceRegistrar` 是新增的注册状态所有者，拥有一把私有锁、唯一客户端及成功注册组记录；锁只保护状态与执行者认领，所有外部调用和关闭等待均在锁外。它不处理 Spring 事件、不转换 Nacos 类型，也不创建指标；
- `SdkApplicationLifecycle` 适配当前上下文的主 Web Server、Ready 和启动失败事件，主/子上下文按对象身份隔离；扫描在单例初始化完成后执行，Ready 才编译实际端口并注册。它不拥有第二份客户端或清理列表；
- 关闭完成信号由注册器拥有，所有停止请求共享同一个完成结果，每次请求的回调单独执行一次；信号在 `CLOSED` 后、锁外完成，回调异常互相隔离，不增加通用监听器协议或事件总线。注册线程负责在途调用返回后的收尾，没有在途调用时由停止调用方清理，不新增线程池或后台重试任务；
- 同步停止可能阻塞于 Nacos 调用，异步停止在有在途调用时等待同一完成信号；Spring 阶段超时不等于取消底层网络调用，也不赋予同步停止额外的截止时间保证；
- Nacos 类型不进入公开注解、端点定义或 demo；
- 不引入通用事件总线、反射扫描框架或第二套自动装配体系；
- 不为本任务迁移 `UpstreamInstance` 到 `gateway-model`，除非实现证明存在真实共享类型需求，并在任务记录中说明。

## 12. 实施与提交建议

开始修改前，先列出拟创建和修改的文件，等待用户确认。

建议拆成四个逻辑提交：

1. `feat(sdk): 增加服务注解与端点扫描`
2. `feat(sdk): 实现 Nacos 自动注册生命周期`
3. `refactor(demo): 迁移 HTTP 与 Dubbo 注册到 SDK`
4. `docs(sdk): 同步自动注册配置与架构说明`

每个提交都应保持可编译。最终提交说明记录：

- 注解、自动配置和多端点注册语义；
- fail-fast 与 best-effort 边界；
- demo 删除的自有注册代码；
- 全量测试总数；
- 真实 Compose 演练是否执行，未执行时明确写未执行。

## 13. 手动演练边界

真实演练需要启动容器、向 Nacos 注册实例并可能发布配置，必须由用户当次明确批准。未批准时只做自动化测试和静态部署检查。

获批后至少验证：

1. 两个 demo 实例通过 SDK 注册 HTTP 与 Dubbo 端点；
2. 网关服务目录能看到正确服务名、IP、端口、权重和 `scheme`；
3. HTTP 与 Dubbo 路由分别只选择协议匹配实例；
4. 停止一个 demo 后实例先注销，网关流量切到剩余实例；
5. Nacos 暂时不可用时 fail-fast 与 best-effort 行为符合配置；
6. 日志不泄露 Nacos 凭据。

演练记录必须写明源码提交、环境、命令、结果和未覆盖项。本地假客户端测试不能冒充真实 Nacos 演练。

## 14. 验收标准

- 下游引入 `gateway-sdk` 并标注端点后，启用配置即可自动注册；
- HTTP、HTTPS、Dubbo 端点元数据与网关现有发现契约兼容；
- 多端点共享一个 Nacos 客户端，注册和注销顺序确定；
- 应用就绪前不注册；注册期间或注册后启动失败时按 §6.3 清理，不把尽力注销等同于远端立即零残留；
- fail-fast 部分失败时清理当前结果不确定的端点并逆序回滚成功端点；best-effort 清理失败端点并保留成功端点，远端残留边界有明确说明；
- 关闭先等待在途调用结束，再注销并关闭客户端；清理所有权唯一，重复关闭和迟到事件安全，停止完成回调不早于清理完成；
- 默认值解析后的端点冲突、元数据数量与内容错误和端口错误在连接 Nacos 前被拒绝；
- 日志和异常不泄露凭据或 SDK 异常文本；
- demo HTTP 与 Dubbo 均通过 SDK 注册，自有 Nacos 注册代码和直接依赖已删除；
- SDK 不依赖 gateway-core、Dubbo、Redis、Netty 或 Spring Cloud；
- 全量 `mvn test` 通过，提交说明记录实际测试总数；
- `git diff --check` 通过；
- 文档如实记录真实 Compose 演练是否执行。

满足以上条件后，任务 010 可以按“代码与本地集成测试完成”关闭；真实部署验证仍是独立事项。

## 15. 实施与验收记录

状态：代码与本地集成测试完成；真实部署验证未执行。

- SDK 已实现公开注解、当前上下文非提前实例化扫描、占位符解析、纯端点编译和安全配置校验；原 `SdkModule` 占位类及类加载测试已移除。
- 一个注册器拥有一个 Nacos 客户端，按服务和分组执行批量注册，兼容同服务多端口 redo 记录；fail-fast 回滚、best-effort 保留成功组、结果不确定的失败组清理和并发关闭均通过可控假客户端验证。
- Spring 自动配置默认关闭，用户注册器存在时整体退让；注册仅在主上下文 Ready 后进行，主 Web Server 实际端口校验先于客户端创建；纯 Dubbo 使用方无需 Web 依赖。
- demo HTTP 与 Dubbo 均使用 SDK，四个自有注册类及直接 Nacos Client 依赖已删除，生产代码与测试不再引用 Nacos SDK 类型。注解读取有效 Spring 属性，保留原环境变量入口；共享客户端完成注销和关闭后才取消 Dubbo 导出。
- Nacos 3.3.0 的批量 redo 与逐实例注销兼容性测试调用真实缓存方法，但替换了客户端构造和网络调用，不构成真实 Nacos 或断线恢复演练。

验收命令：

```bash
mvn test
git diff --check
```

全量 Maven 结果为 `BUILD SUCCESS`，共 1239 项测试，失败 0、错误 0、跳过 0：

| 模块 | 测试数 |
|---|---:|
| gateway-model | 118 |
| gateway-core | 997 |
| gateway-center | 1 |
| gateway-sdk | 98 |
| demo-provider | 25 |

`git diff --check` 通过，新增未跟踪文件另用 `git diff --no-index --check /dev/null <文件>` 检查通过。部署测试只解析 Compose、YAML、POM 和源码契约，没有启动 Docker。

未执行项：真实 Compose、服务器容器、Nacos 配置发布、实际实例注册与断线恢复、真实 Redis/Nacos/Dubbo 全链路演练。任务 §13 的演练仍需当次明确授权；不能由本次自动化测试推导真实部署已验证。
