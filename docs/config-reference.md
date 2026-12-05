# 配置参考

当前仅 `gateway-core` 提供网关配置，全部位于 `gateway-core/src/main/resources/application.yml`。配置在应用启动时完成校验；任一配置非法都会停止启动，并给出可定位的错误信息。配置中不填写密钥和真实生产地址。

## argusgate.server

| 配置项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `port` | int | `8080` | Netty HTTP 监听端口；`0` 表示由系统分配随机端口，主要用于测试 |
| `max-request-size` | DataSize | `1MB` | 单个请求体上限，超过返回 `413 PAYLOAD_TOO_LARGE`，且不会先完整聚合超大请求 |

`port` 必须为 `0` 到 `65535`。`max-request-size` 必须为正数且不超过 `2147483647B`。

## argusgate.upstream

| 配置项 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `connect-timeout` | Duration | `2s` | 与上游建立连接的超时时间 |
| `response-timeout` | Duration | `3s` | 从发起请求到完整接收响应体的总超时时间，超时返回 `504 GATEWAY_TIMEOUT` |

两个超时都必须至少为 `1ms`。

## argusgate.routes

静态路由列表。每条路由是数组中的一项，字段如下：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `route-id` | string | 是 | 路由唯一标识，不可为空，不可重复 |
| `path-pattern` | string | 是 | 精确路径（如 `/api/demo/health`）或以 `/**` 结尾的前缀模式（如 `/api/demo/**`）；只支持这两种形式 |
| `methods` | string[] | 是 | 允许的 HTTP 方法；写入时统一转为大写 |
| `upstream-uri` | URI | 是 | 上游目标，仅支持 `http` 或 `https` 的 origin 或基础路径；禁止用户名密码、查询参数和片段 |
| `strip-prefix` | int | 否（默认 `0`） | 转发前从请求路径移除的段数 |

匹配规则：

- 请求路径与优先级更高的路由优先，精确路径优先于前缀路径，更长前缀优先于更短前缀。
- 同一优先级的路径命中但方法不允许时返回 `405`，响应带 `Allow` 头；不会继续回退到更宽泛的路由。
- 前缀模式按路径段匹配：`/api/demo/**` 匹配 `/api/demo` 和 `/api/demo/...`，不匹配 `/api/demolition`。

示例：把 `/api/demo/**` 去掉前两段后转发到本地示例服务。

```yaml
argusgate:
  server:
    port: 8080
    max-request-size: 1MB
  upstream:
    connect-timeout: 2s
    response-timeout: 3s
  routes:
    - route-id: demo-http
      path-pattern: /api/demo/**
      methods: [GET, POST]
      upstream-uri: http://localhost:8082
      strip-prefix: 2
```

## 转发请求与响应头

- 网关透传端到端请求头、查询参数、请求方法和请求体；不转发逐跳头：`Connection`、`Keep-Alive`、`Proxy-Connection`、`TE`、`Trailer`、`Transfer-Encoding`、`Upgrade`，以及 `Connection` 头中列出的其他逐跳头。
- `Host`、`Content-Length` 由转发客户端重新生成。
- 网关生成或透传 `X-Trace-Id`：合法值只包含字母、数字、连字符和下划线，长度不超过 64；不合法或缺失时生成 UUID。
- 转发时追加 `X-Forwarded-For`，并设置 `X-Forwarded-Host`（来自客户端 `Host`）和 `X-Forwarded-Proto: http`。

## 转发与错误行为

- 连接超时、连接失败等上游不可达场景返回 `502 BAD_GATEWAY`。
- 上游在响应超时内未返回完整响应返回 `504 GATEWAY_TIMEOUT`。
- 下游正常返回的 4xx、5xx 状态码和响应体原样透传。
- 网关自身错误统一返回 JSON：`{"code":"...","message":"...","traceId":"..."}`，响应头包含 `X-Trace-Id`。

## 待后续任务补充

鉴权、限流、熔断、配置热更新、负载均衡和 LLM 相关配置尚未实现。
