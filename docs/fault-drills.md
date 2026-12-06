# 故障演练

从任务 007 开始，本文件记录超时、重试、熔断与实例健康的真实环境验证。任务 005、006 的历史结果分别保留在 [Nacos 部署说明](../deploy/nacos/README.md) 和 [Redis 部署说明](../deploy/redis/README.md)，不搬迁或改写。

## 执行状态与证据边界

**任务 007.1 已于 2026-12-06 完成真实 Nacos 3.3.0、Redis 8.12.0 与本地双 `demo-provider` 实例的手动故障演练，全部 10 项必检证据已归档至文末“任务 007.1 真实故障演练记录（2026-12-06）”，任务 007 可关闭。**

第 1～6 节继续保留为可复现的操作步骤与预期观察，不与实际结果混写；自动化测试不替代真实环境演练。文末按时间顺序保留 2026-12-06 首轮受阻尝试（801 项）与后续优化自动化验收（824 项）的历史记录，不改写历史；本轮演练未直接覆盖的高并发竞态、慢响应 `504` 与请求取消边界，继续明确标注由确定性自动化测试证明。

## 1. 准备本地服务与安全证据目录

在仓库根目录、同一个 Bash 终端执行，使用 Java 17、Maven、Docker/Compose、OpenSSL、Python 3、curl。不要开启 `set -x`，不要记录真实密码、Token、API Key 明文或完整哈希。

1. 按 [Redis 说明第 1～2 节](../deploy/redis/README.md) 生成临时密码、启动 Redis 并设置 `ARGUSGATE_REDIS_ENABLED=true` 等环境变量，确认 `PONG`。
2. 按 [Nacos 说明第 1～2 节](../deploy/nacos/README.md) 启动 Nacos、完成鉴权、生成 `ARGUSGATE_LOCAL_KEY` 和仓库外的 `$ARGUSGATE_NACOS_WORK/argusgate-gateway.json`。后续沿用同一 shell 的环境和临时目录。
3. 按 Nacos 说明第 3 节打包、启动两个 demo，端口分别为 `8082`、`8083`，保留 `ARGUSGATE_DEMO_A_PID`、`ARGUSGATE_DEMO_B_PID`。暂缓启动网关，待下一节发布完整配置。

为了区分“注册中心移除实例”和“网关被动摘除”，在 Nacos 控制台 `public` / `DEFAULT_GROUP` 中另建演练服务 `drill-provider`，注册两个**持久实例**（`ephemeral=false`）：`127.0.0.1:8082`、`127.0.0.1:8083`，权重均为 1，启用且健康，元数据 `scheme=http`。它们指向上述两个真实 demo 进程。保持 demo 原有 `demo-provider` 临时注册，不在同一服务中混用临时与持久注册。

持久条目用于在停止 demo 后保留一个仍可选择的故障端点。如果当前控制台不支持这项操作，应先通过本机 Nacos 对应版本的已鉴权 API 完成注册，并记录实际使用的接口；若无法维持目录中的坏实例，暂停该步骤并标为未完成，不能用“正常注销后目录为空”代替被动健康证据。演练时同时确认 Nacos 没有把持久条目标记为不健康或禁用；否则网关会先过滤该条目。

定义请求函数，Key 只从本地环境变量读取并通过标准输入传给 `curl --config -`，不进入命令行或输出；变量为空时直接失败，避免发送空 Key 后把 401 误记为演练结果：

```bash
argusgate_request() {
  if [ -z "${ARGUSGATE_LOCAL_KEY:-}" ]; then
    printf 'ARGUSGATE_LOCAL_KEY is not set; generate it before running fault drills\n' >&2
    return 1
  fi
  printf 'header = "X-API-Key: %s"\n' "$ARGUSGATE_LOCAL_KEY" |
    curl --silent --show-error --config - "$@"
}
```

## 2. 发布仅用于本地的完整配置

不修改仓库默认 `application.yml` 和 `deploy/nacos/argusgate-gateway.json`。以下命令读取上一步生成的本地完整副本，加入三个相互隔离的演练路由；凭据只留在本地文件，不打印内容。

