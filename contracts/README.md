# AgentLab Worker 接口契约

平台（`backend`）与 Worker（`MyCode`）之间的接口规范。覆盖**生成链路**与**判分链路**：平台下发一个 SWE-bench 生成任务 → worker 领取 → 容器内执行 → 交回补丁与核心指标 → 实验完成后由管理端按实验触发判分 → 判分 worker 领取 → 交回 `resolved`。生成任务完成不会自动创建判分任务。

## 文件

| 文件 | 内容 |
| --- | --- |
| `schemas/capability.schema.json` | worker 能力声明，即 `POST /api/tasks/claim` 请求体 |
| `schemas/task-envelope.schema.json` | 任务信封，即 claim 命中时的 200 响应体；载荷形状按 `executor` 分流两份 `$defs` |
| `schemas/task-result.schema.json` | 执行结果，即 `POST /api/tasks/{task_id}/complete` 请求体 |
| `schemas/complete-response.schema.json` | 结果回传成功响应，即 `POST /api/tasks/{task_id}/complete` 的 200 响应体 |
| `schemas/agent-config.schema.json` | agent 配置，即 `GET /api/agent-configs/{id}` 响应体 |
| `openapi.yaml` | worker 与管理端端点、错误码与通用错误体 |
| `examples/` | 每个端点一份可直接贴进 curl 的真实示例（信封含生成与判分各一份） |

## 端点

| 方法 | 路径 | 请求体 | 成功响应 |
| --- | --- | --- | --- |
| POST | `/api/tasks/claim` | `capability.schema.json` | 200 + `task-envelope.schema.json`；无任务 204 |
| POST | `/api/tasks/{task_id}/heartbeat` | `{worker_id, attempt}` | 200 + `{lease_seconds}` |
| POST | `/api/tasks/{task_id}/complete` | `task-result.schema.json`（顶层 `{worker_id, attempt, status, result}`） | 200 + `{accepted}` |
| POST | `/api/admin/experiments` | `{name, description, agent_config_id, dataset_id, instance_count, repetitions}` | 201 + 管理端包装体，`data` 为实验管理视图（`experiment_id` / `name` / `description` / `agent_config_id` / `dataset_id` / `instance_count` / `repetitions` / `status` / `created_at` / `completed_at`）；必填字段缺失或空白、`instance_count < 1`、`repetitions < 1` 或 `instance_count` 超过数据集实际实例数 400，配置或数据集不存在 404 |
| GET | `/api/admin/experiments` | — | 200 + 管理端包装体，`data` 为分页结果（`page` / `size` / `total` / `items`），按 `created_at` 倒序，列表项为实验全部字段 |
| POST | `/api/admin/experiments/{experiment_id}/judge` | — | 200 + 管理端包装体，`data` 为 `{experiment_id, judge_task_ids}`（只含本次新建的判分任务编号，无新建时为空数组）；实验不存在 404，实验未完成 409 |
| GET | `/api/admin/tasks` | — | 200 + 管理端包装体，`data` 为分页结果（`page` / `size` / `total` / `items`），列表项含 `source_task_id`、可空的 `agent_config_id`、`dataset_id`、`instance_id`、`experiment_id`、`repetition` 与 `attempt` |
| GET | `/api/admin/tasks/{task_id}` | — | 200 + 管理端包装体，`data` 为任务详情（列表项字段加 `payload`）；不存在 404 |
| GET | `/api/admin/tasks/{task_id}/result` | — | 200 + 管理端包装体，`data` 为结果视图三字段（`task_id` / `result` / `completed_at`）；任务不存在或未完成 404「任务结果不存在」 |
| GET | `/api/admin/datasets` | — | 200 + 管理端包装体，`data` 为全部数据集的数组（不分页，按 `id` 升序，每项 `id` / `name` / `revision` / `instance_count`） |
| GET | `/api/admin/datasets/{dataset_id}/instances` | — | 200 + 管理端包装体，`data` 为分页结果，列表项只含 `id` / `dataset_id` / `instance_id`（不带 `data`）；数据集不存在 404 |
| GET | `/api/agent-configs/{agent_config_id}` | — | 200 + `agent-config.schema.json` |

错误统一为 `{"detail": "<message>"}`：404 任务或配置不存在、409 任务不属于该 worker 或执行编号冲突、410 租约失效或这次执行已过期、400 请求体不合法或被结果校验器拒绝、500 该执行器没有结果校验器（平台缺陷）、503 平台暂不可用。

## 约定

