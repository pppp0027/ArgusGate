# ArgusGate

ArgusGate 是独立重写的 Java API / LLM 网关，目标是实现可讲清、可测试、可压测的网关核心链路。

当前状态：最小 HTTP 转发链路已打通。客户端请求进入 `gateway-core` 的 Netty 服务端，按静态路由转发到 `demo-provider`，再返回下游状态码、响应头和响应体。鉴权、限流、熔断、动态配置、服务注册和 LLM 转发尚未实现。

## 技术基线

Java 17、Spring Boot 3.5.16、Maven，根包为 `com.pppp.argusgate`，项目版本为 `0.1.0-SNAPSHOT`。

## 模块

| 部分 | 职责 | 项目内依赖 |
|---|---|---|
| `gateway-model` | 跨上下文共享的领域概念与契约，当前包含 `Route` | 无 |
| `gateway-core` | 流量治理：Netty 入口、路由、鉴权、限流、熔断、转发；当前已实现入口、路由与 HTTP 转发 | `gateway-model` |
| `gateway-center` | 配置管理、版本发布与回滚（后续任务实现） | `gateway-model` |
| `gateway-sdk` | 下游注解扫描与自动注册（后续任务实现） | 无 |
| `demo-provider` | 示例下游应用，当前提供 `/echo/**` 回显接口 | `gateway-sdk` |
| `deploy` | 部署文件占位，不是 Maven 模块 | 无 |

## 构建与测试

在仓库根目录运行，需要 Java 17、Maven 及访问依赖仓库的网络：

```bash
mvn clean verify
```

测试覆盖路由匹配、配置校验、请求头策略、协议适配、服务端生命周期，以及使用随机端口的真实 HTTP 转发集成测试；不依赖固定端口或外部网络。

## 本地运行与验证

先打包两个应用：

```bash
mvn -pl demo-provider -am package -DskipTests
mvn -pl gateway-core -am package -DskipTests
```

在第一个终端启动示例下游：

```bash
java -jar demo-provider/target/demo-provider-0.1.0-SNAPSHOT.jar
```

在第二个终端启动网关：

```bash
java -jar gateway-core/target/gateway-core-0.1.0-SNAPSHOT.jar
```

网关监听 `8080`，示例下游监听 `8082`。验证转发：

```bash
curl -i 'http://localhost:8080/api/demo/echo/hello?name=argus'

curl -i -X POST 'http://localhost:8080/api/demo/echo' \
  -H 'Content-Type: application/json' \
  -d '{"message":"hello"}'

curl -i 'http://localhost:8080/not-found'
```

第一条请求会被转发为 `GET http://localhost:8082/echo/hello?name=argus`，第二条转发为 `POST /echo`。`/not-found` 返回网关的 JSON 404。

## 项目文档

- [项目规则](CLAUDE.md)
- [Git 提交说明规范](docs/commit-convention.md)
- [项目路线图](docs/roadmap.md)
- [任务 001：初始化骨架](docs/tasks/001-init-skeleton.md)
- [任务 002：最小 HTTP 转发](docs/tasks/002-minimal-http-forwarding.md)
- [架构与统一语言](docs/architecture.md)
- [配置参考](docs/config-reference.md)
- [压测记录](docs/benchmark.md)
- [故障演练](docs/fault-drills.md)
