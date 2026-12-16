# 故障演练

从任务 007 开始，本文件记录超时、重试、熔断与实例健康的真实环境验证。任务 005、006 的历史结果分别保留在 [Nacos 部署说明](../deploy/nacos/README.md) 和 [Redis 部署说明](../deploy/redis/README.md)，不搬迁或改写。

## 执行状态与证据边界

**任务 007.1 已于 2026-12-06 完成真实 Nacos 3.3.0、Redis 8.12.0 与本地双 `demo-provider` 实例的手动故障演练，全部 10 项必检证据已归档至文末“任务 007.1 真实故障演练记录（2026-12-06）”，任务 007 可关闭。**

任务 008 §12 的九项真实 Compose 演练已于 2026-12-08 完成，记录见文末；该次演练的源码快照为 `d8c9b68`，不含随后合并的 008.2.2 实现，版本关系与可复现性边界见对应章节。

**任务 014A 已于 2026-12-15 在隔离 Compose project `argusgate-drill` 中完成 009～013 综合真实组件演练：源码快照 `a603a77`，另叠加任务 014 工作分支的演练/压测脚本；最终复跑 145 项检查中 142 项通过、3 项失败，失败项为已确认的产品行为缺陷/契约偏差（Nacos 发现恢复、PostgreSQL 故障时中心错误码、优雅关闭取消响应状态），详见文末「任务 014A」章节。014B 的 8 类压测基线见 [压测记录](benchmark.md)。**

**上述三项失败项已由任务 014.1 修复，并于 2026-12-16 在同一隔离 Compose 环境中复跑：146 项检查全部通过（146 PASS / 0 FAIL），包括 `nacos_discovery_recovery`、`postgres_write_failure`、`postgres_recovery`、`graceful_shutdown_inflight` 及其新增断言；详见文末「任务 014.1」章节与[脱敏演练证据](evidence/fault-drill-2026-12-16.json)。**

**任务 014.1.1 的受影响场景复核为 12/12 PASS；随后按用户追加要求，于 2026-12-16 在全新隔离栈完成全量 157 项演练（157/157 PASS）与 014B 8 类场景 3 轮压测复跑，记录与证据边界见文末「任务 014.1.1」章节和[压测记录](benchmark.md)。**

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

## 任务 014A 真实 Compose 综合演练记录（2026-12-15）

### 环境、源码与执行边界

- **目的与范围：** 在隔离 Compose project `argusgate-drill` 中串联验证任务 009～013 的 HTTP、Dubbo 泛化、SDK 注册、真实 Redis 限流、配置中心/PostgreSQL/Nacos、灰度、假 LLM 非流式与 SSE，以及 8.8 故障与恢复矩阵。未调用任何真实收费模型或第三方 provider。
- **宿主机：** 腾讯云 OpenCloudOS 9.4，Linux `6.6.119-49.22.oc9.x86_64`，AMD EPYC 7K62 **4 vCPU**，内存约 3.6 GiB（3,832,578,048 bytes）+ 4 GiB swap，磁盘约 40 GB；Docker 29.6.1、Compose v5.3.0。压测与演练客户端与容器同机，非独立压测机。
- **源码快照：** 生产 Java 源码与 `a603a77` 一致；`deploy/drill/` 演练/压测脚本、`docs/` 与部署 override 为任务 014 工作分支改动（执行时未提交）。镜像 ID（前 12 位）：`gateway-core` `7d7a0e81f425`、`gateway-center` `c9ff23ee7dc3`、`demo-provider` `d532b31a46a4`、`fake-llm` `c53aaff3cc89`；`deploy/drill/bench_core.py` 与 `verify_core.py` 在服务器侧执行，文档记录的是最终修补后的脚本行为。
- **隔离与安全：** 只启动本 project 的 10 个容器（Nacos、Redis、PostgreSQL、gateway-center、两个 demo、gateway-core、Prometheus、两个 fake LLM provider）；所有宿主机端口仅绑定 `127.0.0.1`，PostgreSQL 不发布宿主机端口；数据卷独立；`.env` 与 `secrets.json` 权限 `0600` 且不在仓库内；报告不含明文 Key、管理令牌、provider 凭据或完整配置。
- **环境适配与授权：** 经用户当次授权临时停止原 10 个业务容器（记录在服务器 `/opt/argusgate/pre-drill-containers-014-20261215-221322.txt`，权限 600），演练结束后恢复并核对；服务器侧使用 `docker-compose.drill-limits.yml` 限制内存（gateway 640 MiB、demo 320 MiB×2、fake provider 128 MiB×2、Redis 160 MiB、PostgreSQL 256 MiB、center 384 MiB、Nacos 1 GiB、Prometheus 256 MiB，无 CPU 配额）。默认 `deploy/docker-compose.yml` 的启动行为未改。
- **执行命令：**

```bash
cd /opt/argusgate/src-014
ARGUSGATE_DRILL_RUNTIME_DIR=/opt/argusgate/drill-014 \
ARGUSGATE_DRILL_ENV_FILE=/opt/argusgate/drill-014/.env \
./deploy/drill/verify.sh
```

演练时最终输出为 `/opt/argusgate/drill-014/verify-final2.out`（清理后副本归档在 `/opt/argusgate/evidence/014-20261215/verify-final2.out`），逐项原始聚合证据归档在 [`docs/evidence/fault-drill-2026-12-15.json`](evidence/fault-drill-2026-12-15.json)（脱敏，145 条记录，含每项 check/expected/actual/occurredAt）；服务器证据目录为 `/opt/argusgate/evidence/014-20261215/`。

### 总体结果

最终干净复跑：**145 项检查，142 PASS，3 FAIL**。分组结果：

| 组 | 检查数 | PASS | FAIL | 结论 |
|---|---:|---:|---:|---|
| `startup` | 10 | 10 | 0 | 启动、端口、readiness/快照、SDK 注册与 Prometheus 正常 |
| `http_dubbo` | 19 | 19 | 0 | HTTP/Dubbo 正常路径、错误映射、重试边界、线程隔离正常 |
| `ratelimit` | 12 | 12 | 0 | 令牌桶并发、维度隔离、429 头/日志/指标、热更新不重置正常 |
| `config_center` | 23 | 22 | 1 | 发布/回滚/漂移/审计/重启持久化正常；`postgres_write_failure` 违反 503 契约 |
| `gray` | 11 | 11 | 0 | 稳定分桶、单调性、协议/版本过滤、回退与基线不溢出正常 |
| `llm_nonstream` | 18 | 18 | 0 | 用量/成本、并发配额、伪造字段拒绝、主备切换正常 |
| `llm_sse` | 18 | 18 | 0 | 事件顺序、首事件前切换、已输出不拼接、取消/背压/超时/保守结算正常 |
| `fault_matrix` | 33 | 31 | 2 | 多数故障恢复通过；Nacos 发现恢复与优雅关闭取消状态两项失败 |
| `final` | 1 | 1 | 0 | 恢复基础配置与 fake provider 默认状态 |

### 8.1 启动与 SDK 注册

