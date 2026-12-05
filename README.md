# ArgusGate

ArgusGate 是独立重写的 Java API / LLM 网关，目标是实现可讲清、可测试、可压测的网关核心链路。

当前状态：骨架阶段。已提供 Maven 多模块结构、最小应用入口和冒烟测试；网关业务功能尚未实现。

## 技术基线

Java 17、Spring Boot 3.5.16、Maven，根包为 `com.pppp.argusgate`，项目版本为 `0.1.0-SNAPSHOT`。

## 模块

| 部分 | 职责 | 项目内依赖 |
|---|---|---|
| `gateway-model` | 跨上下文共享的领域概念与契约 | 无 |
| `gateway-core` | 流量治理：入口、路由、鉴权、限流、熔断、转发 | `gateway-model` |
| `gateway-center` | 配置管理、版本发布与回滚 | `gateway-model` |
| `gateway-sdk` | 下游注解扫描与自动注册 | 无 |
| `demo-provider` | 示例下游应用 | `gateway-sdk` |
| `deploy` | 部署文件占位，不是 Maven 模块 | 无 |

上述职责是模块边界，骨架阶段不包含相应业务实现。`gateway-core` 当前没有 Netty 服务端，`argusgate.server.port` 仅为预留配置。

## 构建与测试

在仓库根目录运行，需要 Java 17、Maven 及访问依赖仓库的网络：

```bash
mvn test
```

该命令构建五个 Maven 模块，运行两个类加载测试和三个 Spring 上下文冒烟测试。

## 项目文档

- [项目规则](CLAUDE.md)
- [Git 提交说明规范](docs/commit-convention.md)
- [任务 001：初始化骨架](docs/tasks/001-init-skeleton.md)
- [架构与统一语言](docs/architecture.md)
- [配置参考](docs/config-reference.md)
- [压测记录](docs/benchmark.md)
- [故障演练](docs/fault-drills.md)
