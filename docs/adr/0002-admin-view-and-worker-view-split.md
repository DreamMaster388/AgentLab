# 0002 管理视图与 worker 视图分离

- 状态：已接受（2026-12-13）

同一条 agent 配置对外有两种输出形状，分别挂在两组端点上：`/api/admin/agent-configs`（增删查，返回 `agent_config_id`、`name`、`description`、`config`、时间戳，响应包 `ApiResult`，错误也包装）与 `GET /api/agent-configs/{agent_config_id}`（只返回 `agent_config_id` 与 `config` 两个字段，裸对象，错误固定 `{"detail": "..."}`）。

起因是配置表需要人类可读的 `name` / `description`，而 `contracts/schemas/agent-config.schema.json` 已经对 worker 承诺了 `additionalProperties: false`——多一个管理元数据字段，worker 侧校验就会失败。同一个响应体里既满足「管理端要元数据」又满足「worker 只认执行参数」是不可能的，只能分成两个视图。

代价是要维护两套 DTO 与两套错误形状，`@RestControllerAdvice` 需按控制器所属包（`controller/admin` / `controller/worker`）分流，而 URL 前缀与目录归属是两套并行约定，读代码时要两边对齐；收益是 worker 侧的契约、示例与客户端一行都不用改，管理端也能自由加字段而不牵动 worker。回退成本高（worker 已在跑，改字段集等于改协议），且后来者看到两条几乎同名路径必然困惑「为什么不合并」，因此留档。