- **前置与操作：** `prepare.sh` 完成静态校验、镜像构建/启动与初始配置发布；检查 10 个容器健康与端口绑定；读取 readiness、配置快照与 Prometheus target；停止 demo B 等待 Nacos 收敛后再恢复。
- **预期：** 10 个服务健康，端口仅 `127.0.0.1`，PostgreSQL 无宿主机端口；readiness `UP`；快照与中心一致；两个 demo 的 HTTP/Dubbo 实例元数据完整；停止 demo B 后实例注销，恢复后重新注册。
- **实际（10/10 PASS）：**
  - 10 个容器均为 `running/healthy`；发布端口仅绑定回环（gateway `8080/18081`、Nacos `8848/9848/18080`、Redis `6379`、center `8081`、demo A/B `18082/18083`、Prometheus `9090`、fake provider `18091/18092`）；PostgreSQL 仅显示内部 `5432/tcp`，无宿主机发布。
  - readiness HTTP 200、`status=UP`，`nacos_config`/`nacos_discovery`/`redis` 均为 `up`；配置快照 `configVersion=2`、`routeCount=16`、`apiKeyCount=2`、`sourceRevision=0a77e7c9d619`，与中心确认内容摘要一致；访问日志 `configVersion=2`、`routeId=http-basic`、`status=200`；Prometheus target 为 `up`（值 `1`）。
  - Nacos `demo-provider` 与 `demo-dubbo-provider` 各 2 个实例，服务/分组/端口正确：HTTP `8082`、Dubbo `20880`，权重 v1=`5.0`/v2=`1.0`，元数据 `scheme=http/dubbo`、`argusgate.sdk.version=1`、`argusgate.service.version=v1/v2`。停止 demo B 后仅剩 v1 实例（`172.28.0.21:8082`）；恢复后实例数回到 2，HTTP 探针 `200`。
- **恢复与证据：** 恢复 demo B 后目录与流量正常；见 `startup.*`（`all_services`、`ports_loopback`、`postgres_no_port`、`gateway_readiness`、`config_snapshot`、`sdk_registration`、`sdk_deregister`、`sdk_reregister`、`access_log_config_version`、`prometheus_target`）与完整 JSON。

### 8.2 HTTP 与 Dubbo

- **前置与操作：** 基础配置包含 HTTP echo、Dubbo echo/add/fail/delay 与灰度路由；使用隔离随机 Key 调用，分别停止 v1 实例、停止实例后发 POST、阻塞 Dubbo 调用同时探测普通 HTTP。
- **预期：** HTTP 正常转发且原始 Key 不到下游；Dubbo 泛化参数转换严格；业务失败 502、超时 504；POST 和非幂等 Dubbo 不重试；可重试 GET 按预算重试；停 v1 后流量走健康 v2；Dubbo 阻塞不占 EventLoop。
- **实际（19/19 PASS）：**
  - HTTP echo `200`，下游身份 `apiKeyId=drill-alpha-0003`、`owner=owner-a`、`keyLeaked=false`；访问日志含最终字段与 traceId。
  - Dubbo echo `200` 返回 `"echo:hello-014"`，日志 `grayCohort=candidate`、`grayVersion=v2`，实际实例 `172.28.0.22:20880`；add `200` 返回 `5`，非法参数 `400 BAD_REQUEST`；fail `502 BAD_GATEWAY`；delay `504 GATEWAY_TIMEOUT`（约 `103.4 ms`，日志 `upstreamAttempts=1`）；无权限路由 `403 FORBIDDEN` 且不调用上游。
  - POST 到已停止实例返回 `504 GATEWAY_TIMEOUT`（约 `2002.8 ms`），日志 attempts=1，不增加重试指标；静态 GET `max-attempts=3` 返回 `504`（约 `6002.5 ms`），日志 `attempts=3`。
  - 停止 v1 后健康 v2 处理 GET `200`（约 `5.0 ms`）；阻塞 Dubbo 调用期间普通 HTTP 仍 `200`（约 `6.3 ms`）。
- **恢复与证据：** 停止的实例在检查后恢复；见 `http_dubbo.*`（含 `*_log`、`post_retry_metric`、`dubbo_event_loop_isolation` 等）。

### 8.3 Redis 限流

- **前置与操作：** 基础配置含 `rate-key`（容量 3）、`rate-owner`（OWNER 维度）、`rate-bench`（高容量）等路由；并发突发、耗尽桶、验证 429 头/日志/指标、维度隔离、热更新容量到 5 再等待补充。
- **预期：** 成功数不超过容量与补充量；不同 key/owner 互不影响；429 带限流头与 traceId；热更新不重置已有桶，新策略立即生效。
- **实际（12/12 PASS）：**
  - 并发突发状态 `[200,200,429,...,200,429...]`，成功/拒绝计数 `3/7`；`429` 带 `x-ratelimit-limit: 3`、`x-ratelimit-remaining: 0`、`retry-after: 1`、`x-ratelimit-reset`、`x-trace-id`；日志 `rateLimitOutcome=rejected`、`rateLimitDimension=API_KEY`、`upstreamAttempts=0`；指标 `allowedDelta=3`、`rejectedDelta=7`。
  - 不同 Key/OWNER 隔离：key A 耗尽 `[200,200,429]` 时 key B 仍 `200`；热更新发布后 `configVersion=3`，观测应用时延约 `2584 ms`（单次环境观测，受心跳/轮询窗口影响）；耗尽后立即调用仍 `429` 且响应头 `x-ratelimit-limit: 5`、`remaining: 0`（桶未重置）；约 1 秒后按新策略补充，请求恢复 `200`；随后恢复基础策略。
- **恢复与证据：** `ratelimit.*` 全通过，证据含每次状态、头、日志字段、指标增量和配置版本。

### 8.4 配置中心、Nacos 与回滚

- **前置与操作：** 中心已导入基线；依次创建非法草稿、发布新路由、在途慢请求期间发布灰度比例、回滚历史版本、人工修改 Nacos 制造语义漂移、恢复 Nacos 后重新发布并回滚；停止 PostgreSQL 验证写入失败与重启持久化。
- **预期：** 非法草稿拒绝且无副作用；发布/回滚在中心、Nacos 和网关快照一致；在途请求固定旧快照；人工漂移进入 `CONFLICT` 且不覆盖；审计记录操作者/原因且不含密钥；PostgreSQL 停止时网关流量不受影响、中心写入返回约定安全错误，重启后版本/审计/确认状态可读。
- **实际（22/23 PASS，1 项失败）：**
  - 非法草稿/未知字段被拒且版本、发布状态、Nacos 内容不变；未发布路由 `404 ROUTE_NOT_FOUND`。
  - 发布新路由后中心任务 `PUBLISHED`、Nacos 回读 `exact match`、网关 `configVersion=5`、`sourceRevision=10c4f36a5e2f`，新路由请求 `200` 且日志记录新版本；在途慢请求在发布到 `configVersion=6` 后仍使用旧快照约 `4017 ms` 后 `200`。
  - 回滚复制历史内容生成新版本并应用到网关（`sourceRevision` 回到 `0a77e7c9d619`）；回滚后新增路由 `404`；审计包含 `CREATE_DRAFT`/`PUBLISH_FAILED`/`PUBLISH_REQUESTED`/`PUBLISH_SUCCEEDED`/`ROLLBACK_REQUESTED`、操作者 `drill-admin`、原因 `014A change gray basis points while request in flight`，敏感信息泄漏 `false`。
  - 人工漂移后中心任务 `CONFLICT`、`lastErrorCode=REMOTE_DRIFT`、确认版本不变且未覆盖 Nacos；恢复 Nacos 后重新发布并回滚成功。
  - PostgreSQL 停止时网关 HTTP 仍 `200`；中心写入失败实际返回 **HTTP 500 `INTERNAL_ERROR`**（本次最终运行约 `28 ms`，耗时受连接池状态影响），响应体安全（不含凭据/异常/堆栈）但**不符合预期的 `503 INFRASTRUCTURE_UNAVAILABLE` 契约**；PostgreSQL 重启后版本 `71/71`、审计 `223/223` 与确认版本一致（`postgres_recovery` PASS）。
