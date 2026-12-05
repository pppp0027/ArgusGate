# 任务 002：最小 HTTP 转发链路

## 目标

打通第一条可运行的网关链路：客户端请求进入 `gateway-core` 的 Netty 服务端，网关按静态配置匹配路由，将请求转发到 `demo-provider`，再把下游状态码、响应头和响应体返回客户端。

本任务只验证入口、路由、转发和错误处理的基本骨架，不实现鉴权、限流、熔断、Nacos、Redis、Dubbo 或 LLM 功能。

## 前置条件

- 任务 001 的多模块骨架已完成，根目录执行 `mvn test` 通过。
- 先阅读根目录 `CLAUDE.md`、`docs/architecture.md` 和 `docs/roadmap.md`。
- 动手前列出将创建或修改的文件，等待用户确认后再实施。
- 不读取或复制任何教程项目代码。

## 固定行为

### 路由与转发

- `gateway-core` 监听 `argusgate.server.port`，默认 `8080`。
- 静态路由配置位于 `gateway-core/src/main/resources/application.yml`，至少包含一条路由：
  - `route-id: demo-http`
  - `path-pattern: /api/demo/**`
  - `methods: [GET, POST]`
  - `upstream-uri: http://localhost:8082`
  - `strip-prefix: 2`
- 请求 `/api/demo/echo/hello?name=argus` 转发为下游 `/echo/hello?name=argus`。
- 路由匹配支持精确路径和以 `/**` 结尾的前缀路径；多条路由同时匹配时，优先选择更具体的路径。路径匹配但方法不匹配时返回 `405`，并带 `Allow` 响应头。
- 转发保留请求方法、查询参数、请求体和必要的端到端请求头。
- 不转发逐跳头，包括 `Connection`、`Keep-Alive`、`Proxy-Connection`、`TE`、`Trailer`、`Transfer-Encoding`、`Upgrade`；`Host` 和 `Content-Length` 由 HTTP 客户端根据新请求生成。
- 网关生成或透传 `X-Trace-Id`：客户端传入合法值时透传并在响应中返回；未传入时生成 UUID。合法值只允许字母、数字、连字符和下划线，长度不超过 64。
- 转发时增加 `X-Forwarded-For`、`X-Forwarded-Host` 和 `X-Forwarded-Proto: http`。已有 `X-Forwarded-For` 时追加客户端地址，不覆盖原值。

### demo-provider

- 新增回显接口，支持 `GET` 和 `POST /echo/**`。
- 响应为 JSON，至少包含请求方法、路径、查询参数、请求体，以及收到的 `X-Trace-Id` 和 `X-Forwarded-For`。
- demo 接口只用于验证转发，不引入数据库或业务状态。

### 错误处理

网关自身产生的错误统一返回 JSON：

```json
{
  "code": "ROUTE_NOT_FOUND",
  "message": "route not found",
  "traceId": "..."
}
```

至少覆盖：

| 场景 | 状态码 | code |
|---|---:|---|
| 请求格式非法 | 400 | `BAD_REQUEST` |
| 路由不存在 | 404 | `ROUTE_NOT_FOUND` |
| 方法不允许 | 405 | `METHOD_NOT_ALLOWED` |
| 请求体超过上限 | 413 | `PAYLOAD_TOO_LARGE` |
| 下游连接失败或响应异常 | 502 | `BAD_GATEWAY` |
| 下游响应超时 | 504 | `GATEWAY_TIMEOUT` |

下游正常返回的 4xx、5xx 状态码和响应体应原样透传，不改写成网关错误。错误响应不包含堆栈、内部地址或敏感信息。

### 资源与生命周期

- 普通请求体上限可配置，默认 `1MB`；超限返回 `413`，不能把超大请求完整聚合到内存后再判断。
- 下游连接超时和响应超时可配置，默认值分别为 `2s` 和 `3s`。
- 支持 HTTP Keep-Alive；响应必须设置正确的 `Content-Length` 或等价的完整帧边界。
- Netty 服务端随 Spring 应用启动和停止；停止时先停止接收新连接，再在有限时间内关闭 EventLoopGroup。
- ByteBuf 在正常、异常和提前返回路径都必须正确释放。优先使用 Netty 聚合器和自动释放机制；手动保留引用时必须说明原因并保证释放。
- HTTP 转发使用异步客户端或等价的非阻塞方式，不在 Netty EventLoop 中执行阻塞等待。

