# 故障演练

从任务 007 开始，本文件记录超时、重试、熔断与实例健康的真实环境验证。任务 005、006 的历史结果分别保留在 [Nacos 部署说明](../deploy/nacos/README.md) 和 [Redis 部署说明](../deploy/redis/README.md)，不搬迁或改写。

## 执行状态与证据边界

**任务 007.1 已于 2026-12-06 完成真实 Nacos 3.3.0、Redis 8.12.0 与本地双 `demo-provider` 实例的手动故障演练，全部 10 项必检证据已归档至文末“任务 007.1 真实故障演练记录（2026-12-06）”，任务 007 可关闭。**

任务 008 §12 的九项真实 Compose 演练已于 2026-12-08 完成，记录见文末；该次演练的源码快照为 `d8c9b68`，不含随后合并的 008.2.2 实现，版本关系与可复现性边界见对应章节。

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
| 自动化验收 | `mvn test` 全模块通过：801 项，0 失败/错误/跳过；`git diff --check` 通过；已运行 `git status --short` | 变更已提交并合并于 `c98b852`（PR #9）；自动化不依赖真实外部服务 |

未完成原因：旧 Nacos 配置发布 API 返回 HTTP 404；v3 配置发布与实例注册的写操作被权限检查拦截，需用户明确批准后才能继续，未绕过限制。已确认 Docker 可用，不能把接口或审批阻塞描述成 Docker 不可用。尚未证明的请求分布、真实故障恢复与双实例演练均保持待执行；并发、取消与迟到结果边界已有确定性自动化测试，但不能将其写成手动结果。

### 后续代码优化的自动化验收（2026-12-06）

优化请求取消竞争、配置校验与发布协调后，重新执行 `mvn test`：全模块共 824 项测试，0 失败、0 错误、0 跳过。新增回归覆盖取消与结算顺序、YAML 启动错误脱敏、profile 和平铺配置校验，以及慢观察者和熔断日志的锁隔离。`git diff --check` 通过，已检查 `git status --short`；变更已提交并合并于 `c98b852`（PR #9）。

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

## 任务 008 真实 Compose 部署演练记录（2026-12-08）

**环境与边界**

- 宿主机：腾讯云 OpenCloudOS 9.4，4 vCPU / 3.6 GiB 内存 / 4 GiB swap，Docker 29.6.1、Compose v5.3.0。
- 演练窗口：2026-12-08 13:20–13:23（CST）；窗口内停止宿主机原有 10 个 Docker 容器，结束后按预演练清单全部恢复；sshd、tailscale、面板等非 Docker 服务未动。
- 源码：工作区快照 `d8c9b68`（无未提交改动）打包传输到服务器 `/opt/argusgate/src`。该提交只新增 008.2.2 任务文档，不包含 008.2.2 的 ServiceMetrics 状态机实现（`2c7566a`，合并于 `d8be6848`）。2026-12-08 复核服务器源码：`ServiceMetrics.java`、`StateMetrics.java` 与 `docs/architecture.md` 的哈希均与 `d8c9b68` 一致、与 `d8be6848` 不一致，因此本轮证据对应 008.2.2 实现前的代码线；私有仓库且服务器无 GitHub 凭据，未在服务器 clone。
- 部署文件：仓库 `deploy/docker-compose.yml` 原样使用；宿主机适配写在 `/opt/argusgate/compose.override.yml`，未改仓库文件：
  - gateway 业务口映射 `127.0.0.1:18090:8080`（宿主机 8080 被既有 nginx 占用）；
  - 去掉 Redis 宿主机端口映射（6379 被既有 Redis 占用），网关走 Compose 内网；
  - 内存上限 Nacos 1 GiB、gateway 768 MiB、每个 demo 448 MiB、Prometheus 384 MiB；
  - 所有发布端口仅绑 `127.0.0.1`。