- **恢复与证据：** PostgreSQL 与中心在检查中恢复，基础配置由最终步骤恢复；失败项与证据见 `config_center.postgres_write_failure` 及完整 JSON。

### 8.5 灰度路由

- **前置与操作：** 配置 `demo-gray` 路由基线 v1/候选 v2、`API_KEY_ID` 分桶；Key A 与 Key B 分别验证 HTTP/Dubbo 归属、重复请求稳定性、提高候选比例、停止候选实例验证 `BASELINE` 与 `FAIL` 回退，以及停止基线实例验证不溢出。
- **预期：** 同一分流键归属稳定；比例只增加候选集合；协议和版本过滤正确；候选不可用按策略回退基线或明确失败；基线失败不溢出候选；日志/指标/快照不泄漏分流键。
- **实际（11/11 PASS）：**
  - Key A HTTP 走 `candidate/v2` 实例 `172.28.0.22:8082`，Key B 走 `baseline/v1` 实例 `172.28.0.21:8082`；各重复 3 次归属稳定；Dubbo 同样按 `20880` 协议/版本分别选择 v2/v1；快照扫描无分流键/API Key/owner 泄漏。
  - 灰度决策指标记录 `cohort=baseline,reason=bucket` 值 3 与 `candidate` 值 4；提高候选比例后 Key B 进入 candidate，Key A 不回退；停止候选后 Key A 仍 `200`，日志 `grayFallback=true, grayVersion=v1`、fallback 指标增量 1；`fallback=FAIL` 返回 `503 SERVICE_UNAVAILABLE` 且 `gray_failed_metric` 增长；基线实例全部停止时基线请求 `503`、不回溢，候选 Key 仍 `200`。
- **恢复与证据：** 恢复演示实例与基础灰度比例；见 `gray.*`（`snapshot_no_split_key`、`gray_metrics` 等）。

### 8.6 LLM 非流式与配额

- **前置与操作：** 本地 fake primary/fallback 分别监听，配置逻辑模型 `chat-default`、部署模型 `model-a/model-b` 与有限每日配额；发送正常、变用量、伪造控制字段、并发/顺序耗尽、不同 owner 和主备切换请求。
- **预期：** 返回逻辑名、provider 收部署模型名；控制字段被拒绝；实际 usage 结算且输入/输出价格分别计费；并发不超配额、耗尽不调用 provider；owner 隔离；可切换错误只调用 fallback 一次；已有 usage 的错误不重试。
- **实际（18/18 PASS）：**
  - 正常请求 `200`，响应 `model=chat-default`，primary 收到 `model-a` 仅 1 次，usage `10/5/15`，日志 `costMicrounits=5`、`quotaResult=settled`、`failover=false`、`usage_unknown=false`。
  - 伪造 provider/地址/凭据控制字段返回 `400 BAD_REQUEST`，provider 请求增量 `0`；变用量 `100/20/120` 日志 `costMicrounits=27`（`ceil(100×150000/1e6)+ceil(20×600000/1e6)`）。
  - 并发配额竞争状态 `[429,200]`，拒绝码 `LLM_QUOTA_EXCEEDED`、`retry-after=30723`，provider 仅调用 1 次；顺序耗尽 `[200,200,200,429]`，provider 3 次；不同 owner 请求 `200`。
  - primary 503 切换：`deployment=fallback`，primary 1 次、fallback 1 次，成本 6，日志 `failover=true`，指标 `reason=http_503` 增量 1；primary 返回带 usage 的 503 时不切换：primary 1 次、fallback 0 次，响应 `503 SERVICE_UNAVAILABLE`，日志 `failover=false`、`costMicrounits=5`。
- **恢复与证据：** fake provider 状态每项后重置；见 `llm_nonstream.*`。

### 8.7 LLM SSE

- **前置与操作：** fake provider 支持首字节延迟、首事件前断开、首事件后断开、慢客户端/无 `[DONE]` 等控制；设置较小空闲超时、总时长上限和保守结算条件，逐项发送 SSE 请求。
- **预期：** 首完整事件先于流结束；心跳/usage/DONE 顺序正确；首事件前超时/断开只切换一次；已输出不拼接 fallback；客户端取消上游并只结算一次；慢客户端不无界缓存；空闲/总时长终止；usage 缺失保守结算并记录原因。
- **实际（18/18 PASS）：**
  - 正常流 `200`、`Content-Type: text/event-stream`，事件类型 `[content, heartbeat, content, usage, done]`，首内容约 `17.7 ms`、总时长约 `114.5 ms`；provider 只生成 1 次（`first_event_written=1`），日志 `streamResult=completed, costMicrounits=5`；结束后 `argusgate_llm_streams_active=0`。
  - 首字节超时约 `1011 ms` 后切换 fallback（`deployment=fallback`，primary 1 次、fallback 1 次），指标 `reason=first_byte_timeout`；首事件前断开切换 fallback（primary `dropped_before_first_event=1`、fallback `first_event_written=1`，指标 `reason=before_body`）。
  - 首事件输出后断开：fallback 请求 `0`，响应仅已收到事件，`streamResult=aborted`、`failover=false`、`usage_unknown=true`，保守结算增量 `1`、`usage_missing` 增量 `1`；客户端取消后 provider `cancelled=1`、fallback 0 次，日志 `streamResult=cancelled`，配额仅结算一次。
  - 慢客户端背压期间活动流最多 1、provider 活跃 1、结束后 0（本轮堆内存增量约 1 MiB（GC/采样波动，不作容量结论））；空闲超时约 `2006.3 ms` 返回 `streamResult=idle_timeout`；总时长上限约 `5003.1 ms` 返回 `max_duration`（收到 25 个事件后终止）；缺少 usage 时日志 `usage_unknown=true`、`streamResult=completed`，指标 `usage_missing`/`conservative` 均增量 1。
- **恢复与证据：** 每项重置 fake provider 状态并恢复默认；见 `llm_sse.*`。

