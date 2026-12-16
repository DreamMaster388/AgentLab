# 01: 统一结果表与嵌套请求体

**要构建什么：** worker 回传结果时，请求体顶层只有 `worker_id`、`status`、`result` 三个键，执行器产出的字段收在 `result` 子对象里；平台不解释 `result` 的任何键，把它的原文存进结果表。结果表只有 `task_id`、`result`、`completed_at` 三列，所有执行器共用同一张表，旧的多列结果结构被彻底替换。管理端查结果时看到的就是这三个字段，`result` 原样回显。顶层的 `status` 仍是 `ok` / `error` 二值，仍是任务终态的唯一来源。

**阻塞于：** 无（可立即开始）

**状态：** ready-for-agent

- [ ] complete 接受 `{worker_id, status, result}`，并拒绝顶层多键或少键、`worker_id` 不是非空字符串或超过 128 字符、`status` 不是 `ok`/`error`、`result` 不是 JSON 对象的提交（400）
- [ ] 本轮不校验结果体的内容：`result` 里带任意字段、空对象、缺字段都接受，不因此返回 400
- [ ] 结果表只有三列，`task_id` 是主键且外键关联任务并 `ON DELETE RESTRICT`，`result` 是可存任意 JSON 对象的 JSON 列，`completed_at` 是平台接收时间
- [ ] 提交成功后任务终态正确（`ok` → `succeeded`，`error` → `failed`），管理端结果查询返回恰好 `task_id`、`result`、`completed_at` 三个字段，且 `result` 与被接受的结果体等价
- [ ] 完成判定顺序不变：公共协议校验 400 → 404 → 非 `claimed` 410 → 租约到期 410 并惰性刷成 `expired` → 已完成且同 `worker_id` 200 短路不修改库 → 其他 `worker_id` 409；旧的服务内 `instance_id` 不符 409 分支已移除
- [ ] 锁行事务、死锁重试耗尽与数据库异常整个事务回滚 503 的语义不变；已有 HTTP 集成测试与数据库迁移测试按新形状更新并通过