- 镜像：`argusgate/gateway-core:0.1.0-SNAPSHOT`（577 MB）、`argusgate/demo-provider:0.1.0-SNAPSHOT`（526 MB）、`nacos/nacos-server:v3.3.0`、`redis:8.12.0-alpine`、`prom/prometheus:v3.1.0`。
- 构建环境适配：BuildKit 内 Maven 从 Maven Central 下载 `surefire-shared-utils-3.5.6.jar` 时连接挂起约 57 分钟；终止后在服务器源码副本增加 `.mvn/settings.xml` 与 `.mvn/maven.config` 指向腾讯云 Maven 镜像后构建成功。仓库 Dockerfile/pom 未改，最终镜像不包含这些文件。该适配只用于本次受限网络环境，构建耗时也不属于仓库可复现构建时间。
- Nacos 3.3.0 首次管理员初始化通过控制台 API 完成；初始化响应回显了初始密码，已当场轮换为新随机值并仅保存在服务器 `deploy/.env`（600）。本记录不含凭据、API Key 明文或可用哈希。
- 与任务 008 §12「本地演练」的差异：本次在共享云主机上执行同一份 Compose 演练，并设置有内存上限；结论只覆盖功能与语义，不作为性能结论。
- 证据可复现性：服务器侧 Maven 镜像、Compose override、内存上限和临时停止原有 10 个容器都属于本次环境适配；构建耗时、热更新时延、关闭时序、`request_duration_seconds_sum` 和日志条数速率等均为单次观测，不得引用为延迟、吞吐或可复现构建结论。

**九项实测**

| 项 | 结果 |
|---|---|
| 1 构建 | `gateway-core` 与 `demo-provider` 镜像构建成功（`BUILD_EXIT=0`）；gateway 镜像在 Maven 卡顿前完成，demo 在切换镜像后完成。 |
| 2 启动 | 6 个容器全部 healthy：Nacos 3.3.0、Redis 8.12.0、两个 demo、gateway、Prometheus；启动顺序由 Compose 健康检查控制。gateway 日志显示 Netty 8080 监听、管理面 Tomcat 18081 启动。 |
| 3 健康/抓取 | `/actuator/health`、`/liveness`、`/readiness` 均 `UP`；readiness 显示 `configVersion=1`，`nacos_config`、`nacos_discovery`、`redis` 三项 `up`；`/actuator/configsnapshot` 返回 `source=NACOS`、3 条路由；Prometheus `targets` 中 `gateway-core:18081` 为 `up`，无 `lastError`。 |
| 4 正常请求 | 11 次 GET `/api/demo/echo/...` 全部 `200`；`argusgate_http_requests_total` 与 `argusgate_http_upstream_attempts_total{result="success"}` 各 +11，`request_duration_seconds_sum` +0.132728759s；访问日志显示实例 `172.28.0.21:8082`、`172.28.0.22:8082` 都被选中。 |
| 5 限流与熔断 | `drill-rate`（容量 2）：`200`、`200`、`429 RATE_LIMITED`；指标 `allowed=2`、`rejected=1`，日志 `rateLimitOutcome=rejected`、`rateLimitDimension=ROUTE`、`rateLimitRemaining=0`。`drill-fail`（静态死目标 + 熔断）：前 5 次 `502 BAD_GATEWAY`、`upstreamAttempts=1`；第 6–8 次 `503 CIRCUIT_OPEN`、`upstreamAttempts=0`；`closed→open reason=failure_rate_threshold`，`circuit_rejections_total=3`，`circuit_state{state="open"}=1`。 |
| 6 热更新 | 通过 Nacos 控制台 API 整份发布 v2（新增 `drill-hot`）：约 2 秒内 `configVersion` 1→2，`sourceRevision` `cd2f91e81f1b`→`ca7b598a7c2d`，`routeCount` 3→4；新路由 `/api/hot/echo/hot-1` 未重启即返回 `200`；`argusgate_config_version=2`、`config_updates_total{result="success"}=1`。 |
| 7 停 demo | `demo-provider-b` 优雅停止（退出 143）。网关目录 `service_instances{state="available"}` 2→1；随后 6 次 GET 全部 `200`，访问日志仅出现 `172.28.0.21:8082`；readiness 保持 `UP`（configVersion=2）。观察到 demo 关闭时 Nacos 客户端 logback 尝试写 `/home/demo/logs/nacos/*.log` 报 `FileNotFoundException`，不影响注销与退出。 |
| 8 优雅关闭 | 关闭期间 readiness 轮询：`200 UP` → `503 DOWN`，`reason=shutting_down`、`phase=stopped`，随后端口不再接受连接；容器 `exited`、退出码 143（SIGTERM 语义），`18090`/`18081` 已释放。gateway 关闭日志同样出现 Nacos 客户端 logback 日志目录缺失的 ERROR；readiness 先行转 DOWN，未发现资源未释放或超时。 |
| 9 清理与恢复 | `compose down -v` 删除 6 个容器、项目网络和 2 个项目卷，未残留 `argusgate` 容器/网络/卷；演练前宿主机无本地命名卷。按预演练清单恢复原有 10 个容器：MySQL、pgvector、Redis healthy；nginx 80 返回 302，管理端 8081/8082 返回 200，业务 API 9999 返回 401（鉴权要求，符合原行为），group-buy 8091 与 gbm-nginx 8083 正常响应。宿主机 SSH、tailscale、面板与 actions-runner 未受影响。 |

