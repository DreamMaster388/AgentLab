# Spec: 任务领取（claim）与长轮询

本轮取代 `docs/sdlc/feat/feat/task-create/spec.md` 里「claim 不在本轮范围」的部分与 `contracts/` 中 claim 的「未实现」描述；任务信封、capability、错误体的协议本身继续有效，见 `contracts/openapi.yaml` 与 `contracts/schemas/`。

## 问题

`task` 表里已经堆着 `pending` 行，但 `/api/tasks/claim` 只有契约没有实现：worker 拿到平台地址也无从领取，队列只进不出。worker 侧现有客户端已经在调这个端点，并会按 30s 长轮询等待，现在等来的只有 404。

## 方案

worker 用一条 `POST /api/tasks/claim` 上报自己的身份、能执行的执行器与愿意等待的时长，平台从待领取队列里按入队顺序取一条交给它。命中就返回自包含的任务信封；没有可领的任务就挂起请求，等有任务再返回，等到期限仍没有则返回 204 让 worker 稍后再来。多个 worker 同时领取时，同一条任务最多被一个 worker 拿到。领取成功后任务从待领取队列消失，并记下是谁领的、什么时候领的、租约何时到期。

## 用户故事

1. 作为 worker 运维者，我想让 worker 只领取自己声明能执行的任务类型，以便不同执行器不必部署同一个进程。
2. 作为 worker 运维者，我想让 worker 在队列空时挂起等待而不是高频空转，以便减少无谓的数据库查询。
3. 作为平台维护者，我不想同一条任务被两个 worker 同时执行，以便不产生两份互相覆盖的结果。
4. 作为 worker 运维者，我想在请求体写错时立刻收到 400，而不是干等一整轮轮询后拿到 204 去别处找原因。
5. 作为 worker 运维者，我想在平台数据库不可用时收到 503，以便按退避策略重试而不是当成致命错误退出。

## 实现决策

**协议不变**：请求体即 capability，命中 200 即任务信封，无任务 204，错误体 `{"detail": ...}`。响应裸对象、不包 `ApiResult`，五个键必须齐全。

**请求体校验走严格路线，不夹紧也不忽略**：缺 `worker_id`、`executors` 缺失/为空/含非法执行器/重复、`wait_seconds` 越出 `[0, 60]`、出现未知字段，一律 400 且立即返回（不进入挂起）。`wait_seconds` 缺省 30，允许小数，向下取整到毫秒作为挂起截止点。校验在反序列化后按 schema 语义逐字段做，避免后端默认的宽松映射放过未知字段。

**存储**：`task` 增加三列，均可空——`worker_id`、`claimed_at`、`lease_expires_at`。数据库 CHECK 保证 `status = 'claimed'` 时三列非空、其余状态三列皆空，使「已领却无人认领」的行无法存在。`lease_seconds` 不落库：它是领取时的参数，可由 `lease_expires_at - claimed_at` 推出，不存第二份真相。`claimed_at` 与 `lease_expires_at` 全用数据库时钟计算，不取应用服务器时间。

**租约默认 60 秒**，配置项 `agentlab.claim.lease-seconds`，随信封下发。

**并发领取**：每次尝试一个独立短事务，事务内只有「选取」与「置为 claimed」两句，提交后才构造响应。选取用 `FOR UPDATE SKIP LOCKED`，因此并发请求会跳过对方已锁住的行而不是互相等待，一条任务最多被分配一次。置为 claimed 的更新带 `status = 'pending'` 条件并校验影响行数，作为兜底。队列顺序按 `(created_at, task_id)` 全局 FIFO，不按执行器分组——worker 声明多个执行器时也按入队顺序取，不保证各执行器的公平性。

**长轮询用请求内循环**：`t = 0` 先试一次，无任务则等待固定 5 秒再试，直到截止点返回 204。扫描周期是硬编码常量，不设配置项；`wait_seconds = 0` 只试一次。等待期间不持有数据库连接、不持有行锁，也不感知客户端断开（循环会跑满期限）。

**失败路径**：请求体不合规 400；数据库访问异常（取不到连接、超时等）统一 503，文案「任务队列不可用」；其它未预期异常仍是 500，不伪装成可重试。

**状态机本轮只写一步**：`pending → claimed`。`expired` / `succeeded` / `failed` 不由本轮产生，租约到期也不自动重投。

## 测试决策

**唯一 seam 是 HTTP 集成测试**：真实 controller + 真实 Flyway + Testcontainers 真实 MySQL，不 mock 任何组件。并发正确性只有跨连接、跨请求才能验证，因此不写 service 或 mapper 单测——那是假 seam。

- 单 worker 单任务：200，信封五键齐全，`lease_seconds` 为 60；库里该行变 `claimed` 且三个归属列非空，租约时长与 `claimed_at` 对得上。
- 多 worker 单任务：N 个 worker 同时领同一条，恰好一个 200，其余 204，库里只有一行 `claimed`。
- 多 worker 多任务：N 条任务 N 个 worker 并发，恰好 N 个 200、`task_id` 互不重复、没有残留 `pending`，且最早入队的那条一定在 200 之列（FIFO 的意图，不断言具体哪个 worker 拿到）。
- 执行器匹配：worker 只声明队列里不存在的执行器时，短轮询立刻 204，不误领。
- 长轮询命中：先起一个 30 秒的 claim，随后另一个连接插入一条匹配任务，该请求在扫描周期内转为 200。
- 长轮询超时：空队列、`wait_seconds = 1`，约 1 秒后 204，且确实发生了等待（不是立刻返回）。
- 校验反例：缺字段、空与非法执行器、`wait_seconds` 越界、未知字段都 400 且立即返回；错误体内不含信封字段。

**不测**：mapper SQL 与 service 单测、5 秒周期是否可调、客户端中断后的行为、真实 worker 进程（`MyCode`）联调、租约到期与续租、complete 链路。

## 不在范围

- heartbeat / complete 与租约到期后的 expired 标记、自动重投。
- 判分任务（`swebench_judge`）的入队；枚举与匹配已支持，但队列里没有这类数据。
- 前端页面。
- 挂起请求的限流与保护：单请求上限 60 秒，同时挂起数量不受控，靠 Tomcat 线程承接。
- worker 注册端点：能力随每次 claim 上报，平台不缓存。

## 补充说明

已知限制（只此一处）：

- 5 秒扫描周期硬编码，测试与压测只能真实等待，调快需要改代码。
- 空转查询随挂起请求数增长：`wait_seconds = 30` 的单个请求会打到数据库 7 次。
- 挂起请求不感知客户端断开，会跑满整个期限才释放线程。
- `SKIP LOCKED` 绑死 MySQL 8.0+ 且必须走 InnoDB 行锁，换存储时这段领取逻辑不可移植。

兼容性：worker 现有客户端不发 `wait_seconds`，因此默认 30 秒生效；其 HTTP 读超时为「挂起时长 + 5 秒」，与本轮上限 60 秒不冲突。契约与示例文件不需要改动。

术语见 `GLOSSARY.md` 的「领取」「长轮询」「待领取队列」「租约」；取舍记录见 `docs/adr/0006-claim-row-lock-and-inline-polling.md`。
