# Spec: 任务创建与待领取队列

## 问题

管理员目前只能在平台里维护 agent 配置，无法把某个 SWE-bench 实例变成一条可下发的任务。任务只存在于 contracts 的示例文件里，既没有落库，也没有管理端可查看的队列与状态。配置被任务引用后仍可被物理删除，任务会失去可解析的配置。

## 方案

管理员从已有 agent 配置出发，提交一份 SWE-bench 生成载荷，平台生成一条待领取任务并写入 MySQL 的 `task` 表；任务按创建时间排队，等待 worker 后续领取。管理端可以分页浏览任务、按编号查看详情与状态。只要任务引用了某个配置，该配置就不能被删除，删除请求返回明确的冲突错误并给出引用数量。

## 用户故事

1. 作为管理员，我想选择已有 agent 配置并提交 SWE-bench 实例载荷，以便把该实例加入待领取队列。
2. 作为管理员，我想分页浏览任务列表并看到每条任务的状态，以便知道队列里有什么、哪些还没被领取。
3. 作为管理员，我想按任务编号查看完整载荷与时间戳，以便核对下发给 worker 的内容。
4. 作为管理员，我想在删除被任务引用的配置时看到明确的冲突错误与引用数量，以便知道为什么删不掉。
5. 作为管理员，我想在配置没有被任何任务引用时仍能正常删除它，以便清理废弃配置。

## 实现决策

**旧语义**：agent 配置的新增、列表、详情与 worker 视图保持不变；只改删除路径，增加引用保护。

**表与队列**：新增 `task` 表，七列：`task_id`（`CHAR(36)` 主键，服务端生成带连字符 UUID）、`agent_config_id`（`CHAR(36)` 必填）、`executor`（`VARCHAR(32)` 必填）、`payload`（MySQL `JSON` 必填）、`status`（`VARCHAR(32)` 默认 `pending`）、`created_at` / `updated_at`（`DATETIME(3)`，数据库生成，`updated_at` 自动更新）。不预置 `worker_id`、`lease_seconds`、`lease_expires_at` 或结果字段；这些属于 claim/complete 轮，届时另加迁移。`status = 'pending'` 的行就是待领取队列，不引入独立队列表；claim 轮按 `created_at` 升序取最老一条，本轮管理端列表按 `created_at` 降序。同一实例允许重复入队，不设唯一约束。

**状态与执行器**：`status` 取 `pending` / `claimed` / `succeeded` / `failed` / `expired`，本轮创建只产生 `pending`；`executor` 本轮固定 `swebench_generate`，枚举预留 `swebench_judge`。数据库对两列加 CHECK，`agent_config_id` 加 `ON DELETE RESTRICT` 外键，队列索引 `(status, executor, created_at)`，列表索引 `created_at`。

**创建**：`POST /api/admin/tasks`，请求体只有 `agent_config_id` 与 `payload`；其余字段（含 `executor`、`task_id`、`status`、`lease_seconds`）宽松忽略，与配置新增接口一致。成功返回 201 与完整任务管理视图；引用的配置不存在返回 404「agent 配置不存在」；不做幂等，重复提交产生多条任务。

**载荷校验**：入库前严格校验，规则对齐任务信封契约的 `swebench_payload`：八个字段必填且类型正确；`instance_id` 匹配 `^[A-Za-z0-9_.-]+__[A-Za-z0-9_.-]+-[0-9]+$`；未知字段（含 gold `patch`）拒绝；`test_patch` 允许空串，`test_files` 允许空数组；`FAIL_TO_PASS` / `PASS_TO_PASS` 允许空数组，元素必须非空字符串。失败返回 400，文案按字段给出。通过后原样存入 `payload` 列，不裁剪键；用后端手写校验器，不引入 JSON Schema 依赖，理由见 ADR 0004。

