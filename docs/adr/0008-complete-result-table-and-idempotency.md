# 0008 独立 task_result 表、保留归属、按 worker_id 幂等

- 状态：已接受（2026-12-15）；「结果表按请求体七字段建列」与「`instance_id` 不符由服务判 409」已被 ADR 0009 取代（现在表只有 `task_id` / `result` / `completed_at` 三列，`instance_id` 由 `swebench_generate` 的结果校验器判 400），其余条款继续有效

`POST /api/tasks/{task_id}/complete` 的落库形态与判定语义一次定死四条。

**结果单独落 `task_result` 表，主键 `task_id` 兼外键。** 表列是请求体七字段（`instance_id`、`model_patch`、`error`、`steps`、`tokens`、`total_cost`、`duration_seconds`）加平台接收时间 `completed_at`；不存 `status`（成功/失败由 `task.status` 的 `succeeded`/`failed` 承载），不存 `worker_id`（归属只在 `task` 行），`ok` 时的空串 `error` 落成 `NULL`。选独立表而不是往 `task` 加宽列，是因为补丁是 `MEDIUMTEXT` 且只有终态任务才有值，混进 `task` 会让队列索引与行宽都为低频大字段买单；外键 `fk_task_result_task ON DELETE RESTRICT` 与 `fk_task_agent_config` 同一策略。代价是管理端查结果要多一次 join/二次查询，收益是「有没有结果」等价于「`task_result` 有没有行」，可查询性一眼可见。

**`succeeded`/`failed` 保留归属三列，V5 放宽 CHECK。** 与 `expired` 同理：完成后要判「同一 worker 的重复提交 → 200 不修改」与「其他 worker → 409」，只能读 `task.worker_id`；若按 V4 的要求清空三列，幂等判定就得多存一份 `worker_id` 到结果表，或额外查历史，两种都把单一真相拆开。放宽后 `claimed`/`expired`/`succeeded`/`failed` 均要求三列非空，`pending` 仍要求全空。代价是「归属列非空 ⇔ claimed」这条不变量彻底失效，读归属列必须同时看 `status`。

**判定顺序：请求体校验 → 404 → 非 `claimed` 410 → 过期 410（顺手惰性 `expired`）→ 归属 409 → `instance_id` 不符 409 → 已完成且同 worker 200 不动库。** 与心跳同一条「过期优先于归属」；`instance_id` 校验放在归属之后，避免非本人请求探出 payload 内容。已完成任务对同 worker 的任何重复提交（不比对请求体内容）返回同一个 `{accepted: true}` 且不改任何行（连 `task.updated_at` 都不刷），幂等只依赖数据库状态，服务重启后成立。`pending` 任务走 410 而不是 409，是与「非 `claimed` 即 410」保持一致：`pending` 的行本来就没有归属者，不是「别人的任务」。

**并发与失败：与心跳同一形态。** 单事务 `SELECT ... FOR UPDATE` 锁住 `task` 行，判定与「改状态 + 插结果」在同一事务提交；死锁（1213）重试 3 次耗尽、或任意数据库异常，整个事务回滚并翻译成 503「任务队列不可用」。与过期扫描器（单条条件 UPDATE 改同一行）在同一条 `task` 行锁上串行化，终态唯一；多个并发 complete 同理只有一个事务能把 `claimed` 翻成终态并插行，`task_result` 的主键是第二道兜底。选锁行而不是只靠主键冲突兜底，是因为后者在冲突后要重读并重判状态，路径分叉更多，而这里与心跳共享同样的代码形态更不易写错。

这四条影响已对外协议（`pending` 提交也 410、`instance_id` 不符 409）、已落库约束（V5 放宽 CHECK 与新增外键）与管理端新增的结果查询端点，回退都要同时改迁移、契约与消费者，因此留档。
