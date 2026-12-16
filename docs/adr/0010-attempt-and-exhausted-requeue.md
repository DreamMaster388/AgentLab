# 0010 过期任务凭 attempt 重新入队，耗尽落 exhausted，领取不定序

- 状态：已接受（2026-12-16）

`task` 表新增 `attempt` 列，`expired` 重新变成可领取状态，尝试耗尽落新终态 `exhausted`。这几条一起定死。

**`attempt` 是每任务独立的领取计数器，硬编码上限 3，不保留逐次历史。** 列名与协议字段统一叫 `attempt`（需求口头的 `attempt_id` 不用）；任务创建并入库时是 0，每次 claim 加一，重领时覆盖 `worker_id` / `claimed_at` / `lease_expires_at`。选计数不选「新增 attempt 历史表」是因为本轮只关心「还能领几次」与「哪个执行是当前的」，历史留档会多一张表、多一次写入而没有消费者；代价是重领后旧那次尝试的归属不可查，排查只能靠日志。上界硬编码（同长轮询扫描周期 5s、回收器周期 5s）而不是做成配置项：做成配置项就会在上线后被调低，造出「已超限但仍在可领取队列」的遗留行，需要额外一条清理规则去收尾；写死 3 之后数据库 CHECK 能把「状态 ⇔ attempt」卡死——`pending` ⇔ 0、`claimed`/`succeeded`/`failed` 要求 1..3、`expired` 要求 1..2、`exhausted` 要求 3——不合法的行进不去，应用侧就不必再判「超限还能不能领」。

**`attempt = 3` 的租约到期直接落 `exhausted`，`expired` 永不含 3。** 到期回收的那条条件 UPDATE 用 `CASE WHEN attempt >= 3 THEN 'exhausted' ELSE 'expired' END` 一步决定，不先写 `expired` 再转 `exhausted`。选一步定死是因为「已耗尽却仍可领」的窗口即使只有 5 秒也会让一个 worker 领到第 4 次执行；代价是回收 SQL 多一个 `CASE`，并且 CHECK 必须把 `expired` 的上界收在 2。需求表里「claimed / attempt 3 / 已过期 → 回收后 failed」是一处笔误：`failed` 只由 worker 提交 `status = error` 写入，若把耗尽也写 `failed`，迟到的 complete 会撞上「已完成且同 worker → 幂等 200」，worker 会以为结果已收下、而库里其实没有任何结果行。

**`attempt` 进唯一性判定：小于当前 410、大于当前 409「执行编号冲突」、相等才比归属。** heartbeat 与 complete 的请求体各新增必填的 `attempt`（整数、≥1，缺失或非法 400）。判定顺序把 `attempt` 放在 `worker_id` 之前：`attempt` 不等意味着「请求属于另一次领取」，与归属无关；小于当前是「已失效的执行」（新 attempt 已被授予，旧结果必须丢弃、不能生效）；大于当前只可能是客户端 bug 或伪造，报 409 而不是 410，因为任务仍然活着、重试或升级 worker 才有意义。`succeeded`/`failed` 的幂等 200 也要求 `attempt` 等于当前，否则「上一次失败的 worker 重发」会被当成幂等成功。这样验收里的三条不变量（一次成功领取对应唯一 attempt；只有当前 attempt 的合法持有者能续租与首次提交；失效 attempt 永不复活）都由「`attempt` 参与每条写路径的条件判定」直接推出。代价是 409 有了两种文案（「任务不属于该 worker」/「执行编号冲突」），worker 与测试要按文案区分；`MyCode` 的 worker 也必须同步回传 `attempt`，否则所有 heartbeat 与 complete 都会 400。

**领取不定序，队列索引收窄成 `(status, executor)`。** 原本 `status = 'pending'` 时，`(status, executor, created_at)` 同时满足「筛状态」与「按创建时间定序」；`expired` 也变成可领取之后，跨两种状态的 `ORDER BY created_at` 必然引入排序，而 `Using index`（覆盖索引扫描）是 `FOR UPDATE SKIP LOCKED` 能真正跳过被锁行的前提——一旦退化成回表 + filesort，并发领取会塌成每轮只有一个成功。选「不定序」而不是「加一个可否领取生成列」或「加 `requeued_at` 时间列」：本轮没有任何消费者要求 FIFO，去掉 `ORDER BY` 与时间列之后索引变窄、执行计划确定、也能容纳「同一 worker 重领自己那条」。代价是 GLOSSARY 里「全局 FIFO」的说法作废，队列的取件顺序对调用方不再有保证，测试不能断言「先创建的先被领到」。

**迁移直接清空 `task` 与 `task_result`。** 历史行没有 `attempt`，回填任何一个值都是编造（`claimed` 的行无法知道是第几次）；按 `AGENTS.md`「不为过期的持久化内容作兼容」，V7 删掉历史行再建新 CHECK。代价是开发环境升级即丢数据。
