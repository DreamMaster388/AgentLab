# Spec: 任务完成（complete）与结果查询

本轮取代 `docs/sdlc/feat/task-lease/spec.md` 里「complete 端点不在本轮范围」的部分；任务信封、capability、心跳与过期回收的协议继续有效，见 `contracts/openapi.yaml`、`contracts/schemas/task-result.schema.json`。术语见 `GLOSSARY.md`，取舍见 `docs/adr/0008-complete-result-table-and-idempotency.md`。

## 问题

worker 执行完手里只有租约、没有交回结果的入口：补丁与指标无处可放，平台只知道任务被领走，看不出成功还是失败、跑了多少步花了多少钱；租约到期后结果被白白丢掉。管理端也只能看到 `claimed` 停在那里，拿不到任何执行产出。

## 方案

worker 在租约内调用 `POST /api/tasks/{task_id}/complete` 交回结果，平台按任务归属与租约判定后，把任务状态落成 `succeeded` / `failed`，并把补丁与指标存进独立的 `task_result` 表。重复提交不会覆盖第一次结果；过期、非本人、实例编号不符各自被拒且不落库。管理端新增一条结果查询，能看到已完成的执行产出。

## 用户故事

1. 作为 worker 运维者，我想在租约内交回补丁与执行指标，以便结果不随租约到期而丢失。
2. 作为 worker 运维者，我想执行失败也能走同一个端点交回错误信息，以便平台留痕而不是靠泄漏的租约。
3. 作为 worker 运维者，我想在重复提交、网络重试或服务重启后重发时仍然拿到 200，以便重试不会把结果改坏。
4. 作为 worker 运维者，我想在任务已过期或已被别人处理时收到明确的 409 / 410，以便停止重试并丢弃本地结果。
5. 作为平台维护者，我想让并发的提交与过期扫描只产生一个终态，以便状态与结果互相矛盾的行不会出现。
6. 作为管理员，我想查看某条任务的结果视图，以便判断某次执行产出了什么补丁、失败原因是什么。

## 实现决策

**请求与响应**：请求体即 `task-result.schema.json`（严格校验，未知字段 400），响应 200 只有 `{accepted: true}`，重复提交也是同一个形状、不额外加字段。`status=ok` 时 `error` 必须为空串、`error` 时非空，平台靠这条联动区分「空补丁」与「执行失败」。

**判定顺序固定**（请求体校验 400 最先）：

1. 任务不存在 → 404。
2. 状态不是 `claimed`（含 `pending` / `expired` / `succeeded` / `failed`）→ 410，不看 `worker_id`。`pending` 也走 410 而不是 409：它本来就没有归属者，不是「别人的任务」。
3. 仍 `claimed` 但租约已到期 → 410，并在同一条条件 UPDATE 里把该行惰性刷成 `expired`（保留归属三列、不写结果）。
4. `worker_id` 不一致 → 409。
5. `instance_id` 与 `task.payload.instance_id` 不一致 → 409。放在归属之后，避免非本人请求探出 payload。
6. 已完成且 `worker_id` 一致 → 200，库里任何行都不变（连 `task.updated_at` 都不刷），也不比对请求体内容。幂等只依赖数据库里的状态与 `worker_id`，因此服务重启后成立。
7. 首次提交：`ok` → `succeeded`、`error` → `failed`，插入结果行，`completed_at` 用数据库时钟 `NOW(3)`。

**落库**：结果存独立的 `task_result` 表，主键 `task_id` 同时外键关联 `task`（`ON DELETE RESTRICT`，与配置外键同一策略）。列是请求体七字段加 `completed_at`：`model_patch` 用 `MEDIUMTEXT`、不设应用层长度上限；`error` 在 `ok` 时存 `NULL`（不存空串）；`total_cost` 用 `DECIMAL(12,4)`、`duration_seconds` 用 `DOUBLE`、`steps` 用 `INT`、`tokens` 用 `BIGINT`。**不存 `status`**（成功/失败由 `task.status` 承载）、**不存 `worker_id`**（归属只留在 `task` 行）。

