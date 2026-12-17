# 02: 载荷固定为完整实例记录

**要构建什么：** 平台的下发载荷与 SWE-bench 原始实例记录对齐：生成载荷为 16 个字段（补上 `repo`、`version`、`log_parser`、`eval_type`、`base_commit`、`environment_setup_commit`、`created_at`、`difficulty`、`hints_text`，删掉数据集里不存在的 `test_files`），判分载荷为这 16 个字段加 `model_patch`。两份载荷的严格校验器按新白名单工作，未知字段一律拒绝（标准答案补丁 `patch`、生成载荷里出现 `model_patch` 都会被拒）。

**阻塞于：** 无（可立即开始）

**状态：** ready-for-agent

- [ ] 生成载荷校验器：16 字段必填、类型正确、拒绝未知字段；`instance_id` 格式约束保留、其余非空字符串字段（`image` / `problem_statement` / `eval_script` / `repo` / `version` / `log_parser` / `eval_type` / `base_commit` / `environment_setup_commit` / `created_at`）必须非空
- [ ] `test_patch`、`hints_text`、`difficulty` 允许空串；`FAIL_TO_PASS`、`PASS_TO_PASS` 允许空数组，数组元素必须是非空字符串
- [ ] 判分载荷校验器：17 字段必填、拒绝未知字段，`model_patch` 是字符串（允许空串）
- [ ] 生成载荷里出现 `patch` 或 `model_patch` → 400；判分载荷缺 `model_patch` 或类型不对 → 400
- [ ] 既有任务创建、领取、提交与自动入队判分相关的测试夹具同步到 16 / 17 字段，既有行为断言不变
- [ ] 载荷形状仍按执行器分为两份定义，不把 `model_patch` 做成生成载荷的可选字段