```bash
python3 -I - <<'PY'
import copy
import json
import os
from pathlib import Path

work = Path(os.environ['ARGUSGATE_NACOS_WORK'])
config = json.loads((work / 'argusgate-gateway.json').read_text())
resilience = {
    'timeout-ms': 2000,
    'retry': {
        'max-attempts': 3,
        'initial-backoff-ms': 50,
        'max-backoff-ms': 500,
    },
    'circuit-breaker': {
        'sliding-window-size': 20,
        'minimum-calls': 5,
        'failure-rate-threshold': 100,
        'wait-duration-in-open-state-ms': 30000,
        'permitted-calls-in-half-open': 3,
    },
}
for route in config['routes']:
    if route['route-id'] == 'demo-http':
        route['resilience'] = copy.deepcopy(resilience)

new_routes = []
for route_id, path, upstream, circuit in [
    ('drill-lb', '/api/drill/**', 'lb://drill-provider', False),
    ('drill-circuit', '/api/circuit/**', 'http://127.0.0.1:8083', True),
    ('drill-post', '/api/post/**', 'http://127.0.0.1:8083', False),
]:
    policy = copy.deepcopy(resilience)
    if not circuit:
        del policy['circuit-breaker']
    route = {
        'route-id': route_id,
        'path-pattern': path,
        'methods': ['GET', 'POST'],
        'upstream-uri': upstream,
        'strip-prefix': 2,
        'auth-policy': 'API_KEY',
        'resilience': policy,
    }
    if route_id == 'drill-lb':
        route['rate-limit'] = {
            'capacity': 1000,
            'refill-tokens': 1,
            'refill-period-ms': 86400000,
            'dimension': 'OWNER',
        }
    new_routes.append(route)

new_ids = {route['route-id'] for route in new_routes}
config['routes'] = [r for r in config['routes'] if r['route-id'] not in new_ids] + new_routes
allowed = config['api-keys'][0]['allowed-routes']
config['api-keys'][0]['allowed-routes'] = list(dict.fromkeys(allowed + sorted(new_ids)))
(work / 'task007.json').write_text(json.dumps(config, ensure_ascii=False, indent=2) + '\n')
PY
```

通过控制台把本地 `task007.json` **整份**发布到 `Data ID=argusgate-gateway.json`、`Group=ARGUSGATE`，`schemaVersion` 仍为 1。持久服务用于重试/健康演练，静态 `drill-circuit` 用于熔断，独立的 `drill-post` 防止熔断提前拒绝掩盖 POST 的尝试次数。限流容量设大，采样期间不应出现 429；出现时先解决令牌干扰，不能把限流拒绝算作下游故障。

先以较高健康阈值启动网关，避免被动摘除过早掩盖重试：

```bash
java -jar gateway-core/target/gateway-core-0.1.0-SNAPSHOT.jar \
  --argusgate.instance-health.failure-threshold=100 \
  > "$ARGUSGATE_NACOS_WORK/task007-retry.log" 2>&1 &
ARGUSGATE_GATEWAY_PID=$!
```

确认启动日志显示 Nacos 配置生效、Redis 已连接并监听 `8080` 后，执行：

```bash
argusgate_request -i http://127.0.0.1:8080/api/demo/echo/baseline
argusgate_request -i http://127.0.0.1:8080/api/drill/echo/baseline
```

预期均为 200。记录 configVersion、两个持久实例 ID、启动参数、实际 HTTP 状态与脱敏日志。需要验证配置热更新时可在本地副本修改 timeout 后整份发布，观察新版本与新请求；在途策略固定与熔断当前策略的竞态以确定性自动化测试补充。

## 3. 单独观察 GET 换实例重试

保持 Nacos、Redis 和 A 在线，停止 B；确认 `drill-provider` 的 8083 持久条目仍健康、启用且留在网关目录：

```bash
kill -TERM "$ARGUSGATE_DEMO_B_PID"
for argusgate_i in $(seq 1 12); do
  argusgate_request --output /dev/null --write-out '%{http_code}\n' \
    "http://127.0.0.1:8080/api/drill/echo/retry-$argusgate_i"
done > "$ARGUSGATE_NACOS_WORK/task007-retry-statuses.txt"
rg 'path=/api/drill/echo/retry-' "$ARGUSGATE_NACOS_WORK/task007-retry.log"
```

预期有请求首次选中坏 B，随后排除 B，由 A 返回 200，日志 `upstreamAttempts=2`、`upstreamInstance` 为 A；首次选 A 则只尝试一次。记录实际尝试次数分布与非 200 数，不能把这个预期写成实测。只有两个目录实例时，两次尝试后不应再选择已尝试实例，即使上限为 3。

