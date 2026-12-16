# 014A / 014B 隔离演练环境

本目录只在**隔离 Compose 项目** `argusgate-drill` 中运行真实组件演练与压测，
不改变默认 `deploy/docker-compose.yml` 的启动行为。目标是把任务 009～013
的 HTTP、Dubbo 泛化、Nacos 注册发现、配置中心、灰度、LLM 配额与 SSE 链路
放到真实 PostgreSQL / Redis / Nacos 上验证，并采集可追溯的压测基线。

> 边界：这是一套单机本地演练环境，不是生产高可用部署。宿主机压测数据只能
> 作为相对基线；不能外推到生产容量，也不代表已验证生产流量。

## 1. 拓扑与端口

```
client / drill script
        |
        v
gateway-core ---- Redis（限流与 LLM Token 配额）
    |   |
    |   +-------- Nacos（配置与服务发现）
    |
    +------------ demo-provider-a（HTTP/Dubbo, v1）
    +------------ demo-provider-b（HTTP/Dubbo, v2）
    +------------ fake-llm-primary / fake-llm-fallback
gateway-center -- PostgreSQL（不发布宿主机端口）
       |
       +--------- Nacos CAS 发布与回读
Prometheus ------- gateway-core 管理面
```

所有宿主机端口仅绑定 `127.0.0.1`：

| 服务 | 宿主机端口 | 说明 |
|---|---:|---|
| Nacos HTTP / gRPC / 控制台 | 8848 / 9848 / 18080 | 仅本地访问 |
| Redis | 6379 | 仅演练凭据可访问 |
| gateway-center | 8081 | 管理 API |
| gateway-core | 8080 / 18081 | 网关数据面 / 管理面 |
| demo-provider-a | 18082 | v1，权重 5.0 |
| demo-provider-b | 18083 | v2，权重 1.0 |
| Prometheus | 9090 | 抓取 gateway-core |
| fake-llm-primary / fallback | 18091 / 18092 | 容器内监听 8088 |
| PostgreSQL | 不发布 | 仅 Compose 内部网络 |

（以上 fake provider 端口以 `deploy/docker-compose.drill.yml` 为准：primary
`127.0.0.1:18091`、fallback `127.0.0.1:18092`，容器内监听 `8088`。）

`deploy/docker-compose.drill.yml` 追加两个可控假 provider、网关 LLM 启动配置和
中心 LLM 能力白名单；`deploy/docker-compose.drill-limits.yml` 只在共享 4 vCPU /
3.6 GiB 主机上设置内存上限，不是生产规格建议。

## 2. 凭据与数据隔离

- `init-env.sh` 生成全新的随机本地凭据；`deploy/.env` 和运行时
  `secrets.json` 权限必须为 `0600`，不得进入仓库、日志、截图或报告。
- 明文客户端 API Key 与管理令牌只保存在 `secrets.json`（运行目录默认
  `$TMPDIR/argusgate-drill-runtime`）；`deploy/.env` 只放部署所需哈希与
  provider 随机值，示例见 `deploy/.env.example`。
- 演练 project 名默认为 `argusgate-drill`，拥有独立容器、网络与数据卷；
  PostgreSQL 不发布端口，避免与本机其它实例混淆。
- 日志与 `evidence/*.json` 只保存聚合状态、版本、traceId、耗时和脱敏字段，
  不保存 Authorization、明文 Key 或 provider 凭据。

## 3. 脚本

所有脚本都接受以下环境变量覆盖：`ARGUSGATE_DRILL_PROJECT`（默认
`argusgate-drill`）、`ARGUSGATE_DRILL_RUNTIME_DIR`（默认
`${TMPDIR:-/tmp}/argusgate-drill-runtime`）、`ARGUSGATE_DRILL_ENV_FILE`（默认
`deploy/.env`）和 `ARGUSGATE_DRILL_SECRETS_FILE`。

```bash
# 1) 生成本地隔离凭据（写 .env 与 0600 secrets.json；已有文件时不覆盖）
./deploy/drill/init-env.sh

# 2) 静态校验 Compose、构建镜像、启动并初始化演练配置
./deploy/drill/prepare.sh

# 3) 运行 014A 全量演练（8 组真实组件检查与故障注入）
./deploy/drill/verify.sh

# 可选：只跑指定组，例如 startup,rate_limit
ARGUSGATE_VERIFY_GROUPS=startup,rate_limit ./deploy/drill/verify.sh

# 4) 运行 014B 压测（默认 3 轮 × 10s + 2s warmup）
./deploy/drill/bench.sh
./deploy/drill/bench.sh --scenarios gateway-http,llm-nonstream --rounds 3 --duration 5 --warmup 2

# 5) 查看运行状态
./deploy/drill/status.sh

# 6) 清理：只删除本 project 的容器、网络和命名数据卷，不使用全局 prune
./deploy/drill/cleanup.sh --delete-credentials
rm -f deploy/.env          # cleanup 只删除 secrets.json，.env 需自行移除
```

说明：

- `prepare.sh` 仅在所有依赖健康后渲染并发布初始演练配置；重复执行注意
  已有配置和版本。`--skip-build` 可复用已构建镜像。
- `verify.sh` 输出每个检查项的 PASS/FAIL 及证据，完整结果写入运行时
  `evidence/verify-results.json`；失败检查不会掩盖后续清理与恢复。
- `bench.sh` 每次运行追加写入 `evidence/benchmark-results.json`，并恢复
  基础配置；环境/限制详见 `docs/benchmark.md`。
- fake provider 只在本 project 内使用，不访问外网，不调用任何真实收费模型。
  它通过 `deploy/drill/fake-llm/` 的本地实现提供 OpenAI 兼容 Chat
  Completions，可按请求控制状态码、首字节延迟、事件间隔、usage、断开与
  响应体大小，并记录请求计数和已输出首事件状态。
- 演练中发现缺陷时，先保留复现日志和证据，不在演练脚本中顺带修复生产
  业务逻辑；修复拆分为 014.1 等后续任务。

## 4. 结果与证据

- 014A 实际结果、每项前置/操作/预期/实际状态/恢复与失败清单：
  [`docs/fault-drills.md`](../../docs/fault-drills.md) 的「任务 014A」章节。
- 014.1 三项缺陷修复、隔离 Compose 全量复跑（146/146 PASS）与清理恢复记录：
  [`docs/fault-drills.md`](../../docs/fault-drills.md) 的「任务 014.1」章节；脱敏复跑证据：
  [`docs/evidence/fault-drill-2026-12-16.json`](../../docs/evidence/fault-drill-2026-12-16.json)。
- 014B 压测环境、方法、三轮结果、资源指标与瓶颈判断：
  [`docs/benchmark.md`](../../docs/benchmark.md)；原始脱敏聚合结果：
  [`docs/evidence/benchmark-2026-12-15.json`](../../docs/evidence/benchmark-2026-12-15.json)。
- 服务器上保留的脱敏证据与日志仅包含聚合数据和脱敏字段；清理后不应残留
  `.env`、`secrets.json`、临时渲染配置或明文凭据。
- 本目录脚本的源码快照与运行环境记录在对应演练/压测文档中；真实容器结果
  是单次环境观测，不是可复现的性能承诺。