表中的 `request_duration_seconds_sum`、热更新约 2 秒等时间数字只用于证明指标或配置版本发生变化，是共享宿主机上的单次观测，不是延迟或吞吐结论。

**关键脱敏日志摘录**（容器日志时间戳为 UTC）

```text
2026-12-08T05:21:14.415Z ... routeId=drill-rate ... status=429 ... rateLimitOutcome=rejected rateLimitDimension=ROUTE rateLimitRemaining=0
2026-12-08T05:21:14.493Z ... circuit state changed routeId=drill-fail from=closed to=open reason=failure_rate_threshold nextProbeAt=2026-12-08T05:21:44.493720421Z
2026-12-08T05:21:14.506Z ... routeId=drill-fail ... upstreamAttempts=0 circuitState=open circuitOutcome=rejected status=503 errorCode=CIRCUIT_OPEN
2026-12-08T05:21:24.976Z ... configVersion 2, routeCount 4, sourceRevision ca7b598a7c2d (configsnapshot)
2026-12-08T05:21:52.620Z (readiness poll) http=503 body.status=DOWN reason=shutting_down phase=stopped
```

**限制、未覆盖与后续**

- 本轮只执行任务 008 §12 的九项；未重复任务 007.1 已覆盖的被动健康摘除、半开恢复，也未做 Nacos/Redis 运行期断连演练和压测。源码基线不含 008.2.2 实现；008.2.2 的 ServiceMetrics 状态机由自动化测试覆盖，不能引用本记录作为其真实容器证据。
- 共享宿主机内存紧张（演练窗口内原有容器全部停止），所有服务带内存上限并可能使用 swap；本轮延迟与吞吐数据不具备性能参考价值，不得引用为性能结论。
- 构建使用了服务器侧 Maven 镜像适配与源码传输，不属于仓库可复现构建的一部分；后续在受限网络重建时应记录同样的适配或改用自有制品仓库。
- 观察到 gateway/demo 关闭时 Nacos 客户端 logback 对 `/home/argusgate/logs/nacos/*.log` 与 `/home/demo/logs/nacos/*.log` 报 `FileNotFoundException`。未影响 readiness 转换、注销、退出码和端口释放，但会产生关闭期 ERROR 日志。已修复：两个应用入口在 Spring 启动前设置 `nacos.logging.default.config.enabled=false`，Nacos 默认文件日志配置不再加载；`NacosDefaultLoggingTest` 覆盖该行为，已于同日重跑复核，见下节。
- 证据文件保存在服务器 `/opt/argusgate/evidence/`（脱敏输出），未提交到仓库；含哈希的临时配置已删除。

## 任务 008 重跑：logback 关闭期修复与容器 home 修复（2026-12-08）

**目的与改动**

