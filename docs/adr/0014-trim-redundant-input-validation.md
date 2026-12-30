# 0014 收敛入站校验：只保留业务真正依赖的约束

- 状态：已接受（2026-12-30）

复核需求（Agent 配置管理、任务队列下发、worker 领取/续租/回传结果、平台汇总、实验展开）后，删掉三处对业务运转没有贡献的校验：

1. **不再拒绝未知字段**：claim、heartbeat、complete 请求体里的多余键一律忽略。内部 worker 协议随实现演进，多带字段不应让请求整体失败；缺少真正要用的字段仍返回 400。
2. **不再重复校验数据集载荷**：删除 `SwebenchPayloadValidator` 与 `SwebenchJudgePayloadValidator`。`dataset_instance.data` 由导入脚本按 16 字段白名单写入并剔除 gold `patch`，创建实验时直接复制这份数据、判分入队时在同一份数据上加 `model_patch` 即可；原来每次展开实验、每次生成任务完成都要再跑一遍字段/正则/未知字段校验，既重复又让新增数据字段必须先改后端。
3. **结果校验只保留业务依赖**：`swebench_generate` 的 `ok` 仍要求 `model_patch` 字符串（判分任务要用它），`swebench_judge` 的 `ok` 仍要求 `resolved` 布尔值（判分结论）；`instance_id` 不再是必填项，也不再与任务载荷比对——结果与任务的对应关系由路径里的 `task_id` 唯一确定。结果校验接口随之简化为 `validate(String status, JsonNode result)`，complete 时不再读取任务载荷。

仍保留的校验都是运行所需或防 500 的边界：请求体必须是 JSON 对象、协议字段缺失/类型错误、`worker_id` 不超过列宽、`attempt` 为正整数、`wait_seconds` 在 0～60、实验的必填字段与实例数量上限、分页参数夹紧、数据库外键与 CHECK。契约 schema 仍描述推荐的客户端形状，但服务端不再拒绝未知字段。