### 8.8 故障与恢复矩阵

| 故障 | 前置/操作 | 预期 | 实际（HTTP/日志/指标/恢复） | 判定 |
|---|---|---|---|---|
| 单个 demo 停止 | 停止 demo B，查 Nacos 并恢复 | 实例注销，恢复后重新注册 | 目录 2→1（仅 v1），恢复后回到 2，探针 200 | PASS |
| 全部 demo 停止 | 停止 A/B 后请求 HTTP 路由 | 503、无实例不误记熔断健康失败 | HTTP 503 `SERVICE_UNAVAILABLE`，`log upstreamAttempts=0`，`healthEventsDelta=0`，无上游调用 | PASS |
| Redis 停止（FAIL_OPEN） | 停 Redis，访问限流路由、LLM 与普通 HTTP | 限流放行并记 degraded；LLM 配额 fail-closed；普通 HTTP 正常 | readiness HTTP200/整体 UP，组件 `redis=degraded`；限流 `200` 日志 `rateLimitOutcome=degraded`；LLM `503`（`SERVICE_UNAVAILABLE`）且 provider 0 次；普通 HTTP `200` | PASS |
| Redis 恢复（FAIL_OPEN） | 重启 Redis，不重启网关 | 限流恢复且无需重启 | 连续请求状态 `[200,200,429,...]`，限流重新生效；LLM 配额恢复；随后切 FAIL_CLOSED 验证 `503 RATE_LIMIT_UNAVAILABLE`、`upstreamAttempts=0`、普通 HTTP 200，再恢复 FAIL_OPEN 并重建网关 | PASS |
| Nacos 停止 | 停 Nacos，查 readiness 与业务 | 旧快照/目录继续服务，readiness 依赖降级 | HTTP 与 Dubbo 均 `200`，配置快照 `configVersion=1`、`sourceRevision=f8347c12660f` 不变；readiness HTTP200 但 `nacos_config`/`nacos_discovery` 均 `degraded` | PASS |
| Nacos 恢复 | 重启 Nacos，等待同步并发布配置 | 配置发布同步恢复；服务目录恢复实例 | 配置发布同步到 `d893bc569be0` 成功；Nacos 实例数 2；但网关服务目录 gauge 仍 `0`，HTTP 返回 `503 SERVICE_UNAVAILABLE`、`upstreamAttempts=0`；仅重启网关后 gauge=2、HTTP 200 | **FAIL（发现恢复缺陷）** |
| PostgreSQL 停止 | 停 PostgreSQL，访问网关与中心写入 | 网关流量不受影响；中心安全失败 | 网关 HTTP `200`；中心写入返回 `500 INTERNAL_ERROR`（约 28 ms），响应安全但错误码不符合契约；恢复 PostgreSQL 后版本/审计/确认状态不变 | **FAIL（错误码契约）** |
| 中心停止 | 停 gateway-center，访问网关与恢复中心 | 网关继续使用 Nacos 当前配置 | 网关 HTTP `200`，快照 `sourceRevision=d893bc569be0` 不变；中心恢复后发布状态可读（确认版本/`stateRevision` 一致） | PASS |
| primary provider 停止 | 停 primary 后发 LLM 请求，再恢复 | 首事件前切换 fallback，只生成一次 | HTTP `200`，`deployment=fallback`，primary 1 次、fallback 1 次；日志 `failover=true`，指标 `reason=connect` 增量 1；primary 重启后可重新直连 | PASS |
| fallback 也失败 | primary/fallback 均故障后请求 | 统一错误、无第三次尝试、配额保守结算 | HTTP `503 SERVICE_UNAVAILABLE`，primary 1 次、fallback 1 次；`quotaTotalDelta=1`、`conservativeDelta=1`、`quotaErrorsDelta=0`，日志两侧字段完整 | PASS |
| 网关优雅关闭 | 预热 Dubbo drain 路由；发起短/长在途请求并停止网关；轮询 readiness | readiness 先降级，短请求 200，长请求取消，退出有界 | readiness 在约 33 ms 起返回 `503 DOWN`，随后连接拒绝；短请求 `200`（约 1520 ms）；长请求客户端收到 **HTTP 500 `INTERNAL_ERROR`**，而访问日志记录 `status=499` 取消，存在响应与日志不一致；容器约 `10704 ms` 退出且停止，重启后加载当前配置 | **FAIL（取消响应状态）** |

### 失败项、已知缺陷与脚本修正记录

**产品行为缺陷/契约偏差（记录证据，修复另拆 014.1 等任务；本任务未重写生产模块）：**

1. **Nacos 重启后网关服务发现不重新同步实例** — `fault_matrix.nacos_discovery_recovery`。Nacos 恢复且配置发布同步成功后，网关 discovery 依赖状态恢复，但服务目录 `argusgate_service_instances{state="available"}` gauge 保持 `0`，普通 HTTP 路由返回 `503 SERVICE_UNAVAILABLE`、`upstreamAttempts=0`；重启 gateway 后恢复为 2 且请求 `200`。影响：Nacos 重启后下游路由需重启网关才能恢复，不能接受为生产高可用行为。
2. **PostgreSQL 故障时配置中心错误码偏离契约** — `config_center.postgres_write_failure`。数据库停止时创建草稿返回 HTTP `500 INTERNAL_ERROR`，而约定应为 `503 INFRASTRUCTURE_UNAVAILABLE`；最终运行约 28 ms 返回，响应体安全无凭据/堆栈。影响：调用方无法按约定错误码区分基础设施不可用，重试/告警语义不稳定。
3. **网关优雅关闭取消的在途请求客户端收到 500，与访问日志 499 不一致** — `fault_matrix.graceful_shutdown_inflight`。关闭超时取消长请求时，客户端观察 HTTP `500 INTERNAL_ERROR`，访问日志记录 `status=499`（cancelled）；短请求 `200`，进程退出约 `10.70 s` 有界且 readiness 先降级。影响：客户端无法将取消识别为连接/请求取消，响应码与日志口径不一致。

**演练脚本问题（非产品缺陷，已在最终复跑前修正）：**

- `ratelimit.bucket_exhausted` 原固定最多 3 次 drain 请求，等待回满后可重新 `200`；改为最多 12 次连续请求直到首次 `429`，并记录 `drainStatuses`。
- `config_center` PostgreSQL 重启等待原误取响应字典的 `"status"` 键导致 `KeyError` 超时；改为检查 `total` 字段。修正后最终复跑 `ratelimit.*` 12/12、`config_center.postgres_recovery` 通过；失败项只剩上述 3 个产品问题。

### 未执行项与证据边界

