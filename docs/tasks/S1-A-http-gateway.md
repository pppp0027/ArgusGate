# S1-A 通用 HTTP 入口

从 44051be 开始，按 SSE、来源地址、身份头、请求大小、Console 指标五个提交实施。仅在隔离环境使用测试上游，密钥由运行环境提供。验收包括首段阻塞红绿记录、断开取消、慢读、错误、JSON/下载/LLM 回归、独立限流、伪造头、上传峰值、分路由窗口、旧配置回退。沿用 ZhiMesh S1 第 6 节停止点，涉及收费或生产切换、SDK 启动改造、网关无法处理 SSE、密钥落库、内部契约或权限变更、旧客户端兼容阻塞时暂停并报告。

## 结构影响

- HTTP 订阅者负责首块、单批需求、超时与取消，复用 JDK HttpClient、ResponseStream 和 Netty 写出生命周期。使用 JDK 串行订阅回调和单批次 future 传递数据。LLM 协议、计费及其超时独立。
- 客户端地址由启动配置编译成只读信任规则，HTTP 头策略负责净化。保持业务 Authorization。
- Route 持有可选上限。聚合前按配置快照匹配，进程预算按在途大请求预留并在终态释放。配置存储沿用既有发布协议。
- Console 采样器沿用单线程采样与有界时间窗口，按已配置路由过滤；管理接口复用现有查询参数。沿用既有指标标签和客户端。

## 1.1 复现与回归

Ubuntu WSL2，JDK 17.0.21.1，Maven 3.9.12。原版 44051be 执行 `mvn -B -ntp clean verify`，1555 通过，失败和跳过均为 0。

```sh
mvn -B -ntp -pl gateway-core -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=HttpSseForwardingIntegrationTest#clientReceivesFirstChunkBeforeUpstreamIsReleased test
```

- RED，原生产代码只加上述测试。独立上游已 flush 并阻塞在放行闩锁，客户端读取首段出现 `[first SSE bytes while upstream is paused] MinimalFuture[Incomplete] ... within 2S ... TimeoutException`。1 失败，0 错误，测试方法 2.198 s。
- GREEN，同一命令和断言，1 通过，测试类 0.548 s。闩锁放行前按字节断言心跳、事件名、中文和 CRLF，放行后核对余下事件。
- 同一 Maven 命令替换选择器为 `HttpSse*Test,HttpForwardingIntegrationTest,ResilienceIntegrationTest,RequestCancellationIntegrationTest,Llm*Test,GatewayRequestProcessorTest,RateLimitIntegrationTest,RequestMetricsIntegrationTest`，175 通过，0 失败，0 跳过。包括慢写时暂停需求、空闲超时、客户端断开上游写失败、首段前截断返回 502、首段后截断无 JSON、查询参数二进制下载、JSON 和 LLM 流。

## 1.2 可信代理

沿用 1.1 的 Maven 命令，选择器为 `ClientIpResolverTest,RateLimitDimensionResolverTest,RateLimitIntegrationTest,HttpHeaderPolicyTest,HttpForwardingIntegrationTest,GatewayPropertiesTest,LlmGatewayIntegrationTest`，152 通过，失败和跳过均为 0。原版伪造地址拼接测试红 2 项。真实 Netty 限流入口经可信代理依次收到 200、200、429，直连伪造收到 200、429、429。覆盖 IPv4/IPv6、多字段链、CIDR、畸形代理和 X-Real-IP。

## 1.3 身份头

沿用 1.1 的 Maven 命令，选择器为 `HttpHeaderPolicyTest,HttpForwardingIntegrationTest,LlmGatewayIntegrationTest`，52 通过，失败和跳过均为 0。伪造请求在修复前命中 1 项失败。隔离上游检查重复混合大小写头和内部身份值已剥离，路由为 public、traceId 唯一，业务 Authorization 透传。清单见配置参考。

## 1.4 上传与并发