**查询**：`GET /api/admin/tasks?page&size` 返回包装分页结果，默认 `page=1`、`size=20`、上限 100，越界夹紧，按 `created_at` 倒序；列表项只有 `task_id`、`agent_config_id`、`executor`、`status`、`created_at`、`updated_at`，不含 `payload`，也不含 `agent_config_name`。`GET /api/admin/tasks/{task_id}` 返回同一形状加 `payload`；不存在返回 404。列表只提供分页，不提供状态/配置/执行器过滤。

**删除保护**：删除配置前统计 `task` 中引用该配置的行数 N；N > 0 时返回 409，包装体 `code=409`，文案「agent 配置已被 N 个任务引用，禁止删除」。服务层先查，数据库外键兜底；并发撞车时捕获外键异常并同样返回 409。N = 0 时维持现有物理删除；配置不存在仍返回 404；无论任务状态如何都阻止删除，理由见 ADR 0005。

**响应形状**：管理端任务接口沿用 `ApiResult` 包装，错误也包装；任务管理视图与任务信封是两个形状，不要合并。

## 测试决策

**主 seam：HTTP 集成测试，真实 MySQL + 真实 Flyway + 真实 controller**。沿用现有 Testcontainers 配置，不 mock 任何组件。断言意图：

- 表结构：七列、主键、外键、队列/列表索引、两列的 CHECK 都在；直接 SQL 删除被引用的配置失败，证明外键兜底生效。
- 创建：用现有 `astropy-12907` 任务信封示例的 `payload` 建任务，返回 201，编号是 UUID，状态为待领取，执行器为生成器，时间戳由服务端生成，载荷键与示例一致。
- 校验反例：缺字段、未知字段（含 gold `patch`）、类型错误、`instance_id` 格式错误都返回 400 包装体；`test_patch` 空串与 `test_files` 空数组被接受。
- 配置不存在：创建返回 404，且不落行。
- 列表：分页默认值与夹紧；列表只出元数据，详情才出载荷；按创建时间倒序；重复实例允许入库并出现多条。
- 详情：存在时含载荷，不存在时 404。
- 删除保护：有任务引用时冲突、包装体失败态、文案含引用数；无任务引用时删除仍成功且行消失；重复删除/不存在仍 404；删除后 worker 视图 404。

**次 seam：CI compose 冒烟**。在现有冒烟里增加：建配置 → 建任务 → 列表可见 → 详情可取 → 删配置得冲突 → 另建无任务配置并删除成功。最后 `down -v` 清库。

**不测**：Service 单测、payload 校验器单测、Mapper SQL、mock；claim 的 FIFO 顺序（本轮无 claim）；并发创建与删除的竞态（外键的存在已用直接 SQL 删除失败覆盖）；任务取消/删除；前端。

## 不在范围

- worker 的 claim / heartbeat / complete。
- 前端页面。
- 任务取消、删除、重试、重新入队。
- 判分任务与 `swebench_judge` 载荷。
- 列表过滤、配置名 join、鉴权与租户隔离。

## 补充说明

- 术语见 [GLOSSARY.md](/home/lyd/code/AgentLab/GLOSSARY.md)：任务、任务记录、任务信封、待领取队列、任务状态、任务管理视图、配置删除保护。
- 取舍见 [ADR 0004](/home/lyd/code/AgentLab/docs/adr/0004-task-payload-strict-validation.md)（载荷严格校验）与 [ADR 0005](/home/lyd/code/AgentLab/docs/adr/0005-agent-config-delete-protection.md)（配置删除保护）；测试数据见 [astropy-12907.json](/home/lyd/code/AgentLab/contracts/examples/task-envelope/astropy-12907.json)。
- 已知限制：严格校验的规则与任务信封契约是两份，契约变更时后端要同步改；`payload` JSON 列无法按 `instance_id` 建普通索引；本轮没有 claim，所以 `claimed` / `succeeded` / `failed` / `expired` 实际不会出现。
- README 在实现时补管理端任务接口表、`task` 表与迁移说明；`contracts/openapi.yaml` 仍只描述 worker API，不改；示例文件不改。