- 复核上一轮遗留的关闭期 Nacos logback `FileNotFoundException`：两个应用入口在 `SpringApplication.run` 前设置 `nacos.logging.default.config.enabled=false`，使 Nacos 不再加载默认 `nacos-logback14.xml` 文件 appender。
- 重跑中发现独立部署缺陷：镜像使用 `useradd --no-create-home`，容器内 `HOME=/home/argusgate` 或 `/home/demo` 不存在，Nacos naming 缓存无法建目录，gateway 日志约每 100 ms 报一次 `failed to create cache`（约 1 分钟 612 条 ERROR）。两个 Dockerfile 改为 `--create-home`，并补充 `DeploymentFilesTest` 契约断言。
- 本次仓库改动：两个 `*Application.java`、两个 `NacosDefaultLoggingTest`、两个 Dockerfile、`DeploymentFilesTest`；连同下节日志脱敏改动，已提交为 `17a18a0` 并合并于 `2fa4eca`（PR #16）。

**环境与边界**

- 宿主机同上一轮：腾讯云 OpenCloudOS 9.4，4 vCPU / 3.6 GiB / 4 GiB swap，Docker 29.6.1、Compose v5.3.0。
- 演练窗口：2026-12-08 13:41–13:51（CST）；窗口内停止原有 10 个 Docker 容器，结束后全部恢复；非 Docker 服务未动。
- 服务器源码 `/opt/argusgate/src` 仍以 `d8c9b68` 快照为基线，仅同步了本轮 logback/Dockerfile 改动，未包含 `d8be6848` 的 008.2.2 实现；仍保留服务器侧 Maven 镜像适配 `.mvn`（不属于仓库可复现构建）。
- 镜像：`argusgate/gateway-core:0.1.0-SNAPSHOT`（`sha256:0f2808eced08...`，577 MB）、`argusgate/demo-provider:0.1.0-SNAPSHOT`（`sha256:7fdc5ba7c68c...`，526 MB）；Nacos/Redis/Prometheus 版本同上一轮。
- Nacos 首次管理员初始化通过控制台 API 完成，使用 `.env` 中既有密码，登录验证成功；本记录不含凭据、API Key 明文或可用哈希。

**九项实测**

| 项 | 结果 |
|---|---|
| 1 构建 | 两个镜像重建成功，`BUILD SUCCESS`；Maven 依赖层缓存命中，构建耗时约 1 分钟为单次观测，不作为可复现构建结论。 |
| 2 启动 | 6 个容器全部 healthy：Nacos、Redis、两个 demo、gateway、Prometheus；gateway 容器健康检查通过。 |
| 3 健康/抓取 | `/actuator/health`、`/actuator/health/liveness`、`/actuator/health/readiness` 均 `UP`；readiness 显示 `configVersion=1`，`nacos_config`、`nacos_discovery`、`redis` 三项 `up`；`/actuator/configsnapshot` 返回 `source=NACOS`、3 条路由；Prometheus target `gateway-core:18081` 为 `up`。 |
| 4 正常请求 | 11 次 GET `/api/demo/echo/...` 全部 `200`；`argusgate_http_requests_total` 与 `argusgate_http_upstream_attempts_total{result="success"}` 各 +11，`request_duration_seconds_sum` +0.159991287s；访问日志显示 `172.28.0.21:8082` 与 `172.28.0.22:8082` 都被选中。 |
| 5 限流与熔断 | `drill-rate`：`200`、`200`、`429 RATE_LIMITED`；指标 `allowed=2`、`rejected=1`。`drill-fail`：前 5 次 `502 BAD_GATEWAY`，后 3 次 `503 CIRCUIT_OPEN`；`circuit_state{state="open"}=1`，`closed→open reason=failure_rate_threshold`，`circuit_rejections_total=3`，上游失败尝试 5 次。 |
| 6 热更新 | 发布 v2（新增 `drill-hot`）：`configVersion` 1→2，`sourceRevision` `cd2f91e81f1b`→`ca7b598a7c2d`，`routeCount` 3→4；`/api/hot/echo/hot-1` 未重启返回 `200`；`argusgate_config_version=2`、`config_updates_total{result="success"}=1`。 |
| 7 停 demo | `demo-provider-b` 优雅停止，退出码 143；`service_instances{state="available"}` 2→1；随后 6 次 GET 全部 `200`，访问日志只出现 `172.28.0.21:8082`；readiness 保持 `UP`（configVersion=2）。demo 关闭日志中 logback 文件错误 0 条，Nacos naming 缓存错误 0 条。 |
| 8 优雅关闭 | gateway 退出码 143，`18081`/`18090` 端口释放；关闭日志中 logback `FileNotFoundException`/父目录创建错误 0 条，Nacos naming 缓存错误 0 条。停止前 readiness 为 `UP`；本次无在途请求，管理端口在 1 秒内停止接受连接，0.5 秒轮询只捕获 `200`→连接失败，未捕获 `503 reason=shutting_down` 的瞬时窗口；该语义由上一轮记录和自动化测试覆盖。 |
| 9 清理与恢复 | `compose down -v` 后本项目容器/网络/卷均为 0；按清单恢复原有 10 个容器，运行集合与演练前一致（`set_match=yes`）；HTTP 复核：80=302、8081=200、8082=200、9999=401、8091=302、8083=200；MySQL/Redis/pgvector healthy。 |