- **未调用任何真实收费模型或真实第三方 provider：** 未验证真实费用、账单一致性、真实首 token/生成延迟、第三方限流重试或模型返回差异；所有 LLM 证据来自本地 fake provider。
- **未验证生产多实例与高可用：** 单网关、单中心、单 Nacos、单 Redis、单 PostgreSQL；未执行任务 011 中的双中心实例租约竞争、旧 `lease_token` 越权提交、真实 PostgreSQL 行锁等待交接等并发演练；PostgreSQL 仅验证单中心停止/重启后的持久化读取。
- **未验证生产网络与安全边界：** 无 TLS、管理面鉴权、反向代理、Kubernetes、备份恢复、网络分区、跨主机延迟/容量。
- **未做长时间 soak/容量极限：** 未做小时级稳定性、SSE 16 流以上的并发/背压极限、Dubbo 线程池饱和梯度或跨主机压测；单机 4 vCPU 结果不能外推到生产。
- **真实环境边界：** 服务器使用 Composer override/内存限制及临时停止原 10 个容器；生产 Java 与源码快照 `a603a77` 一致，但 `deploy/drill/` 脚本为工作分支改动，镜像由服务器侧 Maven 适配构建；本记录是单次环境观测与功能/缺陷证据，不是可复现构建或性能结论。
- **清理与恢复（2026-12-15 23:37～23:41 CST 实际执行）：** `./deploy/drill/cleanup.sh --delete-credentials` 返回 `status=ok`、`composeDownRc=0`、`remaining={containers:0, networks:0, volumes:0}`、`credentialsDeleted=true`；随后删除运行时目录 `/opt/argusgate/drill-014`（含 `.env`、`secrets.json`、初始渲染配置、日志和临时结果）与服务器临时源目录 `/opt/argusgate/src-014`，仅保留脱敏证据在 `/opt/argusgate/evidence/014-20261215/`（权限 700/600）。按预演练清单恢复原 10 个容器：运行集合 `set_match=True`（expected=10/actual=10）；MySQL、Redis、pgvector 为 `healthy`；恢复后 HTTP 复核：`127.0.0.1:80=302`、`172.17.0.1:8081=200`、`172.17.0.1:8082=200`、`127.0.0.1:9999=401`、`127.0.0.1:8091=302`、`127.0.0.1:8083=200`（8081/8082 只绑定 `172.17.0.1`，通过回环访问不可达符合原配置）；`sshd`、`tailscaled` 为 `active`；`argusgate-drill` project 残留容器/网络/数据卷均为 0，未执行全局 prune。本记录只保留脱敏聚合状态、版本、traceId、耗时和日志字段，不含明文凭据或完整配置。

## 任务 014.1 缺陷修复与隔离复跑记录（2026-12-16）

### 环境、源码与复跑范围

| 项目 | 本次记录 |
|---|---|
| 实施基线 | `main` 合并提交 `c0bd893c`（PR #29，014.1 文档合并）；工作分支 `fix/task-014.1-drill-defects` |
| 源码快照 | 基线 + 014.1 未提交工作树修改；复跑时 `git diff` 补丁快照 SHA-256 为 `4e8d00047721453fcbd731de72a0b0dd50c49f008f108715f921ad78b13395d1`，服务器临时源目录 `/opt/argusgate/src-014.1` 由该工作树复制（排除 `.git`、`target`、`deploy/.env`、本地 IDE/编码工具文件，并在服务器侧补充既有 Maven 镜像适配 `.mvn`，未进入仓库） |
| 运行环境 | 腾讯云 OpenCloudOS 9.4，AMD EPYC 7K62（4 vCPU），约 3.6 GiB 内存，Docker 29.6.1 / Compose v5.3.0；沿用 014A 隔离 project `argusgate-drill`、独立数据卷、随机 `0600` 凭据与仅回环端口；演练前按授权停止原 10 个容器 |
| 本次镜像 | 仅重新构建 `gateway-core` `4ba370ca187b`、`gateway-center` `fac7830171e9`（前 12 位镜像 ID）；`demo-provider` `d532b31a46a4` 与 `fake-llm` `c53aaff3cc89` 复用 014A 既有镜像；生产镜像内仅保留应用 jar，构建耗时/单次延迟不作性能结论 |
| 复跑范围 | 全量 `verify.sh`（不是仅跑失败项）：9 组共 **146 项检查，146 PASS / 0 FAIL**；比 014A 的 145 项多出新增的恢复后灰度/依赖断言和取消日志细分断言 |
| 证据归档 | 服务器 `/opt/argusgate/evidence/014.1-20261216/`（目录 `0700`、文件 `0600`）：`prepare.json`、`verify-results.json`、`verify-summary.json`、`verify.out`、`cleanup.json`、`restore-summary.txt`；仓库脱敏结果 [`docs/evidence/fault-drill-2026-12-16.json`](evidence/fault-drill-2026-12-16.json) |

分组结果：`startup` 10/10、`http_dubbo` 19/19、`ratelimit` 12/12、`config_center` 23/23、`gray` 11/11、`llm_nonstream` 18/18、`llm_sse` 18/18、`fault_matrix` 34/34、`final` 1/1。`verify.sh` 退出码 `0`，`verify-summary.json` 记录 `failed=0`。

### 缺陷一根因定位（回答任务 §5.2）

1. **停止 Nacos 时目录不是被清空。** 断开期间网关保留旧目录和旧快照，HTTP、Dubbo 仍返回 `200`，目录实例数保持原值；`argusgate_service_instances{state="available"}` 变为 `0` 发生在网关重连 Nacos 之后，是重连时立即拉取到空结果并替换了目录，而不是指标口径错误。
2. **重连订阅会触发，但空结果把目录覆盖为空，后续没有确认路径。** Nacos 重启后其内部注册表尚未包含重新注册的 demo 实例；网关重连时立即执行一次 fetch，拿到空实例列表并发布为空目录。旧实现只依赖这次重连 fetch 和后续推送事件补齐，未在空结果后继续确认或对账；服务端重启后监听/推送没有把后续注册事件补回，于是目录持续为空。`NacosGatewayRuntime` 又只按连接布尔值报告依赖状态，导致 `nacos_discovery` 显示 `up` 而目录实际为空。
3. **配置通道与发现通道恢复路径不同。** 配置通道在恢复后由配置发布同步流程重新读取并发布完整候选；发现通道只有重连时的一次立即 fetch 和事件推送，没有“重连后目录仍需确认”的状态，也没有事件缺失时的兜底读取。
4. **旧实现依赖推送和单次重连拉取，没有错过变更的兜底。** 断连期间或重连竞态中错过的注册变化，只能寄希望于下一条推送事件；事件未送达或早于订阅稳定到达时，目录无法自愈。

**修复：** `ServiceSubscriptionCoordinator` 在重连后设置 `recoveryPending`，重连空结果先延迟确认（前两次保留旧非空目录，第三次才发布空目录但继续保持待确认）；推送事件仍为主路径并清除待确认。仅当连接已恢复且通道失败或待确认时，复用现有 `argusgate-discovery-control` 单线程调度器运行单飞低频对账：默认间隔 `15s`、`±20%` 抖动（12–18s），单次 Nacos 命名请求超时 `3000ms`，恢复后取消降级对账；`close` 取消任务并以代次丢弃迟到回调。未新增线程或监听器，重复订阅幂等。`NacosGatewayRuntime` 改为连接正常且 `!degraded()` 才报告 `up`；配置项 `argusgate.discovery.reconcile-interval` 默认 15s、范围 1ms–5m，已同步 `docs/config-reference.md`。

