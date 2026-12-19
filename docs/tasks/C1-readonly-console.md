# 任务 C1：只读控制台（工程骨架 + 总览 + 路由与实例）

## 1. 目标

在 ArgusGate 仓库新增 `gateway-console/` 前端工程（Vue 3 + TypeScript +
Vite + ECharts + Pinia，组件库 Element Plus），交付只读控制台：
总览、路由与实例、配置快照查看。后端补两个只读管理面接口：
指标窗口聚合、实例目录。本期不做登录、不做任何写操作。

## 2. 基线与边界

- 基线：`main` 当前提交（README 公开版 + MIT 已合入）。
- 前端不进 Maven 聚合；开发期 Vite proxy 转发管理面（127.0.0.1:18081）
  与配置中心（127.0.0.1:8081）请求，生产同源。
- 管理面继续只绑回环；新接口只读、脱敏、分页/窗口有界。
- 页面数字全部来自真实接口；无数据展示空态与原因，不做假数据。
- 按既有流程：先列文件清单等确认，工作分支实施，提交拆分见 §7。

## 3. 后端接口（gateway-core 管理面）

### 3.1 指标聚合 `GET /actuator/console/metrics?window=5m|15m|1h`
- 返回窗口内：请求总数、QPS 时序（固定桶数 ≤ 60）、状态码分布、
  outcome 分布、P50/P95/P99、限流拒绝数、熔断打开数、LLM 请求/Token/
  成本/活跃流摘要。
- 数据源为进程内 Micrometer 指标的窗口聚合（环形缓冲采样，采样间隔与
  保留时长有界并写明）；不解析 Prometheus 文本，不新增高基数标签。
- 窗口参数非法返回 400；无样本返回空数组与零值，不报错。

### 3.2 实例目录 `GET /actuator/console/instances`
- 返回每个服务的实例列表：实例标识（脱敏/截断）、版本、权重、协议、
  健康状态、被摘除原因、恢复探测状态、目录最后同步时间与降级标记。
- 不回显完整地址中的敏感信息；地址仅 host:port。

### 3.3 契约与测试
- 两接口写入 `docs/observability.md` 契约章节。
- 自动化测试：聚合计算、窗口边界、空数据、非法参数、脱敏断言。

## 4. 前端工程

```text
gateway-console/
├── package.json / vite.config.ts / tsconfig.json（strict）
├── src/
│   ├── api/        # 请求层：统一错误处理、类型定义
│   ├── stores/     # Pinia：health、metrics、routes、instances
│   ├── views/      # Dashboard、Routes、Instances、Snapshot
│   ├── components/ # 状态灯、时序图、分布图、空态、错误态
│   └── router/
└── tests/          # Vitest
```

- 布局：左侧导航 + 顶栏（健康状态灯、配置版本、刷新间隔选择）。
- 总览：依赖状态卡（Nacos 配置/发现、Redis）、QPS 曲线、状态码分布、
  延迟分位、治理事件计数、LLM 摘要卡；5 秒自动刷新可暂停。
- 路由页：路由表 + 策略展开（鉴权/限流/容错/灰度），数据来自
  `/actuator/configsnapshot`；灰度比例与版本可视化。
- 实例页：按服务分组的实例表，健康/摘除状态色标，降级横幅。
- 快照页：当前配置版本、来源、路由/Key 计数，JSON 只读查看（脱敏）。
- 错误态：后端不可达、401/403/503 分别给出可读提示与重试。

## 5. 非目标

- 不做登录、配置编辑、发布回滚（C2）；不做试验台（C3）。
- 不改核心链路、指标名称与标签契约；不新增高基数标签。
- 不做深色模式与移动端适配（桌面 1280px+ 优先）。

## 6. 验收

```bash
mvn test
cd gateway-console && npm ci && npm run build && npm test
```

- 本地启动 gateway-core + demo 后打开控制台：健康灯、QPS 曲线随请求变化，
  路由与实例与快照一致；停掉下游后实例状态如实变化。
- 前端单测覆盖：指标格式化、窗口切换、空态/错误态渲染。
- README 增加控制台启动说明（开发期 `npm run dev`）。

## 7. 提交拆分建议

1. `feat(core): 增加控制台指标聚合与实例目录只读接口`
2. `feat(console): 初始化前端工程与只读总览`
3. `feat(console): 路由、实例与配置快照页面`
4. `docs(console): 控制台启动与接口契约说明`