沿用 1.1 的 Maven 命令，选择器为 `GatewayConfigJsonCodecTest,GatewayRouteYamlValidatorTest,GatewayConfigOriginTest,GatewayPropertiesTest,RequestSizeIntegrationTest,HttpForwardingIntegrationTest,NettyHttpServerTest,GatewayHttpHandlerTest,ConfigUpdateIntegrationTest,RequestMetricsIntegrationTest,LlmGatewayIntegrationTest`，341 通过，失败和跳过均为 0。10 MiB 上传修复前返回 413，修复后 200。已覆盖 multipart 上游 10/20 MiB 拒绝、网关 22 MiB、分块超限、100 Continue、热更新与恢复默认。

每次 9 MiB 文件分块上传，闩锁保持在途。按 22 MiB 预留，预算 128 MiB。每 10 ms 采样同一测试 JVM 的堆和 direct BufferPool，包含客户端、网关、测试上游及前序测试分配。数值为该次运行的观测峰值，约束由放行数、拒绝数和释放后成功重传断言验证。

| 并发 | 放行 | 503 | 预留 MiB | 堆 MiB | direct MiB |
|---|---|---|---|---|---|
| 4 | 4 | 0 | 88 | 130 | 60 |
| 8 | 5 | 3 | 110 | 230 | 65 |
| 16 | 5 | 11 | 110 | 254 | 65 |

## 1.5 路由指标

沿用 1.1 的 Maven 命令，选择器为 `ConsoleMetricsSamplerTest,ConsoleMetricsWindowTest,ConsoleEndpointTest,RequestMetricsIntegrationTest,ManagementEndpointIntegrationTest`，19 通过，失败和跳过均为 0。选择 zhimesh 修复前读到全局 15 次，修复后读到 5 次。验证路由隔离、状态分布、直方图分位数、QPS、非法查询及过期。Dashboard 单测覆盖换路由、切窗口、回到全部路由。

隔离 Compose 使用 fake-llm、Redis、Nacos、PostgreSQL、两实例 demo-provider。Playwright 回放后，浏览器选择 demo-http，接口 `GET /actuator/console/metrics?window=5m&routeId=demo-http` 和页面均显示 11 次请求，200 共 5 次、429 共 6 次；峰值 QPS 2.2，P50 2.36 ms，P95 64.03 ms。切换 demo-dubbo-echo 显示空窗口，切回全部路由恢复 LLM 用量。任意路由名查询实测返回 400。

## 回退演练

使用本地 HTTP 测试上游、运行时生成的鉴权材料和相同业务端口。启动本次 clean verify 生成的 gateway-core JAR，示例路由显式设置 23068672 字节并得到 200。停止新进程、移除新配置字段、启动基线 44051be 构建的 JAR，原路由再次返回 200。最终一轮从停止到恢复共 5.864 秒，同步每 100 ms 直连探测成功 58/58。范围为隔离上游，ZhiMesh 实际业务切换归 S1-B。

## 本地验收

2026-12-26，Ubuntu 26.04 WSL2，Java 17.0.21.1、Maven 3.9.12、Node 22.22.1、Docker 29.8.2。以下测试最终运行失败、错误和跳过均为 0。

| 目录 | 命令 | 结果 |
|---|---|---|
| ArgusGate | `mvn -B -ntp clean verify` | 1574 通过 |
| ArgusGate | `mvn -B test` | 1574 通过 |
| ArgusGate | `lua5.1 gateway-core/src/test/lua/token-quota-contract.lua` | 1 份契约通过 |
| gateway-console | `npm ci --prefer-offline --no-audit`、`npm run build`、`npm run lint` | 完成，Vite 提示部分产物超过 500 kB |
| gateway-console | `npm test` | 7 文件、29 通过 |
| gateway-console | `npm run test:e2e -- --trace off` | 4 通过，15.5 秒 |
| ZhiMesh server，ca171d3f | `mvn -B -ntp clean verify` | 1089 通过，含 Failsafe 进程测试 |

本地 E2E 使用仓库 Compose 与 e2e overlay，在临时目录生成运行时配置，复用本地容器镜像，额外挂载本次打包的 JAR、dist 和 Nginx 配置。首次浏览器启动缺少 v1260，安装匹配版本后重跑全套。测试完成已清理隔离栈与临时凭证。远端 CI 与合并 SHA 以 PR 为准。