### 缺陷二根因与修复

旧实现中仓储方法内的 `DataAccessException` 已有安全映射，但事务代理在进入方法前创建事务失败时抛出 `CannotCreateTransactionException`，它不是 `DataAccessException`，落到通用异常处理并返回 `500 INTERNAL_ERROR`；读路径和发布/回滚/导入等写路径都缺少统一的事务基础设施异常映射。

**修复：** `ApiExceptionHandler` 集中把 `DataAccessException`、`CannotCreateTransactionException`、`TransactionSystemException`、`TransactionTimedOutException` 映射为既有 `503 INFRASTRUCTURE_UNAVAILABLE`，响应体固定为 `service is temporarily unavailable`，日志只记录异常简单类名；校验、冲突、鉴权等既有异常映射保持不变。事务边界未改动，审计/Outbox/发布状态仍由原事务保证原子性；所有 API 读路径也走同一安全 503 口径，不把业务校验错误映射为 503。

### 缺陷三取消口径与修复

**选定口径：** 关闭超时取消在途请求时直接关闭连接、不写 HTTP 响应，日志保留 `status=499`。进程正在退出，写 503 既与关闭竞态，也容易让客户端误判“未处理”并重试可能已到达下游的非幂等请求；直接断连准确表达“结果未知”。已写出部分响应或 SSE 事件的请求同样直接关闭，不拼接或伪造完整响应；配额/流终态仍只结算一次。

**修复：** 新增 `CancellationSource`（`shutdown_cancelled`、`client_disconnected`、默认 `cancelled`），`RequestContext` 首次写入后不被后续回调覆盖，`ResponseStream` 冻结唯一终态与来源。停机登记回调传 `SHUTDOWN`，Netty 断开/写失败传 `CLIENT_DISCONNECTED`；`GatewayHttpHandler` 取消分支直接 `ctx.close()`，不再写 500。访问日志追加 `outcome` 字段，请求指标 `argusgate.http.requests` 既有 `outcome` 标签扩展上述取值；LLM `streamResult` 与 LLM 指标保持既有 `cancelled` 枚举，配额仍由唯一终态结算。详细契约见 `docs/observability.md` 与 `docs/config-reference.md`。

### 受影响场景复跑结果

| 检查 | 实际结果 | 判定 |
|---|---|---|
| `fault_matrix.nacos_discovery_recovery` | Nacos 自身健康且 `demo-provider`/`demo-dubbo-provider` 目标实例可查询（各 2 个、v1/v2 齐全）后开始计时；**292.4 ms** 内两项目录 gauge 均恢复为 `2`，HTTP、Dubbo、灰度 HTTP/Dubbo 均返回 `200`；`withinWindow=true`（窗口上限 `30000ms`，脚本等待上限 `60000ms`）。该耗时是本次单次环境观测，不作性能结论 | **PASS** |
| `fault_matrix.nacos_discovery_recovery_gray` | 恢复后灰度日志：HTTP Key A `v2/172.28.0.22:8082`、Key B `v1/172.28.0.21:8082`；Dubbo Key A `v2/172.28.0.22:20880`、Key B `v1/172.28.0.21:20880`，`grayFallback=false` | **PASS** |
| `fault_matrix.nacos_discovery_dependency_recovery` 与 `nacos_recovery_sync` | `nacos_config`、`nacos_discovery` 均为 `up`；恢复后配置发布同步成功，网关 `sourceRevision=ec318e160ff4` | **PASS** |
| `config_center.postgres_write_failure` 与 `postgres_write_safe_failure` | 停止 PostgreSQL 后网关 HTTP 仍 `200`；中心写接口返回 **HTTP 503 `INFRASTRUCTURE_UNAVAILABLE`**（该次写请求约 `44.2ms`，从网关探测到写失败的整体记录约 `57.5ms`，仅作单次观测）；响应体仅含固定消息与 requestId，不含凭据/异常/堆栈 | **PASS** |
| `config_center.postgres_recovery` | PostgreSQL 重启后版本 `8/8`、审计 `27/27`、确认版本前后一致，中心可继续读取与发布 | **PASS** |
| `fault_matrix.graceful_shutdown_inflight` | readiness 首次观测约 `31.7ms` 起返回 `503 DOWN`；短在途请求 `200`（约 `1511ms`）；长在途请求客户端观察到连接关闭且无 HTTP 响应（`status=null`、`error=RemoteDisconnected`、`bodyBytes=0`）；容器约 `10680ms` 有界退出并停止 | **PASS** |
| `fault_matrix.graceful_shutdown_short_log` 与 `graceful_shutdown_long_cancel_log` | 短请求日志 `status=200 outcome=success`；长请求日志 `status=499 errorCode=- outcome=shutdown_cancelled durationMs=10409 routeId=demo-dubbo-drain upstreamAttempts=1`；不再出现 HTTP 500 与取消日志不一致 | **PASS** |
| 其他全量组 | 启动/SDK、HTTP/Dubbo、限流、配置中心其余场景、灰度、LLM 非流式、LLM SSE、故障矩阵其余项与 final 恢复全部通过，共 146/146 | **PASS** |

**未执行与边界：** 本次复跑未重新压测（014B 基线保留，仅作相对基线），未调用真实收费模型；`client_disconnected` 与 SSE 部分响应取消的单次结算由回归测试覆盖，本次演练断言的是停机超时取消路径。单机 4 vCPU、共享宿主机与单次恢复耗时不能外推生产 SLA。

**清理与恢复（2026-12-16 13:45～13:47 CST 实际执行）：** `./deploy/drill/cleanup.sh --delete-credentials` 返回 `status=ok`、`composeDownRc=0`、`remaining={containers:0, networks:0, volumes:0}`、`credentialsDeleted=true`；随后删除临时运行时目录 `/opt/argusgate/drill-014.1`（含 `.env`、`secrets.json`、临时渲染配置与日志）和服务器临时源目录 `/opt/argusgate/src-014.1`，仅保留脱敏证据在 `/opt/argusgate/evidence/014.1-20261216/`（权限 700/600）。按预演练清单恢复原 10 个容器：运行容器数 `10/10` 与清单一致；MySQL、Redis、pgvector 为 `healthy`；恢复后 HTTP 复核：`127.0.0.1:80=302`、`172.17.0.1:8081=200`、`172.17.0.1:8082=200`、`127.0.0.1:9999=401`、`127.0.0.1:8091=302`、`127.0.0.1:8083=200`；`sshd`、`tailscaled` 为 `active`；`argusgate-drill` project 残留容器/网络/数据卷均为 0，未执行全局 prune。本记录只保留脱敏聚合状态、版本、traceId、耗时和日志字段，不含明文凭据或完整配置。

## 任务 014.1.1 评审后续修复记录（2026-12-16）

