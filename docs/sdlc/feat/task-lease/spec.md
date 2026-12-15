# Spec: 任务续租（heartbeat）与租约过期回收

本轮取代 `docs/sdlc/feat/task-claim/spec.md` 里「heartbeat 与租约到期不在本轮范围」的部分；任务信封、capability、错误体的协议本身继续有效，见 `contracts/openapi.yaml` 与 `contracts/schemas/`。

## 问题

`POST /api/tasks/claim` 已经把租约发给 worker，但平台没有心跳端点、也没有任何人看 `lease_expires_at`：worker 正在执行的任务在平台眼里 60 秒后仍然停在 `claimed`，worker 崩溃或失联后那一行永远不变成 `expired`，到期后也没有任何操作被拒绝——队列只进不出，卡死的任务看不出来也回收不了。

## 方案

worker 用一条 `POST /api/tasks/{task_id}/heartbeat` 上报自己的身份来续租：命中就把这条任务的租约到期时刻重置为「此刻 + 租约时长」，返回新的租约时长；不是自己领的、已经结束的、已经过期的，各自收到明确的拒绝，不再有「貌似续上了」的模糊地带。租约一到期，平台把任务标成终态 `expired`：心跳路径当场拒绝并顺手标记，另有一个固定周期的后台扫描器兜底，worker 崩溃或再不来心跳时行也不会永远僵在 `claimed`。

## 用户故事

1. 作为 worker 运维者，我想让执行时间超过 60 秒的任务通过周期心跳一直持有执行权，以便长任务不被误判为失联。
2. 作为 worker 运维者，我想在租约已失效时收到 410 并停止续租，以便尽快放弃这个任务而不是继续提交无人接收的结果。
3. 作为平台维护者，我想在 worker 崩溃或失联后让任务自动变成 `expired`，以便一眼看出哪些任务已被放弃、它们曾归谁所有。
4. 作为 worker 运维者，我想在请求体写错时立刻收到 400，以便把配置错误和租约失效区分开。
5. 作为平台维护者，我不想多个后端进程同时扫过期任务时互相破坏数据，以便水平扩容不需要额外协调。

## 实现决策

**协议**：请求体只有 `worker_id`，响应 200 只有 `lease_seconds`，都是裸对象、不包 `ApiResult`。`worker_id` 走严格校验，规则与 capability 一致：缺字段、非字符串、空串、超长、未知字段一律 400 并立即返回。数据库不可用（含死锁重试耗尽）统一 503 「任务队列不可用」，worker 据此退避重试而不是当成致命错误。

**判定顺序固定为「过期优先于归属」**，四步，全用数据库时钟 `NOW(3)`：

1. 任务不存在 → 404 「任务不存在」。路径里的 `task_id` 不做 UUID 格式校验，非法格式直接按字符串查不到，同样 404。
2. 状态不是 `claimed`（`expired` / `succeeded` / `failed`）→ 410 「任务租约已失效」，不看 `worker_id`。
3. 仍是 `claimed` 但 `lease_expires_at <= NOW(3)` → 410，并在同一条条件 UPDATE 里顺手把该行刷成 `expired`。
4. 仍是 `claimed`、未过期、`worker_id` 与本行不一致 → 409 「任务不属于该 worker」；一致 → 命中心跳。

第 2 步不看 `worker_id`、第 3 步先于归属比较，都是故意的：410 表示「这个任务已经不属于任何 worker，请停止并丢弃结果」，对已过期任务回答 409 会让崩溃后重连的 worker 以为还有机会。

**续租**：命中时把 `lease_expires_at` 重置为 `NOW(3) + lease_seconds`，`claimed_at` 保持首次领取时刻不动。续租无上限：不设最长执行时长、不设最大续租次数，任务级的执行超时归 worker 自己管。`lease_seconds` 始终取当下的配置值 `agentlab.claim.lease-seconds`（默认 60），不落库——因此**续租之后 `lease_expires_at - claimed_at` 不再等于 `lease_seconds`**，别再拿两列之差反推或断言当前租约参数。

**过期回收有两条路径、同时生效**：心跳路径上的第 3 步（被动判定），加上每进程一个的补充扫描器。扫描器周期硬编码 5 秒（不做配置项，理由与 claim 的扫描周期相同），每次执行一条条件 UPDATE（`status = 'claimed' AND lease_expires_at <= NOW(3)`），批量把过期行刷成 `expired`。两条路径写同一个状态、后写者落空，因此天然多实例安全，不加分布式锁、不做分批。

**`expired` 保留归属**：`worker_id` / `claimed_at` / `lease_expires_at` 三列在 `expired` 行上保留，不置空，作为排查痕迹。数据库 CHECK 按此放宽：`expired` 允许三列非空，`pending` 仍要求三列全空，`claimed` 仍要求三列全非空。**`expired` 是终态，不自动重投回待领取队列**，是否重新入队留给后续轮次。

## 测试决策

三个 seam，全部走真实 MySQL（Testcontainers）与真实 Flyway，不 mock 任何组件。

- **HTTP 集成测试（唯一的行为 seam）**：200 只含 `lease_seconds` 且值与配置一致；续租后库中 `lease_expires_at` 被推后而 `claimed_at` 不变；连续多次心跳都成功（证明无上限）；400 的反例（缺字段、空串、未知字段）；404 含非法 UUID 路径；410 分别覆盖「已 `expired`」「已 `succeeded`」「仍 `claimed` 但租约已过期」三种成因，并断言后者把行刷成了 `expired`；非本人且未过期 → 409；非本人且已过期 → 410（钉住「过期优先于归属」）；数据库不可用 → 503。
- **数据库层测试**：V4 迁移后，`expired` 行允许三列非空、`pending` 行带归属被拒、`claimed` 行缺归属被拒。
- **扫描器测试**：直接调用扫描组件触发一次扫描，断言过期行变 `expired`、保留三列、未过期行与其它状态的行不受影响；连续两次扫描结果一致（幂等）。

**不测**：定时周期本身是否 5 秒（触发靠直接调用组件方法）、调度器线程的启动与停机、worker 进程（`MyCode`）联调、并发多实例扫描（安全来自单条条件 UPDATE，不加锁无行为可测）。

## 不在范围

- complete 端点及其 409 / 410 / 幂等语义。
- 租约到期后的自动重新入队、重投次数上限与退避。
- 管理端页面/接口展示租约字段与过期任务。
- worker 注册端点、能力缓存与限流。
- 修改 `MyCode` 的 worker 代码（其心跳线程已存在且对 404 / 409 / 410 / 5xx 的处理与本轮行为对齐）。

## 补充说明

契约要改一处：`contracts/openapi.yaml` 的 heartbeat 响应表补上 400 与 503（请求体严格校验与数据库不可用都是本轮新增的对外行为），示例与 schema 不变。

轮询与扫描的两个 5 秒周期都是硬编码常量，测试与压测只能真实等待或直接调组件方法，调快需要改代码。

`expired` 行保留归属列意味着「归属列非空 ⇔ 状态为 claimed」这条不变量本轮起不再成立，读到非空归属列时必须同时看状态。

术语见 `GLOSSARY.md` 的「心跳」「过期回收」「租约」；取舍记录见 `docs/adr/0007-lease-expiry-and-heartbeat-semantics.md`。
