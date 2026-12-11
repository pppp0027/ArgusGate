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
- `version`：非空时写入元数据 `argusgate.service.version`；
- `metadata`：每项使用 `key=value` 形式，最多 16 项。

元数据键必须匹配 `[A-Za-z0-9._-]{1,64}`，值长度为 `1..128`，不得包含空白或控制字符。以下保留键不得由用户覆盖：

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

- 完全相同的服务、分组、IP、端口和协议重复声明：去重；
- 同一服务、分组、IP 和端口声明不同协议：启动失败，因为 Nacos 实例身份冲突；
- 同一服务和协议声明不同端口：允许，表示同一进程暴露多个端点；
- 同一服务声明 HTTP 与 Dubbo：必须使用不同端口，demo 继续使用不同服务名。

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
- `registration.metadata` 是所有端点的默认元数据，注解元数据可覆盖同名非保留键；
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

不得在 Bean 构造、注解扫描或 Web Server 刚初始化时提前注册。Dubbo 服务导出属于 SmartLifecycle，必须在注册前完成；应用启动失败时不得留下已注册实例。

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

### 6.3 注册失败

fail-fast 模式：

- 任一端点创建客户端或注册失败，停止继续注册；
- 按相反顺序注销本轮已成功端点；
- 关闭 Nacos 客户端；
- 抛出固定、安全、无 SDK 异常 cause 的启动异常；
- 应用上下文关闭时不得重复注销或重复关闭客户端。

best-effort 模式：

- 每个端点只尝试一次，不启动后台重试线程；
- 成功端点保留并在关闭时注销；
- 失败端点记录服务名、协议和端口，不记录 SDK 异常文本；
- 全部失败时关闭客户端，应用仍可启动；
- 文档必须说明该模式可能出现“应用健康但网关无实例”，需要靠日志和服务目录监控发现。

配置错误、注解冲突、HTTP 端口不匹配和无端点属于编程或部署配置错误，不受 `fail-fast=false` 豁免，始终启动失败。

### 6.4 关闭顺序

注册器使用高优先级 SmartLifecycle 阶段，在 Dubbo 导出生命周期和 Web Server 优雅关闭完成前先注销：

1. 状态切换为 `CLOSING`，拒绝新的注册尝试；
2. 按注册的相反顺序逐个注销成功端点；
3. 单个注销失败只记录安全警告，继续注销其它端点；
4. 最后关闭 Nacos 客户端；
5. 状态切换为 `CLOSED`。

重复关闭、关闭与 Ready 事件并发、注册失败回滚后关闭都必须幂等。注销和客户端关闭不得在持有注册器锁时执行网络调用；状态转换和待注销快照在锁内完成，外部调用在锁外执行。

关闭后不得重新注册。迟到的 Ready 事件只能被忽略，不能复活客户端。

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
- 完全重复端点去重；
- 同一实例身份不同协议冲突；
- 服务名、分组、端口、权重和元数据非法值；
- 保留元数据键不可覆盖；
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
- fail-fast 部分失败时逆序回滚、关闭客户端并使启动失败；
- best-effort 部分失败时保留成功端点，全部失败时关闭客户端；
- 配置错误不受 best-effort 豁免；
- 关闭时逆序注销、继续处理单个注销失败、最后关闭客户端；
- 重复关闭、关闭后迟到 Ready、注册与关闭并发时不复活、不重复注销；
- 注销和客户端关闭不在注册器锁内执行；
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
- 应用就绪前不注册，启动失败不留下实例；
- fail-fast 部分失败完整回滚，best-effort 部分成功语义明确；
- 关闭先注销、后关闭客户端，重复关闭和迟到事件安全；
- 配置、注解冲突和端口错误在连接 Nacos 前被拒绝；
- 日志和异常不泄露凭据或 SDK 异常文本；
- demo HTTP 与 Dubbo 均通过 SDK 注册，自有 Nacos 注册代码和直接依赖已删除；
- SDK 不依赖 gateway-core、Dubbo、Redis、Netty 或 Spring Cloud；
- 全量 `mvn test` 通过，提交说明记录实际测试总数；
- `git diff --check` 通过；
- 文档如实记录真实 Compose 演练是否执行。

满足以上条件后，任务 010 可以按“代码与本地集成测试完成”关闭；真实部署验证仍是独立事项。