| 项目 | 本次记录 |
|---|---|
| 实施基线 | `main` 合并提交 `28993a1`（PR #31，014.1.1 任务文档合并）；工作分支 `fix/task-014.1.1-review-followup-fixes` |
| 源码快照 | 基线 + 014.1.1 未提交工作树；复核时代码/脚本补丁（`gateway-core`、`gateway-center`、`deploy/drill/verify_core.py`）的 `git diff` SHA-256 为 `8c03efbd49642043ad50106a6439dc20339c1ba74fb476f5eb2164f497ed0cd6`；服务器临时源目录 `/opt/argusgate/src-014.1.1` 由该工作树复制（排除 `.git`、`target`、`deploy/.env`、本地 IDE/编码工具文件，并在服务器侧补充既有 Maven 镜像适配 `.mvn`，未进入仓库） |
| 自动化验证 | `mvn test` 全量通过：gateway-model 264、gateway-core 1053、gateway-center 98、gateway-sdk 98、demo-provider 25，合计 1538 项，0 失败 / 0 错误 / 0 跳过 |
| 本次镜像 | 重新构建 `gateway-core` `c8219c95231a`、`gateway-center` `3cbe5aae4888`（前 12 位镜像 ID）；`demo-provider` `d532b31a46a4` 与 `fake-llm` `c53aaff3cc89` 复用既有镜像；生产镜像只保留应用 jar，构建耗时/单次延迟不作性能结论 |
| 真实环境复核 | 2026-12-16 14:41～14:45 CST 在隔离 Compose project `argusgate-drill` 按任务 014.1.1 §6 执行 `ARGUSGATE_VERIFY_GROUPS=followup ./deploy/drill/verify.sh`，**12/12 PASS**（0 失败）：停 PostgreSQL 时中心写接口返回 503 `INFRASTRUCTURE_UNAVAILABLE` 安全响应，恢复后版本/审计/确认版本一致；Nacos 重启后 30 秒窗口内目录与路由恢复；重连后实例不回来时确认空目录、readiness 恢复、40 秒降级对账停止，实例重新注册后目录恢复非空。均为单次观测，不外推 SLA |

### 问题一：合法缩容到零时恢复状态永不清除

014.1 的重连确认在空结果确认满次数后仍保持 `recoveryPending`；服务在 Nacos 重启期间合法缩容到零、或目录原本为空时，待确认状态没有退出路径，readiness 长期降级且降级对账永不停止。

**修复：** `ServiceSubscriptionCoordinator` 将空确认计数与目录是否需要保留解耦：重连后前两次空结果继续延迟并保留旧非空目录，第 3 次确认后发布空目录并清除 `recoveryPending` 与空确认计数，记录一次 `sync=recovered instances=0`，`degraded()` 归假并停止降级对账；清除后由既有订阅推送事件恢复正常非空目录。确认次数、对账间隔、抖动与拉取超时维持原值。补充连续空结果、目录原本为空重连、确认空后重新注册与确认窗口内实例回来回归测试。

### 问题二：中心 503 映射范围过宽

014.1 把全部 `DataAccessException` 与无条件 `TransactionSystemException` 映射为 503，Service 层另有 14 处宽泛的 `DataAccessException` 包装，导致完整性冲突与 SQL/映射类程序错误被误报为基础设施不可用。

**修复：** `ApiExceptionHandler` 只把资源不可用类 `DataAccessResourceFailureException`（含资源故障子类）、`CannotCreateTransactionException`、`TransactionTimedOutException` 以及原因或应用异常（`getApplicationException()`，包括事务回滚也失败时）确认为上述基础设施异常的 `TransactionSystemException` 映射为 503 `INFRASTRUCTURE_UNAVAILABLE`；无法确认原因的 `TransactionSystemException`、完整性冲突、数据校验与 SQL/映射类 `DataAccessException` 返回 500 `INTERNAL_ERROR` 并记录异常简单类名，响应继续脱敏。`VersionService`、`PublicationService`、`PublicationStatusService`、`AuditService` 移除重复的宽泛包装，由 `ApiExceptionHandler` 集中分类；事务边界、审计/Outbox/发布状态原子性与既有校验/冲突/鉴权映射保持不变，`IdempotencyService` 的 `DuplicateKeyException` 冲突口径不变。补充分类单元测试与非 503 集成回归测试。

**真实环境暴露并已修复的遗漏：** 第一版复核实现只遍历异常 cause 链；真实停库时连接被 PostgreSQL 终止，Spring `TransactionTemplate` 在回滚也失败时抛出 `TransactionSystemException`，其 `getCause()` 为 `SQLException`，而原始 `DataAccessResourceFailureException` 保存在 `getApplicationException()`，导致停库写接口一度返回 500 `INTERNAL_ERROR`。随后让分类逻辑递归检查 `TransactionSystemException.getApplicationException()`、cause 链与 suppressed，并补充回滚失败形态的单测；最终实跑停库写接口恢复为 503 `INFRASTRUCTURE_UNAVAILABLE`。`docs/architecture.md` 与 `docs/config-reference.md` 已同步为“原因或应用异常确认”。

### 真实环境复核结果（2026-12-16 14:42:28～14:45:17 CST）

- **配置中心与 PostgreSQL：** `postgres_down_gateway` 网关 HTTP `200`（约 `12.1ms`）；`postgres_write_failure` / `postgres_write_safe_failure` 返回 HTTP 503 `INFRASTRUCTURE_UNAVAILABLE`，写失败耗时约 `42.1ms`（探测记录约 `59.8ms`，单次观测），响应体仅含 `code`、固定 `message`、`requestId` 与空 `field`，不含连接/异常/堆栈细节；`postgres_recovery` 恢复后版本 `1/1`、审计 `3/3`、确认版本均保持 `85d06f28-5d74-4688-b07d-b63cd62c13f4`。
- **Nacos 重启恢复：** 停 Nacos 期间旧快照与目录继续服务，HTTP `200` 且 `configVersion=1`、`sourceRevision=1252741939df` 不变；Nacos 恢复后 30 秒窗口内 `demo-provider` 与 `demo-dubbo-provider` gauge 均为 `2`，HTTP/Dubbo 路由均 `200`（恢复观测约 `723.4ms`，单次观测），`nacos_discovery` 依赖状态恢复 `up`。
- **重连后实例不回来：** 停 Nacos 同时停 `demo-provider-a/b`，仅启动 Nacos 后网关日志在 `06:44:04.861Z/06:44:04.872Z` 出现 `discovery sync=deferred reason=empty-recovery`，在 `06:44:08.777Z/06:44:08.779Z` 出现 `sync=recovered ... instances=0`；随后 gauge 为 `0/0`、readiness HTTP `200 UP`、`nacos_discovery` 依赖状态 `up`。继续观察 40 秒，`lastSuccess` 保持 `2026-12-16T06:44:08.779040197Z` 不变且 `discovery sync=` 日志行数 `4 → 4`，证明降级对账停止；之后启动两个 demo-provider，约 `12588.7ms` 后 gauge 恢复 `2/2` 且 readiness 保持 `200`。真实环境日志从 `deferred` 到 `recovered instances=0` 约 `3.9s`，短于 `15s±20%` 降级对账间隔；空目录同步也可能由 Nacos 订阅推送事件直接完成（本次未对拉取与推送路径单独打点），两次空确认窗口与第 3 次确认发布的定时路径由单元测试覆盖。
- **最终恢复：** `final.restore` 校验网关基础 revision 恢复为 `1252741939df`。