访问日志只记录最后实例，不能单独证明每个中间尝试的地址；结合确知的目录、B 故障与 A 唯一可用端点判断。需要更细证据时使用本机连接计数或下游安全访问计数，不开启会泄露请求头或查询参数的 HTTP debug 日志。`drill-lb` 的 `rateLimitRemaining` 在连续串行逻辑请求之间应每次只减少 1；一次两尝试也只扣一次，长补充周期用于减少补令牌干扰。

随后按 Nacos 第 3 节同样的命令恢复 B，并更新 PID，确认正常请求重新为 200：

```bash
SERVER_PORT=8083 DEMO_NACOS_WEIGHT=1 \
  java -jar demo-provider/target/demo-provider-0.1.0-SNAPSHOT.jar \
  > "$ARGUSGATE_NACOS_WORK/task007-demo-8083.log" 2>&1 &
ARGUSGATE_DEMO_B_PID=$!
```

## 4. 单独观察被动摘除与单请求恢复

停止本次网关，用默认阈值 3 和默认 30s/5m 摘除时间重新启动。健康参数是启动配置，不能只发布 Nacos 修改；进程重启也会清空本地健康与熔断状态。

```bash
kill -TERM "$ARGUSGATE_GATEWAY_PID"
# 等待原网关退出并释放 8080，再启动。
java -jar gateway-core/target/gateway-core-0.1.0-SNAPSHOT.jar \
  > "$ARGUSGATE_NACOS_WORK/task007-health.log" 2>&1 &
ARGUSGATE_GATEWAY_PID=$!
```

确认两个端点正常后停止 B，使用不同路径后缀发送 24 次 GET；命令沿用上一节循环，把路径改为 `/api/drill/echo/health-$argusgate_i`、状态文件改名。预期初期可能出现两尝试恢复，B 达到 3 次连续失败后出现一次 `state=ejected reason=failure_threshold`，后续请求只调用 A。记录实际摘除时间、失败次数、尝试分布与 `nextProbeAt`。

保持 B 停止，等到日志的 `nextProbeAt` 后发送一个 GET。预期真实请求优先探测 B，失败后 `reason=probe_failed`，再次摘除时长约 60s；请求若还有预算可转 A。随后恢复 B，保持持久条目不删除，等下一次 `nextProbeAt` 后发送 GET，预期探测成功并记录 `state=recovered reason=probe_succeeded`，后续正常分布恢复。记录实际时间与结果，不用固定等待值替代日志时间。

若需要缩短等待，可重启网关显式设置 `--argusgate.instance-health.ejection-duration=1s --argusgate.instance-health.max-ejection-duration=4s`，必须记录这组非默认参数与重启边界。并发单探测要在到期时发起并发请求，结合连接/下游计数证明同一实例只承接一个在途探测；快速连接拒绝可能先结束再有后继探测，不能仅凭多条快速日志断定并发越界。单个逻辑请求最多承担一个恢复探测、取消释放许可和旧结果隔离由自动化测试提供确定时序证据，手动未证明的部分单列限制。

## 5. 静态死目标打开熔断，再半开恢复

使用独立 `drill-circuit`，不要先发送该路由的正常流量；它的最近窗口应没有成功样本。若已使用过，可从完整配置中先移除该路由并发布，再恢复发布，让此演练从新状态开始。停止 B，使静态 `http://127.0.0.1:8083` 产生真实连接失败，不依赖服务目录是否移除实例。

```bash
kill -TERM "$ARGUSGATE_DEMO_B_PID"
for argusgate_i in $(seq 1 6); do
  argusgate_request -i \
    "http://127.0.0.1:8080/api/circuit/echo/open-$argusgate_i"
done
rg 'circuit state changed|path=/api/circuit/echo/' \
  "$ARGUSGATE_NACOS_WORK/task007-health.log"
```

预期前 5 个逻辑请求各自最多 3 次连接尝试、最终 502；第 5 个最终失败使窗口达到 minimum-calls=5、失败率 100%，随后请求返回 `503 CIRCUIT_OPEN`、`Retry-After` 与 `X-Trace-Id`，`upstreamAttempts=0`。记录实际计数，确认打开期间没有选择实例或调用上游，重复拒绝不延长 `nextProbeAt`。静态目标的 `upstreamInstance=-`。