**归属三列保留**：`succeeded` / `failed` 的行仍保留 `worker_id` / `claimed_at` / `lease_expires_at`，CHECK 放宽为「`claimed` / `expired` / `succeeded` / `failed` 三列非空，`pending` 三列全空」。幂等与 409 判定只读 `task` 行，不另存一份归属。代价是「归属列非空 ⇔ claimed」不再成立，读归属列必须同时看状态。

**并发与失败**：与心跳同形态——单事务里 `SELECT ... FOR UPDATE` 锁住 `task` 行，判定与「改状态 + 插入结果」同一事务提交。死锁（1213）重试 3 次，耗尽或任意数据库异常一律整个事务回滚并返回 503「任务队列不可用」，不留下半条记录。与过期扫描器在同一条行锁上串行化，终态唯一。

**管理端结果查询**：新增 `GET /api/admin/tasks/{task_id}/result`，响应包 `ApiResult`，数据只含 `task_result` 的九个字段（含 `completed_at`）。任务不存在、或任务存在但尚未完成（`pending` / `claimed` / `expired`）一律 404「任务结果不存在」。不并入任务管理视图：详情不应给每条任务都背上一段 `MEDIUMTEXT` 补丁。

**契约**：`contracts/openapi.yaml` 的 complete 响应补 503、409 描述补 `instance_id` 不匹配，并新增管理端结果查询路径（声明为包装体端点，与现有 worker 端点区分）；契约文件与示例不改。

## 测试决策

三个 seam，全走真实 MySQL（Testcontainers）与真实 Flyway，不 mock 组件：HTTP 集成测试、数据库层测试、扫描器组件方法直调。

- **HTTP 集成测试（唯一的行为 seam）**：成功提交落 `succeeded` 且结果可查；失败提交落 `failed` 且错误文本可查、`ok` 提交的 `error` 在库里为 `NULL`；400 覆盖未知字段、`status`/`error` 联动不成立、`instance_id` 格式非法；404；410 覆盖「已过期」「已 `succeeded`」「已 `expired`」「仍是 `pending`」与「仍 `claimed` 但租约到期」（最后一种断言行被刷成 `expired` 且没有结果行）；409 覆盖「其他 worker 提交未过期任务」「`instance_id` 不符」「其他 worker 提交已完成任务」；同 worker 重复提交 200 且库里结果行与 `task.updated_at` 都不变（再查一次结果确认是第一次那份）；并发多个 complete 只有一个成功、结果行仅一条、终态与结果一致；写入失败时整个事务回滚（任务状态未变、无结果行）并返回 503。
- **数据库层测试**：V5 之后 `task_result` 的主键、外键 `ON DELETE RESTRICT`、列类型与「`error` 可为 `NULL`」；放宽后的归属 CHECK：四个终态/在途状态要求三列非空，`pending` 带归属被拒。
- **扫描器直调（复用现有 `sweepOnce()`）**：针对「complete 与过期扫描竞争」，断言两条路径无论谁先执行，终态都唯一且与结果表是否存在的对应关系一致（终态 `succeeded`/`failed` 必有结果行，终态 `expired` 必无结果行）。
- **管理端结果查询**：走 HTTP 集成测试，断言包装体形状、九字段与 404（任务不存在、任务未完成两类）。

**不测**：定时周期与调度器线程本身；`MyCode` worker 联调；mapper / service / validator 单测；多实例并发扫描；`MEDIUMTEXT` 长度上限（不设应用层限制，超限属于存储层错误）。

## 不在范围

- 租约到期自动重投、重投次数上限与退避。
- 生成成功后自动入队判分任务（`CompleteResponse.judge_task_id` 仍不会出现）。
- 结果的人工修正、删除或重跑；任务取消端点。
- 管理端页面与结果列表/汇总统计（只加单条结果查询）。
- 修改 `MyCode` 的 worker 代码。

## 补充说明

V5 迁移新增 `task_result` 表并放宽 `chk_task_claim_ownership`；迁移只追加，不改已执行脚本。幂等不比对内容，同 worker 重发不同内容仍返回 200 且保留第一次结果——这是有意选择（避免为「重试内容漂移」引入第二套判定）。「归属列非空 ⇒ 已领」的不变量本轮起彻底失效，读归属列须同时看 `status`。