**环境约束与适配：** 宿主机根分区复核前仅约 `690MiB` 可用；Nacos v3.3.0 standalone 首次启动会在其独立数据卷 `protocol/raft/*/log/` 预分配四个约 `144MiB` 的 RocksDB WAL（合计约 `576MiB`），全新卷启动时曾触发 `No space left on device` 并使 Nacos 以 `Local Disk Full,Exit` 退出。为不改动无关系统文件、不执行全局 prune，也不修改仓库 Compose 配置，仅在本次演练窗口将隔离 project 的 `argusgate-drill_nacos-data/_data/protocol/raft` 子目录挂载为 `768MiB` tmpfs（数据卷其余目录仍在磁盘，其他容器与文件未触碰），随后 `prepare.sh --skip-build` 成功、followup 组 12/12 PASS；演练结束前先卸载该 tmpfs 再执行清理。

**脱敏证据：** `/opt/argusgate/evidence/014.1.1-20261216/`（权限 `700/600`）保留最终 `prepare-final.json`、`verify-final.out`、`verify-results-final.json`、`verify-summary-final.json`、`nacos-discovery-sync-lines.txt`、`cleanup-final.json`、`restore-summary.txt`、`runtime-environment.txt`，以及之前两次尝试的脱敏输出；仅含聚合状态、版本、traceId、耗时与脱敏日志字段，不含明文凭据或完整配置。

**清理与恢复（2026-12-16 14:46～14:47 CST 实际执行）：** 先停止演练容器并卸载 tmpfs，`./deploy/drill/cleanup.sh --delete-credentials` 返回 `status=ok`、`composeDownRc=0`、`remaining={containers:0, networks:0, volumes:0}`、`credentialsDeleted=true`；删除临时运行时目录 `/opt/argusgate/drill-014.1.1` 与临时源目录 `/opt/argusgate/src-014.1.1`，确认 `argusgate-drill` project 容器/网络/数据卷残留均为 `0`，未执行全局 prune。按预演练清单恢复原 10 个容器，运行数 `10/10` 与清单一致，MySQL、Redis、pgvector 为 `healthy`；应用预热后 HTTP 复核：`127.0.0.1:80=302`、`172.17.0.1:8081=200`、`172.17.0.1:8082=200`、`127.0.0.1:9999=401`、`127.0.0.1:8091=302`、`127.0.0.1:8083=200`；`sshd`、`tailscaled` 为 `active`。

**边界：** 上述 014.1.1 复核先只执行任务 014.1.1 §6 指定的 followup 受影响场景组；随后按用户追加要求完成全量 157 项演练矩阵与 014B 压测复跑，见下节。未调用真实收费模型；所有耗时均为共享 4 vCPU 单机演练环境的单次观测，不能外推生产 SLA。

### 全量矩阵与压测复跑（2026-12-16 15:11～15:25 CST，用户追加要求）

用户随后明确要求补跑此前未执行的完整演练矩阵与 014B 压测。仍使用隔离 Compose project `argusgate-drill`，源码与镜像沿用 014.1.1 复核快照（补丁 SHA-256 `8c03efbd49642043ad50106a6439dc20339c1ba74fb476f5eb2164f497ed0cd6`；镜像 `gateway-core` `c8219c95231a`、`gateway-center` `3cbe5aae4888`、`demo-provider` `d532b31a46a4`、`fake-llm` `c53aaff3cc89`），在全新隔离数据卷上执行 `prepare.sh --skip-build` 后复跑。演练窗口内仅将隔离 project 的 `argusgate-drill_nacos-data/_data/protocol/raft` 子目录挂载为 `1024MiB` tmpfs（原因同前，未修改仓库 Compose 配置，未执行全局 prune）。

- **全量演练矩阵：** 2026-12-16 15:11:06～15:18:36 CST 执行完整 `./deploy/drill/verify.sh`（9 组共 **157 项**，为原 146 项加 014.1.1 新增 followup 组 11 项），**157 PASS / 0 FAIL**，`final.restore` 恢复基础配置通过；包含停 PostgreSQL 503、Nacos 重启恢复、重连空目录确认与对账停止等全部既有及新增场景。
- **首次运行说明：** 14:59:11～15:06:29 CST 在首个全新栈上的全量运行为 156/157，仅 `llm_sse.slow_client_backpressure` 失败：1.5 秒暂停期间 provider 已完成 200×64 KiB 事件流（`providerActiveDuring=0`、`completed=1`），而 `streamsActiveDuring=1`、堆增量约 `5.7MiB` 仍满足有界内存断言；同栈单跑该组时背压断言通过（`providerActiveDuring=1`、`cancelled=1`），但旧栈配额已消耗导致该组后 3 项返回 429，故不作为验收结果。随后重建全新隔离栈重跑完整矩阵全部通过；首次失败与探针输出均保留在证据目录，说明该断言对 loopback 缓冲区时序敏感，不能把首次失败误判为 014.1.1 产品回归。
- **014B 压测：** 2026-12-16 15:20:34～15:23:43 CST 在另一全新隔离栈执行 `./deploy/drill/bench.sh --rounds 3 --duration 5 --warmup 2`，8 类场景各 3 轮均有效（无超时、连接错误或非预期状态），结束后恢复基础配置。摘要与边界见[压测记录](benchmark.md)。同机共享 4 vCPU 结果只作相对观测，不覆盖 2026-12-15 基线，也不作为可复现性能或生产容量结论。
- **清理与恢复：** 2026-12-16 15:24～15:25 CST 先停止演练容器并卸载 tmpfs，`./deploy/drill/cleanup.sh --delete-credentials` 返回 `status=ok`、`composeDownRc=0`、`remaining={containers:0, networks:0, volumes:0}`、`credentialsDeleted=true`；删除临时运行时目录 `/opt/argusgate/drill-full-20261216` 与临时源目录 `/opt/argusgate/src-full-20261216`，未执行全局 prune。按预演练清单恢复原 10 个容器，运行数 `10/10` 与清单一致，MySQL、Redis、pgvector 为 `healthy`；HTTP 复核：`127.0.0.1:80=302`、`172.17.0.1:8081=200`、`172.17.0.1:8082=200`、`127.0.0.1:9999=401`、`127.0.0.1:8091=302`、`127.0.0.1:8083=200`；`sshd`、`tailscaled` 为 `active`。
- **脱敏证据：** `/opt/argusgate/evidence/full-rerun-20261216/`（权限 `700/600`）保留 `prepare*.json`、`verify-results-pass.json`、`verify-summary-pass.json`、`verify-full-pass.out`、首次 156/157 的 `attempt1-*`、`probe-sse-*`、`bench-results.json`、`bench-full.out`、`cleanup.json`、`restore-summary.txt`；证据文件已按演练凭据值扫描，无明文凭据命中。