表中的构建耗时和 `request_duration_seconds_sum` 只用于证明构建与指标更新，是共享宿主机上的单次观测，不是延迟、吞吐或可复现构建结论。

**修复复核**

- logback：修复前关闭期报 `/home/argusgate/logs/nacos/*.log`、`/home/demo/logs/nacos/*.log` 的 `FileNotFoundException`；本次重启和停止 demo/gateway 后，相关文件错误为 0。Nacos 日志仍通过应用日志输出到标准输出。
- 容器 home：修复前 gateway 日志约每 100 ms 报 `failed to create cache : dir/home/argusgate/nacos/naming/public`；改用 `--create-home` 后，容器内 `/home/argusgate`、`/home/demo` 存在且可写，naming 缓存错误为 0。
- 新发现（已修复）：Nacos 客户端在关闭期一条 `Send request fail` ERROR 中会打印完整 `accessToken`（第三方客户端行为）。服务器证据已把 `accessToken`/`password` 覆盖为 `<redacted>`，仓库和本记录不含 token。随后在 `gateway-core` 和 `demo-provider` 的 `logging.pattern.console` 中增加敏感字段替换，并新增 `LogRedactionTest` 覆盖消息和异常文本；首轮记录先由配置读取测试验证，随后已用新镜像完成专项容器复测，见下节。

**限制与证据**

- 本地全量 `mvn test`：演练时 932 项通过；日志脱敏修复新增 3 项后 935 项通过，0 失败、0 错误、0 跳过；`git diff --check` 通过。
- 仍是共享云主机、内存上限与 swap 环境；本轮延迟和吞吐数据不具备性能参考价值，不得引用为性能结论。
- 服务器 `/opt/argusgate/src` 保留服务器侧 Maven 镜像适配，不属于仓库可复现构建。
- 证据保存在服务器 `/opt/argusgate/evidence/rerun-20261208/`（已脱敏）；含哈希的临时配置和初始化响应已删除。
- 本记录对应的代码改动已提交为 `17a18a0`，合并于 `2fa4eca`（PR #16）。

## 任务 008 日志脱敏真实容器验证（2026-12-08）

**目的与改动**

- 复现上一轮关闭期 `Send request fail` 中带出完整 `accessToken` 的路径，验证新镜像在真实 Nacos 3.3.0 环境下输出前完成脱敏。
- 本轮脱敏改动仅两个可部署模块的 `logging.pattern.console`、新增 `LogRedactionTest` 和 `docs/observability.md` 契约；未新增生产 Java 类、依赖或模块，`gateway-core` 不依赖 `gateway-center` 的边界不变。
- 替换使用 Logback `%replace(%m%n%ex)`，覆盖消息和异常文本中的 `accessToken`、`refreshToken`、`clientSecret`、`secretKey`、`secret`、`password`、API Key 字段值和 `Bearer` 凭据；独立字段 `token` 也替换，`Client-RequestToken` 等关联标识保留。替换只改字段值，不改变访问日志字段顺序和单行格式。

**环境与发布**

