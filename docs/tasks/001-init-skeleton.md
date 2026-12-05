# 任务 001：初始化六部分骨架

### 目标

在当前空仓库中创建可编译、可测试的 Maven 多模块骨架。本任务只做工程骨架，不实现任何网关业务功能。

### 前置条件

- 当前目录是新建的 `argus-gate` 仓库根目录；
- 目录中只有 `CLAUDE.md`、`docs/tasks/001-init-skeleton.md` 和 `.git/`；
- 如果发现其他业务代码或教程项目文件，立即停止并报告，不覆盖、不删除。

### 固定参数

- 项目名：`ArgusGate`
- 仓库目录：`argus-gate`
- GroupId：`com.pppp`
- 版本：`0.1.0-SNAPSHOT`
- 根包：`com.pppp.argusgate`
- Java：17
- Spring Boot：3.5.16
- 构建工具：Maven，父 POM 继承 `spring-boot-starter-parent`

### 必须创建的目录结构

```text
argus-gate/
├── pom.xml
├── README.md
├── CLAUDE.md                 # 已存在，不覆盖
├── .gitignore
├── docs/
│   ├── architecture.md
│   ├── config-reference.md
│   ├── benchmark.md
│   ├── fault-drills.md
│   └── tasks/
│       └── 001-init-skeleton.md
├── gateway-model/
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/pppp/argusgate/model/
│       └── test/java/com/pppp/argusgate/model/
├── gateway-core/
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/pppp/argusgate/core/
│       ├── main/resources/application.yml
│       └── test/java/com/pppp/argusgate/core/
├── gateway-center/
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/pppp/argusgate/center/
│       ├── main/resources/application.yml
│       └── test/java/com/pppp/argusgate/center/
├── gateway-sdk/
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/pppp/argusgate/sdk/
│       └── test/java/com/pppp/argusgate/sdk/
├── demo-provider/
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/pppp/argusgate/demo/
│       ├── main/resources/application.yml
│       └── test/java/com/pppp/argusgate/demo/
└── deploy/
    ├── docker-compose.yml
    └── .env.example
```

### POM 要求

根 `pom.xml`：

- `packaging` 为 `pom`；
- 父 POM 为 `spring-boot-starter-parent:3.5.16`；
- `java.version` 为 `17`，项目编码为 UTF-8；
- `<modules>` 只包含五个 Maven 模块：`gateway-model`、`gateway-core`、`gateway-center`、`gateway-sdk`、`demo-provider`；
- `deploy` 不是 Maven 模块，不写进 `<modules>`；
- 不在根 POM 给所有子模块强加业务依赖。

子模块依赖只允许以下范围：

| 模块 | 允许依赖 |
|---|---|
| `gateway-model` | 测试依赖 `spring-boot-starter-test` |
| `gateway-core` | `gateway-model`、`spring-boot-starter`、`netty-all`、`jackson-databind`、`spring-boot-starter-test` |
| `gateway-center` | `gateway-model`、`spring-boot-starter-web`、`spring-boot-starter-test` |
| `gateway-sdk` | `spring-boot-autoconfigure`、`spring-boot-starter-test` |
| `demo-provider` | `gateway-sdk`、`spring-boot-starter-web`、`spring-boot-starter-test` |

依赖版本由 Spring Boot 父 POM 管理，子模块不写死版本。本任务禁止加入 Nacos、Redis、Dubbo、MyBatis-Plus、Shiro、Fastjson。

### 占位类与冒烟测试

每个 Maven 模块只创建一个最小占位类和一个冒烟测试，类名固定如下：

| 模块 | 主代码类 | 测试类 |
|---|---|---|
| `gateway-model` | `com.pppp.argusgate.model.ModelModule` | `ModelModuleTest` |
| `gateway-core` | `com.pppp.argusgate.core.ArgusGateCoreApplication` | `ArgusGateCoreApplicationTest` |
| `gateway-center` | `com.pppp.argusgate.center.ArgusGateCenterApplication` | `ArgusGateCenterApplicationTest` |
| `gateway-sdk` | `com.pppp.argusgate.sdk.SdkModule` | `SdkModuleTest` |
| `demo-provider` | `com.pppp.argusgate.demo.DemoProviderApplication` | `DemoProviderApplicationTest` |

要求：

- 三个 Application 类使用 `@SpringBootApplication` 并提供 `main` 方法；
- `ModelModule`、`SdkModule` 只是普通占位类，不写业务逻辑；
- 冒烟测试只验证占位类可加载或 Spring 上下文可启动，不写空断言；
- 不创建路由、鉴权、限流、转发等业务类。

### 配置文件

- `gateway-core/src/main/resources/application.yml`：应用名 `argusgate-core`，`spring.main.web-application-type: none`，预留 `argusgate.server.port: 8080`；
- `gateway-center`：应用名 `argusgate-center`，端口 `8081`；
- `demo-provider`：应用名 `demo-provider`，端口 `8082`；
- 配置中不写任何密钥和真实地址。

### 其他文件

- `README.md`：项目定位、模块表、构建命令 `mvn test`、当前状态为骨架阶段；
- `.gitignore`：`target/`、`.idea/`、`*.iml`、`.env`、日志文件；
- `docs/architecture.md`：写模块职责、依赖方向、三个限界上下文和统一语言定义；
- `docs/config-reference.md`、`docs/benchmark.md`、`docs/fault-drills.md`：只写标题和“待对应任务补充”；
- `deploy/docker-compose.yml`：只写 `services: {}` 占位，不定义容器；
- `deploy/.env.example`：只写注释，不写真实值。

### 明确不做

- 不实现 Netty 服务端、路由、鉴权、限流、熔断、转发；
- 不接 Nacos、Redis、Dubbo、数据库；
- 不复制或读取任何教程项目；
- 不创建万能 `common` 模块；
- 不提交 Git。

### 验收

依次运行并报告结果：

```bash
mvn test
git status --short
find . -maxdepth 2 -type d | sort
```

验收标准：

1. `mvn test` 全部通过；
2. 五个 Maven 模块均参与构建，`deploy` 未被当作 Maven 模块；
3. 目录结构与本任务一致；
4. 没有业务功能代码和禁止依赖；
5. 汇报创建的文件清单、测试结果、仍需用户确认的问题。

如果 `mvn test` 失败，先定位并修复骨架问题；不要通过删除测试、跳过测试或降低 Java 版本来绕过。
