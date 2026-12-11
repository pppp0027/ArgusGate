# 本地 Nacos 配置与服务发现

本目录保留任务 005 的 Nacos 操作步骤与历史演练记录；当前网关已支持任务 007 的路由超时、有限重试、熔断及实例被动健康，新的故障演练入口为 [docs/fault-drills.md](../../docs/fault-drills.md)。Nacos Server/Java SDK 固定为 3.3.0，不使用 Spring Cloud Alibaba。Compose 是 standalone 单节点，启用鉴权，仅向 `127.0.0.1` 发布 `8848`（客户端 HTTP）、`9848`（客户端 gRPC）、`18080`（容器控制台 `8080`）。网关仍监听 `8080`。

任务 009 已在本目录主示例加入四条 Dubbo 路由；以下新步骤仅为操作说明，新增 Dubbo 的真实 Compose/Nacos 发布、实例注册与故障演练尚未执行，需用户当次明确批准。任务 010 已将 demo 注册迁移到 `gateway-sdk`，代码与本地集成测试完成，本次真实 Compose/Nacos/Redis/Dubbo 演练也未执行。第 9 节仍是任务 005 的历史记录，不涵盖 Dubbo 或 SDK 自动注册迁移。

Nacos 只能运行在可信内网。本 Compose 仅供本机开发，缺少生产所需的 TLS、集群、外部存储和安全运维配置，不可直接用于生产。不要打印 `docker compose config`、容器环境或客户端 Properties，它们可能包含凭据；不要开启 shell 的 `set -x`。以下步骤是操作说明，**不是已执行的验收结果**。

## 1. 生成临时密钥并启动 Nacos

在仓库根目录、同一个 Bash 终端运行。需要 Docker/Compose、Java 17、Maven、OpenSSL、Python 3 和 curl。

```bash
set +x
umask 077
export NACOS_AUTH_TOKEN="$(openssl rand -base64 48)"
export NACOS_AUTH_IDENTITY_KEY="local-$(openssl rand -hex 12)"
export NACOS_AUTH_IDENTITY_VALUE="$(openssl rand -hex 32)"

docker compose -f deploy/nacos/docker-compose.yml up -d
```

命令将随机值保存在当前 shell 环境中，不输出真值。Token 是至少 32 随机字节的 Base64。Compose 对三个变量均使用 `${VAR:?}` 强制注入，未设置或为空时直接失败，没有可用的默认密钥。容器重建时应保留本次环境值；不要在演练中随意更换 Token 或身份值。数据保存在命名卷中，普通 `stop/start` 保留数据；`down -v` 会删除本地配置和管理员信息，仅在确实需要重置时使用。

首次拉取镜像和 Maven 依赖需要网络。等待容器就绪后，打开 <http://127.0.0.1:18080/index.html>。Nacos 3 首次进入控制台会引导为管理员 `nacos` 设置密码，按页面完成初始化，再登录；不要假设存在默认管理员密码。已有数据卷时使用此前初始化的密码。管理员仅用于本地演练，生产应另建最小权限账号。

在当前 shell 中输入同一管理员密码，不回显、不将它写入命令历史：

```bash
export NACOS_SERVER_ADDR=127.0.0.1:8848
export NACOS_NAMESPACE=public
export NACOS_USERNAME=nacos
IFS= read -r -s -p 'Nacos password: ' NACOS_PASSWORD
printf '\n'
export NACOS_PASSWORD
export ARGUSGATE_NACOS_ENABLED=true
```