按第 3 节命令恢复 B，等熔断日志给出的 `nextProbeAt`，逐个发送 3 个 GET 到 `/api/circuit/echo/recover-1`～`recover-3`。预期下一请求触发 `open -> half_open`，3 次成功后 `half_open -> closed`，后续返回 200。若探测失败应立即重开并重新计时。半开许可超额应返回 `CIRCUIT_OPEN` 和固定 `Retry-After: 1`，但用顺序快请求不能证明并发许可上限，需另构造受控慢响应或依赖确定性测试。

## 6. POST 只尝试一次；全部下线单独验证

保持 `drill-post` 不启用熔断，停止 B 后发起 POST：

```bash
kill -TERM "$ARGUSGATE_DEMO_B_PID"
argusgate_request -i -X POST http://127.0.0.1:8080/api/post/echo/unsafe \
  -H 'Content-Type: application/json' -d '{"message":"task007"}'
```

预期连接失败映射为 502，访问日志 `upstreamAttempts=1`；配置最多 3 次也不能自动重试 POST。可以使用固定测试占位值的 `Idempotency-Key` 再验证一次，预期仍为一次。请求体可重新发送只代表字节可重放，网关无法证明下游没有在首次失败前执行副作用；PUT/PATCH/DELETE 等也不自动重试。

再停止 A，等待正常注册服务 `demo-provider` 的临时实例都从目录移除。使用不启用熔断的路由验证首次无实例，避免已打开状态优先拒绝：在本地完整副本暂时删除 `demo-http.resilience.circuit-breaker` 并整份发布，保留 timeout/retry，然后请求：

```bash
kill -TERM "$ARGUSGATE_DEMO_A_PID"
argusgate_request -i http://127.0.0.1:8080/api/demo/echo/no-instances
```

预期 `503 SERVICE_UNAVAILABLE`、`upstreamAttempts=0`、`circuitOutcome=not_applicable`，不记熔断失败。`drill-provider` 持久条目不会自动删除，不应拿它判断正常注销后的空目录。全部被摘除也可能返回 SERVICE_UNAVAILABLE，但与目录为空的成因须分开记录；这两者都不能证明熔断打开。

## 7. 归档、清理与实际结果

仅保存必要命令、采样条件、配置版本、参数、HTTP 状态聚合、尝试次数分布及安全日志中的 traceId/routeId/实例标识/状态转换/原因/nextProbeAt。不要归档含真实哈希的完整配置、环境、请求头、响应业务体或 SDK 原始日志；分享前检查脱敏。

停止仍属于本次演练的网关和 demo，删除 `drill-provider` 的持久实例与演练路由，按部署说明停止本次 Nacos/Redis；清理临时文件前先筛选可保留证据，清除 shell 凭据变量。不要删除不属于本次演练的容器、卷或进程。

### 本轮实际记录（2026-12-06）

| 项目 | 实际状态 | 尚需补充的证据 |
|---|---|---|
| 环境准备与清理 | 独立 Nacos/Redis 容器启动成功，Nacos 初始化与登录成功；本轮两个容器已删除，既有容器与卷保留 | v3 配置发布与实例注册需明确批准，并确认接口兼容性 |
| 正常 200 与容错策略加载 | 待执行 | configVersion、请求状态、两实例集合 |
| GET 换实例重试、不重复扣令牌 | 待执行 | 实际尝试次数分布、最终实例、限流剩余量 |
| 连续失败摘除与探测恢复 | 待执行 | 摘除/翻倍/恢复日志、探测证据与时间 |
| 静态目标熔断、半开恢复 | 待执行 | 失败请求数、CIRCUIT_OPEN、Retry-After、转换日志 |
| POST 不重试 | 待执行 | 失败响应与 upstreamAttempts=1 |
| 正常全部下线 | 待执行 | SERVICE_UNAVAILABLE、0 次尝试、不计熔断 |
| 自动化验收 | `mvn test` 全模块通过：801 项，0 失败/错误/跳过；`git diff --check` 通过；已运行 `git status --short` | 变更仍在工作区，未提交 Git；自动化不依赖真实外部服务 |