- 宿主机同前：腾讯云 OpenCloudOS 9.4，4 vCPU / 3.6 GiB / 4 GiB swap；演练窗口 2026-12-08 14:07–14:24（CST），窗口内停止原有 10 个 Docker 容器，结束后全部恢复。
- 新镜像由服务器 `/opt/argusgate/src` 构建（`package -DskipTests`）：gateway `sha256:1adaeb647abc...`，demo `sha256:5ac572ddd233...`；源码基线同前两轮（`d8c9b68` + 已同步的 logback/Dockerfile 修复），本轮仅叠加日志脱敏改动，仍未包含 008.2.2 实现；改动前源码备份在 `/opt/argusgate/backup-redaction-20261208/`。
- Nacos 3.3.0 管理员初始化和登录走根路径 `/v3/auth/user/admin`、`/v3/auth/user/login`，配置发布走 `POST /v3/console/cs/config`，均为 form-urlencoded；发布 `argusgate-gateway.json` / `ARGUSGATE` / `public`，回读内容长度 1507、md5 `1eba5a15d34fde03bbabbffcd968e629`。本记录不包含凭据、API Key 明文或可用哈希。
- 6 个容器启动后均为 healthy；gateway readiness 为 `UP`，`configVersion=1`，`nacos_config`、`nacos_discovery`、`redis` 三项为 `up`；正常请求 `GET /api/demo/echo/redaction-1` 返回 `200`，访问日志字段完整。

**脱敏实测**

| 检查 | 实测 |
|---|---|
| gateway `Send request fail` | 8 行；`accessToken` 字段 8 个，未脱敏 0；password 未脱敏 0；Bearer 未脱敏 0；JWT 样式残留 0 |
| 关联标识 | `Client-RequestToken` 字段 4 个，被替换 0 个（作为关联标识保留） |
| 正常访问日志 | 1 行，`status=200`，字段顺序和内容未被替换 |
| 文件/缓存错误 | gateway logback `FileNotFoundException` 0；Nacos naming 缓存错误 0 |
| demo 关闭日志 | password 字段 1 个，未脱敏 0；accessToken 未脱敏 0；文件/缓存错误均为 0 |
| `.env` 精确扫描 | Nacos 管理员密码、demo API Key、API Key 哈希在脱敏证据中均 0 命中 |
| 总判定 | `RESULT=PASS` |

- 失败路径：14:16:41 停止 Nacos，随后停止 gateway；8 条 `Send request fail` 出现在 gateway 关闭日志中（`send_request_fail_found_after_nacos_stop=no`，即停止 Nacos 后到停止 gateway 前的轮询窗口内未捕获，不能表述为“停 Nacos 后立即出现”）。日志中的典型行只保留为：
  `Send request fail, request = ConfigBatchListenRequest{headers={accessToken=<redacted>, ...}}`
- 正常请求的访问日志保持单行 `key=value`，可继续按 `traceId`、`routeId`、`status` 等字段检索；没有因脱敏丢失字段或改变字段顺序。
- 清理使用项目级 `docker compose ... down -v`，未使用全局 prune；项目容器/网络/卷残留均为 0。原有 10 个容器全部恢复，运行集合与演练前一致（`set_match=yes`）；MySQL、Redis、pgvector 为 healthy。恢复后 HTTP 复核：80=302；8081、8082 只绑定 `172.17.0.1`，按该地址访问均为 200（`127.0.0.1` 拒绝连接符合原配置，不代表未恢复）；9999=401、8091=302、8083=200。

**限制与证据**

- 本轮是日志脱敏专项复测，不是任务 008 §12 九项完整复验；未重复限流、熔断、热更新和故障切换项目，只做了启动健康检查、正常请求和关闭期失败路径。
- 脱敏是模式匹配，已验证本次观察到的 Nacos 消息和异常文本；未来新增第三方日志格式仍需补测试。`Client-RequestToken` 当前按关联标识保留，若后续它承载凭据，需要重新定义字段边界。
- 演练中因 Nacos 管理员初始化请求格式不符，清理并重建了本项目演练栈的 Nacos 数据卷；只影响临时 Compose 栈，未触碰原有容器和数据卷。
- 共享云主机、内存上限与 swap 环境下，本轮未做性能采样；任何时延或吞吐数据都不具备性能参考价值。
- 本地 `mvn test`：935 项通过，0 失败、0 错误、0 跳过；`git diff --check` 通过。证据保存在服务器 `/opt/argusgate/evidence/redaction-20261208/`（已脱敏）；对应代码与文档改动已提交为 `17a18a0`，合并于 `2fa4eca`（PR #16）。