`NACOS_NAMESPACE` 使用 namespace ID，默认 `public`。SDK 连接 `8848` 并通过偏移 `+1000` 连接 `9848`，不能将 `18080` 控制台地址填为 `NACOS_SERVER_ADDR`。控制台首次初始化说明来自 [Nacos 官方 Docker 快速开始](https://nacos.io/en/docs/v3.0/quickstart/quick-start-docker/)，镜像端口布局可对照 [官方 3.3.0 Compose 示例](https://github.com/nacos-group/nacos-docker/blob/v3.3.0/example/standalone-derby.yaml)；本目录显式额外开启客户端鉴权。

## 2. 生成 Key 并发布完整 JSON

仓库示例 `argusgate-gateway.json` 的 `key-hash` 是**故意不满足哈希格式的不可用占位符**，直接发布会被网关拒绝，必须先替换。本地生成随机客户端 Key，再把 SHA-256 写入仓库外的临时文件；Key 明文只留在 shell 变量，不传给网关或写入文件。

```bash
ARGUSGATE_LOCAL_KEY="$(openssl rand -hex 32)"
ARGUSGATE_NACOS_WORK="$(mktemp -d)"
export ARGUSGATE_NACOS_WORK
DEMO_API_KEY_HASH="$(printf '%s' "$ARGUSGATE_LOCAL_KEY" | sha256sum | cut -d ' ' -f 1)" \
python3 -I - <<'PY'
import json
import os
from pathlib import Path
source = Path('deploy/nacos/argusgate-gateway.json')
config = json.loads(source.read_text())
config['api-keys'][0]['key-hash'] = os.environ['DEMO_API_KEY_HASH']
Path(os.environ['ARGUSGATE_NACOS_WORK'], 'argusgate-gateway.json').write_text(
    json.dumps(config, ensure_ascii=False, indent=2) + '\n')
PY
```

在控制台 `public` 命名空间的配置管理中，新建 `Data ID=argusgate-gateway.json`、`Group=ARGUSGATE`、格式 JSON；将临时文件中的完整 JSON 填入并发布。保持文件本地，不把真实哈希粘贴进验收记录、聊天或仓库。路由 `demo-http` 将 `/api/demo/**` 去掉前两段后转发到 `lb://demo-provider`，仅允许 GET/POST，使用 `API_KEY`。

网关启用 Nacos 后仅从 Nacos 加载路由与 Key。配置缺失、空、非法、读取失败或服务端不可达都使网关启动失败；不得依赖 YAML 或 SDK 磁盘缓存兜底。JSON 必须整份发布，含 `schemaVersion=1`、`routes`、`api-keys`，未知字段和重复字段会被拒绝。路由可选的 `resilience` 与限流策略随完整配置热更新；时长用 `timeout-ms`、`initial-backoff-ms` 等整数毫秒字段，具体必填项和范围见 [配置参考](../../docs/config-reference.md)。HTTP 示例不加入 `resilience`，保持全局超时、一次调用、不启用熔断；新增 Dubbo `delay` 路由配置 `timeout-ms=100` 用于超时检查，其余 Dubbo 路由使用全局超时。示例不配置重试，`lb://` 与 Dubbo 实例仍受默认被动健康约束。四条 Dubbo 路由均使用 POST、`strip-prefix=0`、独立服务名 `demo-dubbo-provider` 与固定接口 `com.pppp.argusgate.demo.dubbo.DemoEchoService`，Key 权限已同步包含对应路由 ID。

## 3. 启动网关和两个 demo 实例

注册 IP 必须由部署环境明确提供。以下两个进程与网关运行在同一主机，因此显式使用回环地址；跨主机部署必须改为网关可达的真实 IP。SDK 不自动猜测地址，也不发布路由，步骤 2 的网关配置仍需单独发布。

先打包：

```bash
export DEMO_NACOS_IP=127.0.0.1
mvn -pl demo-provider -am package -DskipTests
mvn -pl gateway-core -am package -DskipTests

SERVER_PORT=8082 DEMO_NACOS_WEIGHT=5 DEMO_DUBBO_ENABLED=true DEMO_DUBBO_PORT=20880 \
  java -jar demo-provider/target/demo-provider-0.1.0-SNAPSHOT.jar \
  > "$ARGUSGATE_NACOS_WORK/demo-8082.log" 2>&1 &
ARGUSGATE_DEMO_A_PID=$!
SERVER_PORT=8083 DEMO_NACOS_WEIGHT=1 DEMO_DUBBO_ENABLED=true DEMO_DUBBO_PORT=20881 \
  java -jar demo-provider/target/demo-provider-0.1.0-SNAPSHOT.jar \
  > "$ARGUSGATE_NACOS_WORK/demo-8083.log" 2>&1 &
ARGUSGATE_DEMO_B_PID=$!
java -jar gateway-core/target/gateway-core-0.1.0-SNAPSHOT.jar \
  > "$ARGUSGATE_NACOS_WORK/gateway.log" 2>&1 &
ARGUSGATE_GATEWAY_PID=$!
```

等待每个 demo 的 `ArgusGate SDK registered` 安全日志及网关监听成功日志，在控制台服务管理中确认 `DEFAULT_GROUP@@demo-provider` 有 `127.0.0.1:8082`、`127.0.0.1:8083` 两个健康、启用的临时实例，权重分别为 `5`、`1`，元数据含 `scheme=http` 与 `argusgate.sdk.version=1`。demo 不再自行创建 NamingService，HTTP 与 RPC 由同一个 SDK 客户端在主应用 Ready 后注册。注册异常使用固定安全错误，不附带外部异常文本、cause、堆栈或凭据。

同时确认 `DEFAULT_GROUP@@demo-dubbo-provider` 有 `127.0.0.1:20880`、`127.0.0.1:20881` 两个健康临时实例，元数据含 `scheme=dubbo` 与 `argusgate.sdk.version=1`，权重同样为 5、1。本机两个进程共用网络命名空间，因此 RPC 端口必须不同；完整 Compose 复用现有两个 demo 容器，它们各自可用容器内 `20880`，且不发布 RPC 宿主机端口。HTTP `DEMO_NACOS_PORT` 仍只断言 HTTP 实际监听端口；RPC 注解与导出共同使用 `argusgate.demo.dubbo.port`，必须为预先配置的实际端口 `1..65535`，SDK 不支持随机端口导出后回填。开启 Dubbo 时要求 SDK enabled，导出失败不会发起注册。

同一个 `service/group` 的全部端点通过 Nacos `batchRegisterInstance` 一次提交，两个不同名服务形成两组。默认 `fail-fast=true`：失败整组先尽力清理，成功组逆序回滚，最后关闭客户端并使启动失败；应用失败关闭时取消 Dubbo 导出。显式设置 `argusgate.sdk.fail-fast=false` 时，成功组保留、失败整组清理后继续，不增加 SDK 后台重试；此时应用健康不代表网关已有实例，应分别检查日志和服务目录。失败响应可能丢失，注销与关闭也可能失败，不能声称远端立即零残留，临时实例可能依赖会话终止或心跳过期移除。

正常关闭按成功组逆序注销，组内端点也逆序，再关闭共享客户端，之后才取消 Dubbo 导出并停止 Web Server。严格顺序以 SDK 在 Spring `spring.lifecycle.timeout-per-shutdown-phase` 内完成清理为前提；在途操作未返回时不提前报告停止完成，阶段超时后 Spring 可能继续其它生命周期。SDK 不增加专用超时或重试配置。

### demo 启动参数

| 配置 | 环境变量 | 默认值 / 约束 |
|---|---|---|
| `argusgate.sdk.enabled` | `ARGUSGATE_NACOS_ENABLED` | `false`；禁用时不扫描、不创建注册器或客户端，本地 HTTP 行为不变 |
| `argusgate.sdk.fail-fast` | 可用标准 Spring 属性覆盖 | `true`；false 保留成功组、清理失败整组，不新增后台重试 |
| `argusgate.sdk.nacos.server-addr` | `NACOS_SERVER_ADDR` | `127.0.0.1:8848`；一个或逗号分隔的 `host:port`，支持方括号 IPv6 |
| `argusgate.sdk.nacos.namespace` | `NACOS_NAMESPACE` | `public`；非空 namespace ID |
| `argusgate.sdk.nacos.username` | `NACOS_USERNAME` | 无默认凭据；启用时必填 |
| `argusgate.sdk.nacos.password` | `NACOS_PASSWORD` | 无默认凭据；启用时必填，错误不回显值 |
| `argusgate.demo.http.service-name` | `DEMO_NACOS_SERVICE_NAME` | `demo-provider`；字母、数字、点、下划线、连字符 |
| `argusgate.sdk.registration.group` | `DEMO_NACOS_GROUP` | `DEFAULT_GROUP`；非空、最多 128 个字母、数字、点、下划线或连字符；必须与网关 `argusgate.nacos.discovery.group` 相同 |
| `argusgate.sdk.registration.ip` | `DEMO_NACOS_IP` | demo 本地映射默认 `127.0.0.1`；SDK 自身无默认 IP，部署时须显式提供可达 IPv4/IPv6 字面量 |
| `argusgate.demo.http.port` | `DEMO_NACOS_PORT` | 空时使用主 Web Server 实际端口；显式声明必须为 1～65535 且与实际端口相同 |
| `argusgate.sdk.registration.weight` | `DEMO_NACOS_WEIGHT` | `1.0`；HTTP/RPC 共用有限正数权重 |
| `server.port` | `SERVER_PORT` | `8082`；可设 `0` 由操作系统分配，HTTP 注册仍用实际端口 |
| `argusgate.demo.dubbo.enabled` | `DEMO_DUBBO_ENABLED` | `false`；开启时要求 SDK enabled |
| `argusgate.demo.dubbo.port` | `DEMO_DUBBO_PORT` | `20880`；仅 1～65535，不支持随机端口回填 |
| `argusgate.demo.dubbo.service-name` | `DEMO_DUBBO_SERVICE_NAME` | `demo-dubbo-provider`；安全服务名且不得等于 HTTP 服务名 |

注册 group 默认为 `DEFAULT_GROUP`，可通过 `DEMO_NACOS_GROUP` 修改，注册与注销使用同一配置分组。启用注册时，demo 的 `DEMO_NACOS_GROUP` 必须与网关 `argusgate.nacos.discovery.group` 相同；只改一侧会导致网关看不到实例并返回 503。分组在创建客户端前校验。以上是新的生效 Spring 属性映射，旧环境变量名保持兼容，旧 demo 的 `argusgate.nacos.registration.*` 不再生效。HTTP 与 Dubbo 的 `@ArgusGateService` 读取与绑定/导出相同的生效属性，SDK 自动配置完成扫描、校验与共享客户端注册；注解字段、元数据限制和重复端点冲突规则见 [配置参考](../../docs/config-reference.md#argusgatesdk下游自动注册)。Dubbo 使用固定 3.3.7 核心 API、`dubbo` 协议和程序化 `ServiceConfig`，没有 starter 或 Dubbo 注册中心；只有 Dubbo 端点的下游接入 SDK 时无需 Web 依赖。显式注册端口不是端口映射功能，跨主机须配置可达 IP。demo 保留启动前禁用 Nacos 默认文件日志与控制台敏感值替换；不要分享外部客户端原始日志或凭据。

## 4. 收集安全的请求与分布证据

在持有 Key 的同一 shell 定义请求函数。通过标准输入传 curl header，避免把 Key 放进 curl 命令行；不要使用 `-v` 或 trace 选项。

```bash
argusgate_request() {
  printf 'header = "X-API-Key: %s"\n' "$ARGUSGATE_LOCAL_KEY" |
    curl --silent --show-error --config - "$@"
}
argusgate_request -i http://127.0.0.1:8080/api/demo/echo

for argusgate_i in $(seq 1 600); do
  argusgate_request --output /dev/null --write-out '%{http_code}\n' \
    "http://127.0.0.1:8080/api/demo/echo/distribution-$argusgate_i"
done > "$ARGUSGATE_NACOS_WORK/statuses.txt"
```

Dubbo 请求同样通过上述函数发送 JSON 参数数组，以下状态和结果为待验证预期：

```bash
# 200，JSON "echo:hello"
argusgate_request -i -H 'Content-Type: application/json' --data '["hello"]' \
  http://127.0.0.1:8080/api/dubbo/echo
# 200，JSON 5
argusgate_request -i -H 'Content-Type: application/json' --data '[2,3]' \
  http://127.0.0.1:8080/api/dubbo/add
# 400，参数类型错误
argusgate_request -i -H 'Content-Type: application/json' --data '["2",3]' \
  http://127.0.0.1:8080/api/dubbo/add
# 502，Provider 业务异常
argusgate_request -i -H 'Content-Type: application/json' --data '[]' \
  http://127.0.0.1:8080/api/dubbo/fail
# 504，delay 路由时限为 100ms
argusgate_request -i -H 'Content-Type: application/json' --data '[1000]' \
  http://127.0.0.1:8080/api/dubbo/delay
```

后续停止 demo B 会同时注销 `8083` HTTP 与 `20881` RPC 实例；等待两个目录收敛后重复 Dubbo echo/add，按访问日志确认改选 A，记录传播期间实际错误。热更新可修改或删除 Dubbo 路由（删除时同步移除 Key 的权限），对照新请求行为和快照版本；重启 B、恢复完整配置后再清理。Dubbo 实例选择仍由网关自己的 ServiceDirectory、负载均衡与容错负责；直连泛化调用使用 failfast、Dubbo retries=0，不引入第二套发现或重试。任何真实结果只在获批并执行后另行追加记录。

请求回显不含实例端口，不要把单次 200 当成负载均衡证据。使用网关访问日志中的上游服务/稳定实例标识，筛选 `/api/demo/echo/distribution-` 这 600 条请求，按实例标识计数并记录：实例集合与权重、总次数、每个实例次数、实际比例、非 200 次数、采样时的 configVersion。固定健康实例 `5:1` 且无其他流量时，一个完整 6 次周期应为 5/1，600 次应为 500/100；若采样时实例仍在同步或变化，等待稳定后重新采样并说明原因，不能改写结果迎合预期。

归档仅保存以上聚合计数和经筛选的安全日志字段（traceId、configVersion、routeId、状态、上游服务、实例标识、摘要短前缀、同步状态/时间），不要归档原始 JSON、请求头、Key 明文/完整哈希或容器环境。原始本地日志可能含 SDK 输出，分享前必须检查。

## 5. 单实例下线、重上线与全部下线

```bash
kill -TERM "$ARGUSGATE_DEMO_B_PID"
```

等待控制台和网关目录确认 8083 已移除，再采样新路径前缀（例如 `/api/demo/echo/only-a-1` 至 `only-a-120`），记录 120 次全部选择 8082。注销传播期间可能短暂 502；记录实际收敛耗时，不能把它误认为无健康实例。重启 B 可使用步骤 3 的命令；要演练权重变化，可设 `DEMO_NACOS_WEIGHT=3` 重启，再在稳定目录后采样验证新的 5:3 比例，记录实际分布。

停止剩余 demo（如 B 已重启则一并停止），等待目录变为空后请求：

```bash
kill -TERM "$ARGUSGATE_DEMO_A_PID"
# 若 B 已重新启动，另执行 kill -TERM "$ARGUSGATE_DEMO_B_PID"
argusgate_request -i http://127.0.0.1:8080/api/demo/echo/no-instances
```

应得到 `503`、JSON `code=SERVICE_UNAVAILABLE` 和 `X-Trace-Id`，错误响应不包含 Nacos 地址或实例列表。尚未传播下线但实际调用不可达实例时，连接失败仍映射为 502、响应超时仍映射为 504；未配置 `resilience.retry` 不重试，但被动健康会按连续失败摘除实例。配置重试后也仅限安全方法与明确的瞬时失败。全部正常注销使目录变空，没有真实调用，不记熔断失败，不能据此证明 `CIRCUIT_OPEN`；静态死目标或持久假实例的专门演练见 [故障演练](../../docs/fault-drills.md)。不实现主动探活。

## 6. 合法、非法、重复配置与收敛

在控制台编辑步骤 2 的完整 JSON，保持 Key 不变：

1. 记录当前版本和来源修订摘要短前缀。给 `routes` 增加 `demo-alt`：路径 `/api/alt/**`、方法 GET/POST、`lb://demo-provider`、`strip-prefix=2`、`API_KEY`；把 `demo-alt` 加到现有 Key 的 `allowed-routes`。发布后用 `/api/alt/echo` 验证无需重启即生效，并记录新版本和路由数量。
2. 再次发布**字节完全相同**的内容，记录版本和来源修订标识均不变。控制台若不发送相同内容，记录这一限制；重复通知的确定行为由自动化测试补充，不能声称已收到重复通知。
3. 备份本地合法 JSON 为 A；发布 `schemaVersion=999` 的非法 B，等待安全拒绝日志，验证 A 的路径与 Key 仍可用、版本不变。原样再次发布 B，不应反复解析或刷新同类拒绝日志；然后发布原样 A，版本应仍不变。
4. 连续发布合法 A、非法 B、内容不同的合法 C，记录最终路由、来源摘要和版本收敛到 C；B 不消耗版本。短时合并可能跳过未处理的中间内容。合法 A→C 成功后再次发布 A，则应生成下一成功版本。
5. 非法 JSON 字段、未知字段、错误类型等拒绝规则和通知合并竞态由脱离真实 Nacos 的自动化测试固定时序验证；手动记录实际发布的内容标签和最终状态，避免把手工点击顺序当成确定性并发证据。

## 7. Nacos 运行中断连与恢复

先恢复至少一个 demo，确认网关已同步健康实例。为证明静态路由也能在断连期间工作，在 Nacos 完整配置中额外增加 `demo-static`：`/api/static/**`、GET/POST、`http://127.0.0.1:8082`、`strip-prefix=2`、`API_KEY`，同时把该路由 ID 加入 Key 权限；等待版本生效。

```bash
docker compose -f deploy/nacos/docker-compose.yml stop nacos
argusgate_request -i http://127.0.0.1:8080/api/demo/echo/disconnected
argusgate_request -i http://127.0.0.1:8080/api/static/echo/disconnected
```

网关应继续运行，保留旧配置和最后一次健康实例列表；上游仍在线时两个请求应成功。记录配置监听与发现订阅各自的断连状态及最后成功同步时间，确认没有高频重复错误。在 Nacos 离线期间停止一个 demo，旧目录可能仍选中该地址；当前版本未配置重试时先得到 502/504，达到被动健康阈值后摘除该实例，其他可用实例继续承接。配置安全重试后也可能由其他实例恢复为 200，应结合 `upstreamAttempts` 与健康变化日志判断。目录列表不能因注册中心断连而清空；首次尝试确实没有可选实例时才返回 `SERVICE_UNAVAILABLE`。保留一个存活 demo 继续演练。第 9 节的 15/9 分布是任务 005 当时的历史观测，不用新行为改写它。

```bash
docker compose -f deploy/nacos/docker-compose.yml start nacos
```

等待 SDK 自动重连，在控制台发布一份内容不同的合法完整配置，并调整一个实例权重或启动/停止实例；记录网关自动收敛到最新配置及实例列表，无需重启。重复发布相同配置/恢复前原配置时，版本不应无故增加。对最终稳定实例集合再次采样并记录实际分布。

另可在 Nacos 停止期间尝试新启动网关，证明即使存在 SDK 磁盘缓存也不能成功启动；先停止原网关或覆盖监听端口，避免把端口冲突误判为远程读取失败。缺凭据、缺配置和非法初始配置同样应启动失败，错误记录只含字段位置和安全原因。

## 8. 清理与验收记录

先停止仍运行的网关与 demo，再停止容器：

```bash
# 仅对仍属于本次演练且仍在运行的 PID 执行 kill -TERM。
docker compose -f deploy/nacos/docker-compose.yml stop nacos
unset NACOS_PASSWORD NACOS_USERNAME ARGUSGATE_LOCAL_KEY
unset NACOS_AUTH_TOKEN NACOS_AUTH_IDENTITY_KEY NACOS_AUTH_IDENTITY_VALUE
unset ARGUSGATE_NACOS_ENABLED NACOS_SERVER_ADDR NACOS_NAMESPACE DEMO_NACOS_IP
```

查看并筛选临时目录中的证据后自行清理本次 `$ARGUSGATE_NACOS_WORK`，不将真实凭据、哈希或完整配置纳入 Git。

实际验收记录在下方第 9 节，包含日期、测试结果、权重/选择总数/实际分布、单实例与全部实例下线结果、合法/非法/重复发布版本、断连/恢复日志及未完成项。自动化验收由主线程统一运行 `mvn test`、`git diff --check`、`git status --short`；测试不依赖真实 Nacos，Compose 和手动演练单独记录。

## 9. 本次执行记录（2026-12-05）

以下为本机实际执行结果，未记录密码、Token、API Key 明文或完整哈希。环境：Java 17.0.21.1、Maven 3.9.12、Docker 29.8.2、Compose 5.5.1、Nacos Server/Java SDK 3.3.0。

### 自动化

- 真实演练当时运行 `mvn test`：388 个测试全部通过（gateway-model 51、gateway-core 292、gateway-center 1、gateway-sdk 1、demo-provider 43），0 失败、0 错误、0 跳过。任务 005 最终实现提交 `2272549` 记录为 `mvn -B test` 397 个测试全部通过；397 属于最终提交阶段，不是本次演练当时的运行结果。
- 配置竞态、双摘要、通知合并、退避与单飞、实例目录并发、SWRR 并发分布、502/504/503 映射均由不依赖真实 Nacos 的测试覆盖。自动化测试未连接本机或外部 Nacos。

### 启动与配置热更新

- 镜像从 `docker.m.daocloud.io/nacos/nacos-server:v3.3.0` 拉取后在本机标记为 `nacos/nacos-server:v3.3.0`（摘要短前缀 `bf18e41d09ef`），再按 Compose 启动；Docker Hub 直连在此网络下长时间无进展，只能使用本机已配置的镜像源。Compose 文件本身未改为镜像地址。
- 管理员通过控制台同款 API 初始化：服务端生成随机初始密码，仅在临时文件中使用；随后登录并通过 `PUT /v3/auth/user` 改为本次本地随机密码，确认新密码可登录。未输出或归档密码值。
- 网关从 Nacos 读取版本 `1`：`source=NACOS revision=82348601831a routeCount=1 keyCount=1`，随后监听 `8080`。
- 发布合法配置 C（新增 `demo-alt`）后生成版本 `2`，`GET /api/demo/echo` 与 `GET /api/alt/echo` 均为 `200`，无需重启。
- 发布 `schemaVersion=999` 的非法配置 B：日志为 `config update failed currentVersion=2 sourceRevision=8c362c40bd11`，当前快照保持版本 `2`，`/api/demo/echo` 仍为 `200`。
- 原样再次发布 B：失败日志条数保持 `1`，没有重复解析或刷同类日志。
- 再次发布与版本 `2` 完全相同的 C：没有新增成功版本，仍为版本 `2`。
- 发布合法配置 D（在 C 上新增静态路由 `demo-static`）后生成版本 `3`，`/api/static/echo` 返回 `200`。

### 负载分布

| 场景 | 权重 | 请求数 | 8082 | 8083 | 非 200 |
|---|---:|---:|---:|---:|---:|
| 两个实例首次稳定 | 5:1 | 600 | 500 | 100 | 0 |
| 停止 8083 后 | 5 | 120 | 120 | 0 | 0 |
| 重启 8083，权重改为 3 | 5:3 | 800 | 500 | 300 | 0 |

实例计数来自网关访问日志的 `upstreamInstance` 字段。请求按顺序逐个发送；每轮采样前已确认实例集合稳定。

### 断连、恢复与陈旧目录

- 停止 Nacos：网关进程保持运行，`/api/demo/echo` 与 `/api/static/echo` 均返回 `200`。日志出现一次 `nacos config connection=DOWN lastSuccessfulSync=2026-12-05T13:16:29.048557187Z` 和一次 `discovery connection=disconnected lastSuccessfulSync=2026-12-05T13:16:41.048588469Z`，没有高频重复。
- 断连期间停止 8083 后发送 24 次请求：15 次由 8082 返回 `200`，9 次选中陈旧实例 8083 返回 `502`；没有误报 `503`，目录没有被清空。
- 重启 Nacos 后日志恢复 `nacos config connection=UP` 与 `discovery connection=connected`。第一次重启 demo 时 Nacos 尚未就绪，demo 按设计启动失败；Nacos 就绪后重启 demo，网关重新选到 8082/8083（预热 16 次为 10/6）。
- 恢复后发布配置 E（新增 `demo-alt2`）生成版本 `4`，`/api/alt2/echo` 返回 `200`。
- 停止全部 demo 后请求 `/api/demo/echo/no-instances`：返回 `503`、`code=SERVICE_UNAVAILABLE`、`X-Trace-Id`，响应体不包含服务名、Nacos 地址或实例信息；访问日志记录 `upstreamService=demo-provider upstreamInstance=-`。
- 本机已存在 SDK 配置/命名缓存后停止 Nacos，再启动第二个网关：进程以退出码 `1` 失败，错误为 `Nacos initial configuration load failed`，没有发布任何配置版本，说明没有使用磁盘缓存作为初始快照；日志未出现本地密码。
- Nacos 不可达时启动 demo：注册失败并退出，错误只包含固定安全原因，未回显 SDK 异常或凭据。

### 未完成与限制

- 上述真实演练只覆盖了选中已停止实例的 `502`；响应超时 `504` 由随机端口集成测试覆盖，未在 Nacos 演练中单独构造慢实例。
- 手工点击顺序无法证明并发合并时序；通知合并、A→非法 B→A、A→C→A 和订阅代次竞态以自动化测试的确定性时序为准。
- 本次网络下 Docker Hub 直连不可用，镜像通过本机已有镜像源取得；该镜像源不属于仓库配置，换环境时需自行拉取 `nacos/nacos-server:v3.3.0`。
