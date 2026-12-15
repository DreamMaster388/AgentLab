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
| POST | `/api/tasks/{task_id}/complete` | `task-result.schema.json` | 200 + `{accepted}` |
| GET | `/api/admin/tasks/{task_id}/result` | — | 200 + 管理端包装体，`data` 为结果视图九字段；任务不存在或未完成 404「任务结果不存在」 |
| GET | `/api/agent-configs/{agent_config_id}` | — | 200 + `agent-config.schema.json` |

错误统一为 `{"detail": "<message>"}`：404 任务或配置不存在、409 任务不属于该 worker、410 租约失效、400 请求体不合法。

## 约定

- 字段命名统一 **snake_case**。
- 任务端点**不使用**后端内部的 `{code, message, data}` 包装，成功响应 body 就是 schema 对象本身。worker 侧现有客户端按顶层对象解析，包装一层就会解析失败。
- 一个任务 = 一个 SWE-bench 实例。`task_id` 是平台生成的 UUID，`instance_id` 只在 `payload` 里，两者不可互相推导。
- 信封自包含：worker 拿到信封即可执行，不需回查平台。`agent_config_id` 需要解析时走 `/api/agent-configs/{id}`。
- `status` 只有一处来源，就在 complete 请求体顶层。请求体即结果，不再套 `result` 子对象。
- 时间不进协议，租约与等待时长一律用秒数。

## 与 worker 现有实现的差异（本轮为纯协议交付，代码未改）

现有 `MyCode/worker/` 有三处需按本规范调整：

1. `protocol.py` 的 `CompleteRequest` 目前是 `{worker_id, status, result}` 三层嵌套，需改为单层：`{worker_id, status, instance_id, model_patch, error, steps, tokens, total_cost, duration_seconds}`。
2. `client.py` 的 `complete()` 需要把执行器返回的 record 字段拍平后提交，而不是塞进 `result`。
3. `runtime.py` 里 `result["status"]` 与提交时的 `status` 是两份数据，需收敛为一份（以执行器产出为准，只写入请求体顶层）。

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

脚本正向校验 `examples/` 下每个示例，另跑一组反向用例，确认 `status` 与 `error` 联动、未知字段拒绝、`wait_seconds` 上限、`payload` 不含 gold patch 等约束真的生效。

需要 2020-12 特有语法（`format: uuid` 强制、`$defs` 内 `$ref` 跨文件解析）时，用支持 draft 2020-12 的校验器；脚本里的 draft7 校验器不强制 `format`。