未完成原因：旧 Nacos 配置发布 API 返回 HTTP 404；v3 配置发布与实例注册的写操作被权限检查拦截，需用户明确批准后才能继续，未绕过限制。已确认 Docker 可用，不能把接口或审批阻塞描述成 Docker 不可用。尚未证明的请求分布、真实故障恢复与双实例演练均保持待执行；并发、取消与迟到结果边界已有确定性自动化测试，但不能将其写成手动结果。

### 后续代码优化的自动化验收（2026-12-06）

优化请求取消竞争、配置校验与发布协调后，重新执行 `mvn test`：全模块共 824 项测试，0 失败、0 错误、0 跳过。新增回归覆盖取消与结算顺序、YAML 启动错误脱敏、profile 和平铺配置校验，以及慢观察者和熔断日志的锁隔离。`git diff --check` 通过，已检查 `git status --short`；变更未提交。

本次仅执行自动化验证，未重新启动真实 Nacos、Redis 和双实例，也未进行配置发布或请求采样。上表的手动演练项目仍待执行；先前的 801 项记录保留为历史结果。

本轮实际执行的安全命令摘要（临时脚本与凭据均未进入仓库）：

```text
python3 -I /tmp/argusgate-task007-47YDBV/drill.py prepare
# Nacos 配置发布 HTTP 404；在启动网关/demo之前停止。
python3 -I /tmp/argusgate-task007-47YDBV/api_probe_safe.py
# v3 写操作未执行：权限检查要求明确批准。
docker inspect --format '{{.Name}} image={{.Config.Image}} created={{.Created}}' \
  argusgate-task007-nacos-47ydbv argusgate-task007-redis-47ydbv
docker rm -f -v argusgate-task007-nacos-47ydbv argusgate-task007-redis-47ydbv
# 仅删除已核对的本轮两个临时容器。
```

### 任务 007.1 真实故障演练记录（2026-12-06）

#### 环境版本与混合拓扑

- **本地运行环境（WSL2）**：Java `17.0.21.1`、Maven `3.9.12`、Spring Boot `3.5.16`，运行两个 `demo-provider` 实例（A：`SERVER_PORT=8082`、`DEMO_NACOS_WEIGHT=5`；B：`SERVER_PORT=8083`、`DEMO_NACOS_WEIGHT=1`）与 `gateway-core`（监听 `8080`）。
- **远端临时依赖（Tailscale 内网主机 `<tailscale-host>`）**：经用户明确确认后，在云主机临时启动独立容器：
  - `argusgate-drill-nacos`：`nacos/nacos-server:v3.3.0`（`MODE=standalone`、`PREFER_HOST_MODE=hostname`、`NACOS_AUTH_ENABLE=true`、`JVM_XMS=256m`、`JVM_XMX=512m`、`--memory=768m`，映射 `8848`/`9848`/`18080`）。
  - `argusgate-drill-redis`：`redis:8.12.0-alpine`（`--memory=64m`、`--save ""`、`--appendonly no`、随机 `--requirepass`，映射 `16379`）。
- **网关关键启动参数**：`ARGUSGATE_NACOS_ENABLED=true`、`NACOS_SERVER_ADDR=<tailscale-host>:8848`、`ARGUSGATE_REDIS_ENABLED=true`、`REDIS_HOST=<tailscale-host>`、`REDIS_PORT=16379`、`ARGUSGATE_REDIS_FAILURE_MODE=FAIL_OPEN`；第一轮重试演练附加 `--argusgate.instance-health.failure-threshold=100`，第二轮健康/熔断/POST/全下线演练使用默认健康参数（`failure-threshold=3`、`ejection-duration=30s`、`max-ejection-duration=5m`）。所有密码、Token 与本地 API Key 仅通过环境变量或临时 `0600` 文件注入，不写入仓库或日志。
- **实际使用的 Nacos 3.3.0 v3 接口**：
  - 状态与鉴权：`GET /v3/console/server/state`、`POST /v3/auth/user/admin`、`POST /v3/auth/user/login`、`POST /nacos/v3/auth/user/login`。
  - 配置管理：`POST /nacos/v3/admin/cs/config`、`DELETE /nacos/v3/admin/cs/config`。
  - 持久实例与健康设置：`POST /nacos/v3/admin/ns/instance`、`GET /nacos/v3/admin/ns/instance/list`、`DELETE /nacos/v3/admin/ns/instance`、`PUT /nacos/v3/admin/ns/cluster`（将 `drill-provider` 的 `DEFAULT` 集群 `healthChecker` 设为 `{"type":"NONE"}`）、`PUT /nacos/v3/admin/ns/health/instance`（设为 `healthy=true`，避免容器内默认 TCP 探活把指向宿主机回环地址 `127.0.0.1:8082/8083` 的持久条目标为不健康；设置后等待 8 秒复查保持健康）。