## 任务 008.2.2 真实 Compose 定向复测（2026-12-08）

**目的与源码快照**

- 目的：在当前 `main` 上补齐 008.2.2 `ServiceMetrics` 状态机实现后的真实 Compose 证据，并定向复验六项：6 个容器 healthy、正常请求、Prometheus `service_instances`、配置热更新、停一个 demo 后实例数 2→1、gateway 优雅停止与清理。
- 源码：本地 `main` HEAD `2fa4eca`（含 008.2.2 实现 `2c7566a` 与 Nacos 日志修复 `17a18a0`），工作区无未提交改动；`git archive` 打包 `sha256=34ac77f885187c19595f2dbc10012c40c3fb6ff700cb396019569db54baf1705` 传输到服务器 `/opt/argusgate/src`。同步后 `ServiceMetrics.java`、`StateMetrics.java`、`docs/architecture.md`、两个 `application.yml` 的 SHA-256 均与本地 HEAD 一致；服务器侧 `.mvn` Maven 镜像适配与 `deploy/.env` 保留，不属于仓库可复现构建。
- 镜像：gateway `sha256:2e65d11b2f48...`、demo `sha256:2c2fd422b10e...`；Nacos 3.3.0、Redis 8.12.0、Prometheus v3.1.0 版本同前。Nacos 数据卷在本轮重建，管理员初始化与配置发布走控制台 API（宿主机 `127.0.0.1:18080`；客户端口 8848 不提供 v3 控制台 API）。

**环境与边界**

- 宿主机同前：腾讯云 OpenCloudOS 9.4，4 vCPU / 3.6 GiB / 4 GiB swap，Docker 29.6.1、Compose v5.3.0。
- 演练窗口：2026-12-08 16:04–16:14（CST）；窗口内停止原有 10 个 Docker 容器，结束后按清单全部恢复；sshd、tailscale 未动。
- 服务器源码与镜像均在本窗口内重建；部署文件仍为仓库原样加 `/opt/argusgate/compose.override.yml`（gateway 业务口 18090、Redis 去掉宿主机映射、内存上限），未修改仓库部署文件。
- 本轮是定向复测，不是任务 008 §12 九项完整复验；未重复限流、熔断、被动摘除与半开恢复。

**六项实测**

| 项 | 结果 |
|---|---|
| 1 启动健康 | 6 个容器全部 healthy：Nacos、Redis、两个 demo、gateway、Prometheus；readiness `UP`，`configVersion=1`，`nacos_config`、`nacos_discovery`、`redis` 均为 `up`。 |
| 2 正常请求 | 8 次 GET `/api/demo/echo/retest-N` 全部 `200`；访问日志显示 `172.28.0.21:8082` 与 `172.28.0.22:8082` 都被选中，`upstreamAttempts=1`。 |
| 3 Prometheus | target `gateway-core:18081` 为 `up`，`lastError` 为空；`argusgate_service_instances{service="demo-provider",state="available"}=2`、`state="ejected"=0`。 |
| 4 热更新 | 通过 Nacos 控制台 API 整份发布 v2（新增 `drill-hot`）：`configVersion` 1→2，`sourceRevision` `cd2f91e81f1b`→`ca7b598a7c2d`，`routeCount` 3→4；从发布到快照更新观测约 706 ms；`/api/hot/echo/hot-1` 未重启返回 `200`；`argusgate_config_version=2`、`argusgate_config_updates_total{result="success",source="nacos"}=1`。 |
| 5 停 demo | `demo-provider-b` 优雅停止，退出码 143；`service_instances{state="available"}` 2→1，观测约 1.8 s；随后 6 次 GET 全部 `200`，访问日志只出现 `172.28.0.21:8082`；readiness 保持 `UP`（configVersion=2）。demo 关闭日志中 `FileNotFoundException`、`Send request fail`、未脱敏 `accessToken`/`password` 均为 0；匹配到的 2 行 `naming.cache` 是 `ServiceInfoHolder do shutdown` 的 INFO，不是错误。 |
| 6 优雅关闭与清理 | `gateway-core` 退出码 143；日志包含 Netty/Nacos 客户端关闭与 Tomcat `Graceful shutdown complete`；`18081`/`18090` 端口已释放。readiness 轮询捕获 6 次 `200` 后连接失败，本轮未捕获到 `503 shutting_down` 瞬时窗口（语义由自动化测试与 008 首轮记录覆盖）。项目级 `down -v` 后容器/网络/卷残留均为 0。 |

