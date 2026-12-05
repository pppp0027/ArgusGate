# ArgusGate 项目规则

## 项目定位

- 独立重写的 Java API / LLM 网关，目标是实现可讲清、可测试、可压测的网关核心链路。
- 不复制任何教程项目的代码、包名、类名、注释和目录组织；只借鉴通用架构思想。
- 根包固定为 `com.pppp.argusgate`。

## 技术基线

- Java 17、Spring Boot 3.5.16、Maven 多模块。
- 后续组件：Netty、Nacos、Redis、Dubbo 3、Micrometer/Prometheus。
- 未到对应任务时，不提前引入 Nacos、Redis、Dubbo、MyBatis-Plus 等依赖。

## 模块与依赖方向

- `gateway-model`：共享模型，不放万能工具类。
- `gateway-core`：Netty 入口、过滤器链、路由、鉴权、限流、熔断、转发；依赖 `gateway-model`。
- `gateway-center`：配置管理、版本发布与回滚；依赖 `gateway-model`，不参与请求转发。
- `gateway-sdk`：下游注解扫描与自动注册；不依赖 `gateway-core`。
- `demo-provider`：示例下游；依赖 `gateway-sdk`。
- `deploy`：部署文件，不是 Maven 模块。
- `gateway-core` 不依赖 `gateway-center`；不新建万能 `common` 模块。

## 轻量 DDD 规则

- 按限界上下文理解模块：`gateway-core` 是流量治理上下文，`gateway-center` 是配置管理上下文，`gateway-sdk` 是服务注册上下文；上下文之间只通过配置契约、注册元数据和公开接口通信，不调用对方内部类。
- 统一语言固定为 Route、Policy、ApiKey、Quota、ConfigVersion、UpstreamInstance；新概念先在 `docs/architecture.md` 定义，再进入代码。
- 领域规则与基础设施分离：路由匹配、配置校验、版本回滚、配额扣减、熔断状态转换等规则不依赖 Netty、Nacos、Redis、Dubbo 的具体 API；这些组件只做适配和执行。
- `gateway-model` 只放跨上下文共享的领域概念和契约，不放只有字段的万能 DTO 集合，也不放工具类；只被单个模块使用的模型留在该模块内。
- 模块内部按能力分包，如 `route`、`auth`、`ratelimit`、`circuit`、`invoker`、`registry`；不按 `controller/service/mapper` 机械分层。
- 配置管理可以使用聚合与版本模型表达发布、回滚和审计；网关请求热路径不强制套聚合根、仓储、领域事件，避免为概念增加层数和延迟。
- 新增抽象必须能指出它隔离了哪条领域规则或哪种基础设施变化；说不清的接口和中间层不加。

## 工作方式

- 每次只执行 `docs/tasks/` 下的一个任务文件。
- 动手前先列出将创建或修改的文件；范围外文件不改。
- 任务没有写明的功能不实现；遇到歧义先停下提问，不自行扩大范围。
- 新增功能必须带测试；改配置格式必须同步 `docs/config-reference.md`。
- 完成后运行任务指定的验收命令，并汇报改动文件、测试结果和未完成项。
- 不提交 Git，除非用户明确要求。
- 用户要求提交或撰写提交说明时，先读取并遵循 [Git 提交说明规范](docs/commit-convention.md)，统一使用 Conventional Commits、英文类型与范围、中文摘要。

## 代码约束

- Dubbo 等阻塞调用不能占用 Netty EventLoop，必须切到有界业务线程池。
- ByteBuf 引用计数必须正确释放，异常路径也要处理。
- 密钥和 API Key 明文不进代码、日志和仓库。
- 日志中的 API Key、Token 等敏感字段必须脱敏。
