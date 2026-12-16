# AgentLab Worker 接口契约

平台（`backend`）与 Worker（`MyCode`）之间的接口规范。本轮目标是把**基本链路**定死：平台下发一个 SWE-bench 实例任务 → worker 领取 → 容器内执行 → 交回补丁与核心指标。

## 文件

| 文件 | 内容 |
| --- | --- |
| `schemas/capability.schema.json` | worker 能力声明，即 `POST /api/tasks/claim` 请求体 |
| `schemas/task-envelope.schema.json` | 任务信封，即 claim 命中时的 200 响应体 |
| `schemas/task-result.schema.json` | 执行结果，即 `POST /api/tasks/{task_id}/complete` 请求体 |
| `schemas/agent-config.schema.json` | agent 配置，即 `GET /api/agent-configs/{id}` 响应体 |
| `openapi.yaml` | 四个端点、错误码与通用错误体 |
| `examples/` | 每个端点一份可直接贴进 curl 的真实示例 |

## 端点

| 方法 | 路径 | 请求体 | 成功响应 |
| --- | --- | --- | --- |
| POST | `/api/tasks/claim` | `capability.schema.json` | 200 + `task-envelope.schema.json`；无任务 204 |
| POST | `/api/tasks/{task_id}/heartbeat` | `{worker_id}` | 200 + `{lease_seconds}` |
| POST | `/api/tasks/{task_id}/complete` | `task-result.schema.json`（顶层 `{worker_id, status, result}`） | 200 + `{accepted}` |
| GET | `/api/admin/tasks/{task_id}/result` | — | 200 + 管理端包装体，`data` 为结果视图三字段（`task_id` / `result` / `completed_at`）；任务不存在或未完成 404「任务结果不存在」 |
| GET | `/api/agent-configs/{agent_config_id}` | — | 200 + `agent-config.schema.json` |

错误统一为 `{"detail": "<message>"}`：404 任务或配置不存在、409 任务不属于该 worker、410 租约失效、400 请求体不合法或被结果校验器拒绝、500 该执行器没有结果校验器（平台缺陷）、503 平台暂不可用。

## 约定

- 字段命名统一 **snake_case**。
- 任务端点**不使用**后端内部的 `{code, message, data}` 包装，成功响应 body 就是 schema 对象本身。worker 侧现有客户端按顶层对象解析，包装一层就会解析失败。
- 一个任务 = 一个 SWE-bench 实例。`task_id` 是平台生成的 UUID，`instance_id` 只在 `payload` 里，两者不可互相推导。
- 信封自包含：worker 拿到信封即可执行，不需回查平台。`agent_config_id` 需要解析时走 `/api/agent-configs/{id}`。
- `status` 只有一处来源，就在 complete 请求体顶层；`ok` 落任务终态 `succeeded`、`error` 落 `failed`。
- 执行器产出的字段全部收在 complete 请求体的 `result` 子对象里。平台不列举、不校验、不裁剪其中的键：协议层只要求 `result` 是 JSON 对象，具体字段由该任务执行器的「结果校验器」决定（本轮只有 `swebench_generate`，它只要求 `result.instance_id` 非空且等于任务载荷里的那个）。结果落库时原样存入 `result` 列（数据库 JSON 类型，读回时键顺序与空白可能被规范化）。
- 时间不进协议，租约与等待时长一律用秒数。

## 与 worker 现有实现的差异

本轮起 complete 请求体重新嵌套 `result`（顶层 `{worker_id, status, result}`）：执行器返回的 record 直接放进 `result`，不需要再拍平；`worker_id` 与 `status` 仍在顶层，`result["status"]` 与顶层 `status` 是两份数据这一点仍需收敛为一份。

`claim` / `heartbeat` 的请求格式与现有实现一致，无需改动。

## 本轮范围之外

- **产物上传**：原始设计里预留了 `examples/artifacts/`，本轮取消。结果只内联 `model_patch` 与核心指标，不上传文件。
- **判分链路**：`swebench_judge` 已在执行器枚举与 `FAIL_TO_PASS` / `PASS_TO_PASS` 字段中预留，但不定义自动入队规则，`CompleteResponse.judge_task_id` 本轮不会出现。
- **租约重投**：租约到期后任务标记 expired，本轮不自动重新入队。
- **协议版本协商**：不设 `protocol_version`，只有一个实现。
- **资源标签匹配**：capability 不声明 CPU/GPU/磁盘等资源维度，平台按 `executors` 匹配。

## 校验

```bash
/usr/bin/python3 contracts/validate.py
```

脚本正向校验 `examples/` 下每个示例，另跑一组反向用例，确认 `result` 必须是对象、顶层未知字段拒绝、`wait_seconds` 上限、`payload` 不含 gold patch 等约束真的生效。

需要 2020-12 特有语法（`format: uuid` 强制、`$defs` 内 `$ref` 跨文件解析）时，用支持 draft 2020-12 的校验器；脚本里的 draft7 校验器不强制 `format`。