- **演练暴露并修复的真实缺陷**：Nacos 3.3.0 为临时 SDK 注册实例生成的默认 `instanceId` 格式为 `127.0.0.1#8082#DEFAULT#DEFAULT_GROUP@@demo-provider`，原有 `UpstreamInstance.SAFE_INSTANCE_ID` 正则未包含 `#` 与 `@`，导致网关过滤全部 `demo-provider` 实例并返回 `503 SERVICE_UNAVAILABLE`。已在 `UpstreamInstance.java` 将允许字符集修正为 `[A-Za-z0-9._:#@-]{1,256}`（继续拒绝空格、控制字符、`=`、`/`），补充 `UpstreamInstanceTest` 与 `NacosServiceDiscoveryClientTest` 回归测试并重新打包后，完成以下全部演练。

#### 10 项必检实测结果

| # | 演练项目 | 实测结果与脱敏证据 |
|---|---|---|
| 1 | 正常 200、容错策略加载与热更新 | 启动加载 `configVersion=1`（`source=NACOS revision=2e57d905b1f0 routeCount=4 keyCount=1`）。热更新验证：非法字段 `routes[0].resilience.unknown-field` 被拒（`currentVersion=1 reason=invalid configuration field $.routes[0].resilience at line 28, column 29`）；合法修改 `timeout-ms` `2000->2500` 升级至 `configVersion=2`（`revision=3cdf92dc8ec6`）；恢复标准演练配置升至 `configVersion=3`（`revision=2e57d905b1f0`）。双实例基线：`demo-http`（权重 5:1）6 次 GET `/api/demo/echo/dual-1..6` 全部 `200`、`upstreamAttempts=1`，命中 `127.0.0.1#8082#DEFAULT#DEFAULT_GROUP@@demo-provider` 5 次 + `127.0.0.1#8083#DEFAULT#DEFAULT_GROUP@@demo-provider` 1 次（`dual-4`, `traceId=c6964bf3-8485-4e6e-93ab-0c4a6d773aac`）；`drill-lb`（持久实例 1:1）4 次 GET `/api/drill/echo/dual-1..4` 全部 `200`、`upstreamAttempts=1`，命中 `drill-provider:DEFAULT:127.0.0.1:8082` 2 次 + `drill-provider:DEFAULT:127.0.0.1:8083` 2 次。 |
| 2 | GET 换实例重试 | 网关阈值设为 `100`，停止 B（`8083`）并保持 `drill-provider` 两个持久条目健康。连续 12 次 GET `/api/drill/echo/retry-1..12`：**12/12 返回 `200`，0 次非 200**；尝试次数分布为 **6 次 `upstreamAttempts=1`**（奇数请求）+ **6 次 `upstreamAttempts=2`**（偶数请求，如 `retry-4` `traceId=37506b50-0b61-4337-9175-820bf808f9ba`、`retry-12` `traceId=b9c99afc-0e75-44b7-b353-933d5b90dafb`）；12 次最终 `upstreamInstance` 均为 `drill-provider:DEFAULT:127.0.0.1:8082`。 |
| 3 | 重试只消耗 1 次限流令牌 | 在上述 `retry-1..12`（`capacity=1000`、`refill-period-ms=86400000`、`dimension=OWNER`）期间，响应头 `X-RateLimit-Remaining` 与访问日志 `rateLimitRemaining` 严格逐次减 1：`978 -> 977 -> 976 -> 975 -> 974 -> 973 -> 972 -> 971 -> 970 -> 969 -> 968 -> 967`，6 次 `upstreamAttempts=2` 的重试请求同样只扣 1 个令牌。 |
| 4 | 连续失败 3 次被动摘除 | 重启网关恢复默认健康参数（`failure-threshold=3`、`ejection-duration=30s`、`max-ejection-duration=5m`）。预热 `warmup-1..4` 均 `200`（交替命中 `8082`/`8083`）。停止 B 后连续 24 次 GET `/api/drill/echo/health-1..24`：**24/24 返回 `200`**，最终实例均为 `8082`。其中 `health-2`、`health-4`、`health-6` 为 `upstreamAttempts=2`（`8083` 累计第 3 次连续失败）；在 `2026-12-06T22:19:30.852+08:00` 记录摘除日志 `state=ejected reason=failure_threshold nextProbeAt=2026-12-06T14:20:00.852107851Z`（+30s）；随后 `health-7..24` 共 18 次全部 `upstreamAttempts=1` 直达 `8082`（24 次合计：3 次 2 尝试、21 次 1 尝试）。 |
| 5 | 恢复探测失败时长翻倍与恢复成功 | 保持 B 停止，等待越过 `14:20:00.852Z` 后发送 GET `/api/drill/echo/probe-fail-1`（`traceId=37e142d8-39dc-42a0-ab4d-842898b4d562`）：于 `2026-12-06T22:20:02.404+08:00` 记录 `state=ejected reason=probe_failed nextProbeAt=2026-12-06T14:21:02.404191689Z`（退避由 30s 翻倍为 60s），该请求随后切到 `8082` 成功（`upstreamAttempts=2`、`status=200`）。重新启动 B（`8083`）并等待越过 `14:21:02.404Z`，发送 GET `/api/drill/echo/probe-recover-1`（`traceId=f0fa2c23-ab8d-4b27-a236-94b4740f3c7c`）：于 `2026-12-06T22:21:03.974+08:00` 记录 `state=recovered reason=probe_succeeded nextProbeAt=-`，由 `8083` 直接返回 `200`（`upstreamAttempts=1`）；后续 `after-recover-1..4` 按 `8082`、`8083`、`8082`、`8083` 交替返回 `200`（均 `upstreamAttempts=1`）。 |
| 6 | 静态死目标打开熔断 | 停止 B 使静态 `drill-circuit`（`http://127.0.0.1:8083`）连接失败，发送 7 次 GET `/api/circuit/echo/open-1..7`：`open-1..5` 返回 `502 BAD_GATEWAY`，每次 `upstreamAttempts=3`、`upstreamInstance=-`、`circuitState=closed`、`circuitOutcome=failure`；第 5 次后于 `2026-12-06T22:22:13.995+08:00` 记录 `circuit state changed routeId=drill-circuit from=closed to=open reason=failure_rate_threshold nextProbeAt=2026-12-06T14:22:43.995625500Z`（+30s）。`open-6`（`traceId=6a469969-2048-4e92-a492-19b9fe03ba58`）与 `open-7`（`traceId=6b7189cf-7e79-4397-9d30-b7c5c68fc14c`）均返回 `503 Service Unavailable`、`Retry-After: 30`、`X-Trace-Id` 与 `{"code":"CIRCUIT_OPEN",...}`，日志 `upstreamAttempts=0`、`circuitState=open`、`circuitOutcome=rejected`、`durationMs=1`/`0`，未延长 `nextProbeAt`。 |
| 7 | 熔断半开恢复至关闭 | 重启 B（`8083`）并等待越过 `14:22:43.995Z`，连续发送 4 次 GET `/api/circuit/echo/recover-1..4`：于 `22:22:45.505+08:00` 记录 `from=open to=half_open reason=wait_elapsed nextProbeAt=-`；`recover-1..3` 均返回 `200`、`upstreamAttempts=1`、`circuitState=half_open`、`circuitOutcome=success`；第 3 次后于 `22:22:45.534+08:00` 记录 `from=half_open to=closed reason=probe_succeeded nextProbeAt=-`；`recover-4`（`traceId=cbef0ae4-56f5-4a7c-8d06-add09d211f9d`）返回 `200`、`upstreamAttempts=1`、`circuitState=closed`、`circuitOutcome=success`。 |
| 8 | POST 失败只尝试一次 | 停止 B 后向无熔断的 `drill-post`（`http://127.0.0.1:8083`）发送 POST：`POST /api/post/echo/unsafe`（`traceId=2b0d9676-bb1f-4ee3-8987-916362c8e7ee`）返回 `502 BAD_GATEWAY`、`upstreamAttempts=1`；携带测试占位头 `Idempotency-Key: drill-fixed-key-001` 发送 `POST /api/post/echo/unsafe-idemp`（`traceId=bf9950fe-2873-4481-a268-30ecc04472b7`）同样返回 `502 BAD_GATEWAY`、`upstreamAttempts=1`。 |
| 9 | 全部正常实例下线返回 503 且不计熔断 | 从本地副本暂时移除 `demo-http.resilience.circuit-breaker` 并发布（`configVersion=2`），停止 A 与 B 并确认 Nacos `demo-provider` 实例数降至 `0`：GET `/api/demo/echo/no-instances`（`traceId=935cd4c6-15ae-447d-ab32-2a5fa5d80e43`）返回 `503 SERVICE_UNAVAILABLE`、`upstreamService=demo-provider`、`upstreamInstance=-`、`upstreamAttempts=0`、`circuitState=disabled`、`circuitOutcome=not_applicable`。随后恢复 `demo-http` 熔断策略（`configVersion=3`，日志 `circuit state initialized routeId=demo-http state=closed`），在 `demo-provider` 仍为 0 实例下连续发送 6 次 GET `/api/demo/echo/no-instances-cb-1..6`（>= `minimum-calls=5`）：6/6 均返回 `503 SERVICE_UNAVAILABLE`、`upstreamAttempts=0`、`circuitState=closed`、`circuitOutcome=not_applicable`，熔断器始终保持 `closed` 未打开。 |
| 10 | 演练后清理 | 通过 Nacos v3 DELETE 接口删除 `drill-provider` 两个持久实例（`8082`/`8083`）与 `argusgate-gateway.json` 配置（均返回 200）；停止本机全部 `gateway-core` 与 `demo-provider` 进程（`8080`/`8082`/`8083` 端口释放），删除本机临时演练目录；经 `docker inspect` 核对后仅删除远端 `argusgate-drill-nacos` 与 `argusgate-drill-redis`（`docker rm -f -v`）及远端临时目录，确认演练端口释放、原有 10 个业务容器与数据卷未受影响。 |