- 字段命名统一 **snake_case**。
- 任务端点**不使用**后端内部的 `{code, message, data}` 包装，成功响应 body 就是 schema 对象本身。worker 侧现有客户端按顶层对象解析，包装一层就会解析失败。
- 一个任务 = 一个 SWE-bench 实例。`task_id` 是平台生成的 UUID；`dataset_id` + `instance_id` 指向数据集实例表里的一行，载荷取自它的 `data`。payload 是写入时快照（16 字段原始样本，不含金标 `patch`），claim 不回查实例表；生成任务的载荷在创建实验时写入，判分任务在管理端触发判分时按 `(dataset_id, instance_id)` 回读数据集实例并加上来源结果中的 `model_patch`。
- 信封自包含：worker 拿到信封即可执行，不需回查平台。`agent_config_id` 需要解析时走 `/api/agent-configs/{id}`；判分任务该字段为 `null`（不读配置），键仍出现。
- `source_task_id` 是平台内部溯源字段，**不进信封**；它只出现在管理端任务视图与数据库里（判分任务指向来源生成任务，生成任务为空）。
- `status` 只有一处来源，就在 complete 请求体顶层；`ok` 落任务终态 `succeeded`、`error` 落 `failed`。
- `attempt` 是「这次执行是否仍是任务主人」的唯一凭据：claim 的信封下发它，heartbeat / complete 必须原样回传。任务每次被领取就把 `attempt` 加一，上限 3；请求 `attempt` 小于当前一律 410（旧执行，结果必须丢弃），大于当前一律 409「执行编号冲突」。
- 执行器产出的字段全部收在 complete 请求体的 `result` 子对象里。平台不列举、不裁剪其中的键：协议层只要求 `result` 是 JSON 对象，业务必需字段由该任务执行器的「结果校验器」决定——`swebench_generate` 的 `status = ok` 要求 `result.model_patch` 是字符串（可为空串）；`swebench_judge` 的 `status = ok` 要求 `result.resolved` 是布尔值。两个校验器都不要求 `instance_id`，也不与任务载荷比对，未知字段一律放行。结果落库时原样存入 `result` 列（数据库 JSON 类型，读回时键顺序与空白可能被规范化）。
- 信封与内部 `task.source_task_id` 的关系：判分任务由管理端按实验触发后，平台按来源任务的 `(dataset_id, instance_id)` 再读同一数据集实例解析的 16 字段原始样本加上来源结果中的 `model_patch`，`source_task_id` 指向它的来源生成任务；一个生成任务至多一个判分任务。
- 时间不进协议，租约与等待时长一律用秒数。

## 与 worker 现有实现的差异

`attempt` 一轮起：信封多一个 `attempt` 字段，`heartbeat` 与 `complete` 的请求体必须原样回传它。现有 worker 若不回传，所有心跳与提交都会 400（协议校验失败），因此 worker 侧必须同步改造。

`complete` 请求体顶层是 `{worker_id, attempt, status, result}`：执行器返回的 record 直接放进 `result`，不需要再拍平；`worker_id` 与 `status` 仍在顶层，`result["status"]` 与顶层 `status` 是两份数据这一点仍需收敛为一份。

`claim` 的请求格式与现有实现一致，无需改动。

## 判分触发

判分任务不由生成任务的结果回传创建。管理端在实验状态为 `completed` 后调用 `POST /api/admin/experiments/{experiment_id}/judge` 按实验触发：

- 只为该实验下 `executor = swebench_generate` 且 `status = succeeded` 的生成任务创建判分任务，包含 `model_patch` 为空字符串的任务；`failed` / `exhausted` 与判分任务自身不参与。
- 同一来源已有判分任务（无论状态）就跳过，只补建没有判分任务的来源；本轮不支持重判。
- 同一实验的选择在一个事务里串行执行；重复或并发触发时最多只有一次请求新建出任务，后到请求返回空列表。
- 判分任务为独立任务行，继承来源任务的实验与重复轮次，`agent_config_id` 为 `null`，初始为 `pending`、`attempt = 0`，载荷为数据集实例 16 字段样本加上来源结果中的 `model_patch`。
- 判分不改变实验完成态；`failed` / `exhausted` 的判分任务没有重跑入口。

## 本轮范围之外

- **产物上传**：原始设计里预留了 `examples/artifacts/`，本轮取消。结果只内联 `model_patch` 与核心指标，不上传文件。
- **重判与按任务触发**：判分只支持按已完成实验触发；不支持按任务粒度触发、重判或 `exhausted` / `failed` 判分任务的重推；一个生成任务至多一个判分任务。
- **按执行器过滤管理端列表**：管理端任务列表把生成与判分任务混排返回，不提供过滤参数。
- **耗尽后的重推**：`attempt = 3` 的租约到期落终态 `exhausted`，本轮不提供把它重置回 `pending` 的入口（`failed` 同理）。
- **协议版本协商**：不设 `protocol_version`，只有一个实现。
- **资源标签匹配**：capability 不声明 CPU/GPU/磁盘等资源维度，平台按 `executors` 匹配。

## 校验

```bash
/usr/bin/python3 contracts/validate.py
```

脚本正向校验 `examples/` 下每个示例，另跑一组反向用例，确认 `result` 必须是对象、顶层未知字段拒绝、`wait_seconds` 上限、`payload` 不含 gold patch、判分载荷必须有 `model_patch`、生成载荷不得混入 `model_patch`、判分信封仍带 `agent_config_id` 键（为 `null`）、complete 响应只含 `accepted` 等约束真的生效。

需要 2020-12 特有语法（`format: uuid` 强制、`$defs` 内 `$ref` 跨文件解析）时，用支持 draft 2020-12 的校验器；脚本里的 draft7 校验器不强制 `format`。