**恢复与最终状态**

- 按预演练清单恢复原有 10 个容器，运行集合与演练前一致（`set_match=yes`）；MySQL、Redis、pgvector 为 healthy。
- 恢复后 HTTP 复核：80=302、8081=200、8082=200、9999=401、8091=302、8083=200；其中 8081/8082 仍只绑定 `172.17.0.1`，按该地址访问正常。
- `sshd`、`tailscaled` 均为 active。

**限制与证据**

- 共享云主机、内存上限与 swap 环境下，本轮延迟、热更新时延与构建耗时只作为单次环境观测，不具备可复现性能参考价值。
- 服务器源码包含 `.mvn` Maven 镜像适配；仓库 Dockerfile 与 pom 未改，最终镜像不包含该适配。
- Nacos 数据卷为本轮重建，管理员密码沿用服务器 `deploy/.env` 中的既有值；记录与证据不含凭据、API Key 明文或可用哈希。
- 本轮只覆盖上述定向六项；008.2.2 的自动化测试结论不变。
- 证据保存在服务器 `/opt/argusgate/evidence/retest-20261208/`（脱敏输出）；本节为该次复测的仓库归档记录。

## 任务 011 配置中心真实演练（未执行）

**状态：未执行。** 以下只是待演练清单，不是真实结果；本地 H2、假 Nacos 发布客户端与静态 Compose 检查不能替代真实 PostgreSQL / Nacos 验证。执行需要启动容器、写数据库并向 Nacos 发布配置，必须先取得用户当次明确批准。

待演练项：

1. 从空库启动 `postgres` 与 `gateway-center`，确认 Flyway 迁移成功、readiness `UP`，且发布轮询不会自动写 Nacos；
2. 将当前 Nacos 完整配置通过 `POST /api/v1/publication/import-current` 导入为基线，确认保存的是原文 MD5、未回写 Nacos；
3. 创建草稿并发布，状态从 `PENDING`/`PUBLISHING` 到 `PUBLISHED`，Nacos 内容与服务端回读一致；
4. 网关快照摘要变化且业务请求仍正常，确认“Nacos 已确认”与“网关已应用”是两个独立状态；
5. 手工修改 Nacos 语义后再次发布与直接回滚，确认均进入 `CONFLICT` 且不覆盖；
6. 按人工恢复流程把 Nacos 恢复到中心最近已确认版本，再回滚到初始基线，生成新版本并恢复网关行为；
7. 重启中心后版本、审计、期望/确认状态和未完成 Outbox 仍可读取并继续处理；
8. 使用两个中心实例或手工租约竞争验证：同一目标只有一个有效执行租约，旧 `lease_token` 不能再提交结果或释放新执行位置；
9. 在真实 PostgreSQL 上核对 `FOR UPDATE`、行锁等待、`LIMIT 1 FOR UPDATE` 与租约交接行为，记录 H2 未覆盖的差异；
10. 检查日志、审计与 API 响应不含管理令牌、数据库/Nacos 密码、完整配置或 Key 哈希。

演练记录必须写明源码提交、环境、命令、结果和未覆盖项。未执行前，任务 011 只能按“代码与本地集成测试完成”描述。