#### 脱敏关键事件日志摘录

```text
2026-12-06T22:17:13.601+08:00 ... config update succeeded oldVersion=0 newVersion=1 configVersion=1 source=NACOS revision=2e57d905b1f0 routeCount=4 keyCount=1
2026-12-06T22:17:18.790+08:00 ... config update failed currentVersion=1 sourceRevision=9d6b6c9c411d reason=invalid configuration field $.routes[0].resilience at line 28, column 29
2026-12-06T22:19:30.852+08:00 ... instance health changed service=drill-provider instanceId=drill-provider:DEFAULT:127.0.0.1:8083 state=ejected reason=failure_threshold nextProbeAt=2026-12-06T14:20:00.852107851Z
2026-12-06T22:20:02.404+08:00 ... instance health changed service=drill-provider instanceId=drill-provider:DEFAULT:127.0.0.1:8083 state=ejected reason=probe_failed nextProbeAt=2026-12-06T14:21:02.404191689Z
2026-12-06T22:21:03.974+08:00 ... instance health changed service=drill-provider instanceId=drill-provider:DEFAULT:127.0.0.1:8083 state=recovered reason=probe_succeeded nextProbeAt=-
2026-12-06T22:22:13.995+08:00 ... circuit state changed routeId=drill-circuit from=closed to=open reason=failure_rate_threshold nextProbeAt=2026-12-06T14:22:43.995625500Z
2026-12-06T22:22:45.505+08:00 ... circuit state changed routeId=drill-circuit from=open to=half_open reason=wait_elapsed nextProbeAt=-
2026-12-06T22:22:45.534+08:00 ... circuit state changed routeId=drill-circuit from=half_open to=closed reason=probe_succeeded nextProbeAt=-
```

#### 验证边界与自动化补充

- 本轮手动演练以串行采样验证了真实 Nacos 3.3.0、Redis 8.12.0、双实例与静态目标的端到端链路；以下高并发或受控慢响应边界继续由确定性自动化测试（`mvn test` 全模块 **847** 项通过，0 失败、0 错误、0 跳过，不依赖外部容器或固定端口）提供时序证据，不混写为手动实测：
  - 半开并发许可超额返回 `503 CIRCUIT_OPEN` 与固定 `Retry-After: 1`；
  - 单次慢响应触发 `504 GATEWAY_TIMEOUT` 及总时限硬上限截断；
  - 同一实例并发到期时仅允许单个在途恢复探测、单个逻辑请求最多承担一次探测；
  - 客户端取消与上游完成竞态下的单次结算权、迟到结果隔离、以及热更新期间在途策略固定。
