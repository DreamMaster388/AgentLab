# 05: 契约与示例按最新实现对齐

**要构建什么：** `contracts` 下的 schema 与示例重新与实现一致：任务信封的配置编号允许为空、载荷形状按执行器分成生成与判分两份（判分那份多一个 `model_patch`）、complete 响应带上判分任务编号；同时把早就落在实现后面的部分一并补上（信封里的尝试编号、管理端任务视图与结果视图、任务状态的新取值）。示例新增一条判分任务信封示例，`contracts/validate.py` 的正反向用例覆盖本轮新增约束并能一次跑通。

**阻塞于：** 04: 判分任务可被领取与提交

**状态：** ready-for-agent

- [ ] 信封 schema：`agent_config_id` 仍必填但允许 `null`；载荷按执行器分流为两份定义（判分那份 = 生成八字段 + 必填且可为空串的 `model_patch`），载荷里不出现 `source_task_id`
- [ ] complete 响应 schema：`judge_task_id` 必填、可为 `null`（不再标注为「预留、不会出现」）
- [ ] 已经把实现落在后面的部分按当前实现补齐：信封的 `attempt`、管理端任务列表项与详情的字段（含 `attempt`、`source_task_id`）、结果视图、任务状态取值含 `exhausted`
- [ ] 示例新增一条判分任务信封示例（判分执行器、配置编号为 `null`、载荷含 `model_patch`），既有示例同步到最新形状
- [ ] `contracts/validate.py` 通过，且反向用例覆盖本轮新约束：判分载荷缺 `model_patch`、生成载荷混入 `model_patch`、判分任务信封缺 `agent_config_id` 键、响应缺 `judge_task_id`
- [ ] 契约说明文档去掉「判分不做自动入队」「`judge_task_id` 不会出现」这类已失效的表述
