# 01: 首次提交结果（成功与失败）

**要构建什么：** worker 执行结束后用 `POST /api/tasks/{task_id}/complete` 交回结果，平台落成 `succeeded` / `failed` 并把补丁与指标写进新表 `task_result`。首张票只走「任务确实归自己领走、正在有效租约内」的正常路径：成功的提交拿到 200 与裸对象 `{accepted: true}`，任务变成 `succeeded`；失败的提交同样走这个端点（`status: "error"` + 非空 `error`），任务变成 `failed` 且错误文本可查。失败的提交不得依赖租约泄漏，所以失败也必须有这个入口。结果行的 `completed_at` 取数据库时钟；`ok` 提交里的空串 `error` 在库里存成 `NULL`。请求体不合规立刻 400；任务不存在 404。本票同时落地 `task_result` 表与放宽后的归属约束。

**阻塞于：** 无（可立即开始）。

**状态：** ready-for-agent

- [ ] 新增 `task_result` 表：主键 `task_id` 并外键关联 `task`（删除受限），列为请求体七字段加 `completed_at`；`model_patch` 为 `MEDIUMTEXT` 且平台不设应用层长度上限，`total_cost` 为 `DECIMAL(12,4)`，`duration_seconds` 为 `DOUBLE`，`steps` 为 `INT`，`tokens` 为 `BIGINT`，`error` 可空。
- [ ] 结果表不存 `status` 列、不存 `worker_id` 列：成功与失败由 `task.status` 承载，归属只留在 `task` 行。
- [ ] 归属约束放宽为「`claimed` / `expired` / `succeeded` / `failed` 的行归属三列全非空，`pending` 的行归属三列全空」；已完成的行保留 `worker_id` / `claimed_at` / `lease_expires_at` 原值。
- [ ] 用自己身份对一条自己领走、未过期、实例编号正确的任务提交 `status: "ok"`，返回 200 且响应体只有 `accepted: true`；库里任务变成 `succeeded`，出现一条结果行，`completed_at` 与数据库当前时间相符。
- [ ] `status: "ok"` 提交的 `error` 在库里为 `NULL`（不是空串）；补丁文本与步数、token、成本、耗时逐字段落库，与请求一致。
- [ ] 用自己身份提交 `status: "error"` + 非空 `error`，返回 200；任务变成 `failed`，结果行的 `error` 可查且与请求一致，`model_patch` 允许空串。
- [ ] 请求体缺字段、字段类型错、出现未知字段、`worker_id` 为空或超长、`status` 取值不在枚举内，一律 400 裸错误体，且不产生任何状态或结果写入。
- [ ] `status: "ok"` 却带非空 `error`、或 `status: "error"` 却带空 `error`，都返回 400，不落库。
- [ ] 对不存在的任务提交返回 404「任务不存在」，不插入任何结果行。
- [ ] 提交成功后该任务的归属列仍非空，任务管理视图与列表不受影响（不加结果字段）。