## 结构要求

按能力组织代码，建议边界如下；类名可根据实现需要微调，但不要把所有逻辑堆进一个 Handler：

```text
gateway-model/
  route/                 # 跨上下文共享的 Route 契约与校验
gateway-core/
  config/                # 网关配置属性
  server/                # Netty 服务端、Pipeline、生命周期
  handler/               # Netty 请求与网关内部请求模型之间的适配
  route/                 # 路由表与匹配规则
  invoker/               # HTTP 上游调用
  error/                 # 网关错误码与异常
demo-provider/
  demo/                  # 回显接口
```

具体要求：

- 路由匹配规则不依赖 Netty 的 `HttpRequest` 类型，应能用普通单元测试验证。
- Netty Handler 只负责协议适配、调用网关处理逻辑和写回响应，不直接实现路由算法与 HTTP 客户端细节。
- 上游调用与路由匹配分离；后续增加 Dubbo 时，不需要重写 Netty 入口。
- 配置对象在启动时完成校验：路由 ID 不重复、路径模式合法、上游 URI 为 `http` 或 `https`、超时和请求大小为正数。配置非法时应用启动失败，并给出可定位的错误信息。
- 不新增 Nacos、Redis、Dubbo、MyBatis-Plus 等依赖。优先使用现有 Netty、Jackson 和 JDK HTTP 客户端。
- 不创建万能 `common` 包或无边界价值的工具类集合。

## 测试要求

至少包含以下自动化测试：

1. 路由匹配：精确路径、前缀路径、方法不匹配、更具体路径优先、`strip-prefix` 结果。
2. 配置校验：重复路由 ID、非法路径、非法上游 URI、非正超时。
3. 转发集成测试：启动随机端口的测试上游和网关，验证 GET 查询参数、POST 请求体、请求头、状态码和响应体透传。
4. 错误路径：路由不存在返回 404，方法不允许返回 405，请求体超限返回 413，下游不可达返回 502，下游超时返回 504。
5. traceId：未传入时生成，合法值透传，非法值被替换。
6. demo-provider 回显接口测试。

集成测试不得依赖固定端口 `8080`、`8082`，也不得依赖外部网络。

## 文档更新

- 更新 `README.md`：当前状态改为最小 HTTP 转发已打通，并给出启动与 curl 验证命令。
- 更新 `docs/config-reference.md`：记录本任务新增的配置项、默认值和示例。
- 更新 `docs/architecture.md`：补充本任务实际落地的请求链路和线程边界，不提前宣称未实现功能。

## 明确不做

- 不实现 API Key、JWT、限流、熔断、重试、负载均衡和灰度路由。
- 不接 Nacos、Redis、Dubbo、数据库和 Prometheus。
- 不实现配置热更新、配置中心和 SDK 注册。
- 不实现 SSE、WebSocket 和 LLM 转发。
- 不提交 Git，除非用户明确要求。

## 验收

依次运行并报告结果：

```bash
mvn test
git status --short
```

手动验证时，先启动 `demo-provider`，再启动 `gateway-core`，然后执行：

```bash
curl -i 'http://localhost:8080/api/demo/echo/hello?name=argus'
curl -i -X POST 'http://localhost:8080/api/demo/echo' \
  -H 'Content-Type: application/json' \
  -d '{"message":"hello"}'
curl -i 'http://localhost:8080/not-found'
```

验收标准：

1. `mvn test` 全部通过。
2. GET 和 POST 请求能经网关到达 demo-provider，路径改写、查询参数、请求体和 traceId 正确。
3. 404、405、413、502、504 路径有自动化测试覆盖。
4. 没有提前引入范围外依赖和功能。
5. 汇报改动文件、测试结果、手动验证结果和未完成项。
