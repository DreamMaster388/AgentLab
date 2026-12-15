# 术语表

本仓库（AgentLab 平台）的术语。每个词只保留一种理解；与 `MyCode` worker 仓库术语重叠时，以本表的协议含义为准。

## 任务（task）

平台持久化的一条单实例工作项，对应 `task` 表的一行：`task_id`（平台生成的 UUID）、`agent_config_id`、`executor`、`payload`、`status`、`created_at`、`updated_at`。一个任务对应一个 SWE-bench 实例，粒度为单个 `instance_id`；`instance_id` 只在 `payload` 里。

`task_id` 与 `instance_id` 不可互相推导：前者是平台侧的任务编号，后者是数据集里的实例编号。

需要强调「库里的行」而不是「下发给 worker 的形状」时，用「任务记录」；下发给 worker 的形状用「任务信封」。

避免使用：job、作业项、批次（指代单实例时）。

## 任务记录（task record）

与「任务」同义的强调说法，指 `task` 表里的一行，而不是 claim 时下发的任务信封。字段集是任务的七个固有字段（`task_id`、`agent_config_id`、`executor`、`payload`、`status`、`created_at`、`updated_at`），加上领取后写入的三个归属字段（`worker_id`、`claimed_at`、`lease_expires_at`）；不含 `lease_seconds`——那是领取时的租约参数，不是任务固有属性。

避免使用：任务实体、任务行。

## 任务信封（task envelope）

`POST /api/tasks/claim` 命中任务时返回的 200 响应体，结构由 `schemas/task-envelope.schema.json` 定义。信封由任务记录的 `task_id`、`agent_config_id`、`executor`、`payload` 加上 claim 时授予的 `lease_seconds` 组成；`lease_seconds` 不存任务表，因为它是领取时的租约参数，不是任务固有属性。信封是自包含的：worker 拿到即可执行，不需要回查平台。

避免使用：任务体、任务消息（会与消息队列的 message 混淆）。

## 待领取队列（pending queue）

`task` 表中 `status = 'pending'` 的行。claim 按 `created_at` 升序、`task_id` 升序（全局 FIFO，不按执行器分组）取最老的一条，不引入独立队列表或消息中间件。

避免使用：任务池、消息队列（会与 MQ 混淆）。

## 领取（claim）

worker 用 `POST /api/tasks/claim` 上报能力、从待领取队列里取走一条任务的完整动作：选中一条 `pending` 行、把它改成 `claimed` 并写入 `worker_id` / `claimed_at` / `lease_expires_at`，返回任务信封。选取与状态更新在同一个短事务内完成，选取语句带 `FOR UPDATE SKIP LOCKED` 且只取主键，因此并发领取时一条任务最多被分配一次。

选取只取主键、再在同一事务内按主键回读整行：一次取全列会让执行计划退化，`SKIP LOCKED` 的跳过能力随之失效。改领取 SQL 时必须保证计划显示 `Using index`。

「领取」是一次请求的结果；「待领取队列」是这些行的集合；下发出去的形状叫「任务信封」。长轮询也属于领取的一部分，它只影响「什么时候再试一次」，不影响一次领取的原子性。

避免使用：领取任务接口、抢任务（后者暗示失败方要重试，claim 的做法是跳过被锁行）。

## 长轮询（long polling）

`POST /api/tasks/claim` 在无任务时挂起请求的机制。请求内循环：先立即尝试一次领取，失败则等待固定 5s 再试，直到 `wait_seconds` 用尽返回 204；`wait_seconds = 0` 只试一次、立即返回。扫描周期硬编码 5s，不做后台扫描线程，也不做任务入队通知。

「挂起」期间不持有数据库连接，也不持有任何行锁。并发领取偶发死锁（改 `status` 会动队列索引的首列），尝试层做有界重试，重试耗尽才翻译成 503。

避免使用：轮询扫描（会与过期回收的周期扫描器混淆）、等待队列。

## 任务状态（task status）

`task.status` 的取值：`pending` / `claimed` / `succeeded` / `failed` / `expired`，与 `contracts/openapi.yaml` 的任务生命周期一致。任务创建只产生 `pending`，领取写入 `claimed`，租约到期写入 `expired`（见「过期回收」）；`succeeded` / `failed` 由 complete 轮写入，取值对应请求体 `status` 的 `ok` / `error`。成功与失败是任务级事实，不另在结果表存一份。

避免使用：任务阶段、任务结果（结果另有「执行结果」）。

## 能力（capability）

worker 上报给平台的能力声明，结构由 `schemas/capability.schema.json` 定义，即 claim 请求体本身（`worker_id` + `executors` + 可选 `wait_seconds`）。capability 不包含资源维度（CPU/GPU/磁盘），平台只按 `executors` 匹配派发。

平台按 schema 严格校验：缺 `worker_id` / `executors`、`executors` 为空或含非法执行器、`wait_seconds` 越出 `[0, 60]`、出现未知字段，一律 400，不夹紧、不忽略。`wait_seconds` 缺省 30，允许小数，向下取整到毫秒作为挂起截止点。

避免使用：worker 画像、能力画像。

## 执行器（executor）

worker 内按任务类型分派的执行单元，取值为 `swebench_generate` 或 `swebench_judge`。一个 worker 进程可同时启用多个执行器，并在 claim 时上报；平台只分配 `executor` 落在该 worker `executors` 里的任务。

本轮任务创建只产生 `swebench_generate`；`swebench_judge` 已在枚举与载荷字段中预留，claim 时按 `executors` 匹配但队列里可能暂无此类任务。

避免使用：任务类型（指代协议字段 `executor` 的取值时）、工具（会与 Agent 的 Tool 混淆）。

## 载荷（payload）

任务记录与任务信封里承载实例数据的字段。`swebench_generate` 的载荷是 SWE-bench 实例的最小运行集：`instance_id`、`image`、`problem_statement`、`eval_script`、`test_patch`、`test_files`、`FAIL_TO_PASS`、`PASS_TO_PASS`，八个字段必填。

创建任务时按这八个字段与类型严格校验，未知字段（含 gold `patch`）直接拒绝；通过后原样存进 `task.payload` 的 JSON 列。不含 gold `patch` 字段：那是标准答案，下发即泄漏。`test_patch` 允许空串，`test_files` 允许空数组，因为部分数据集记录没有该字段。

避免使用：参数、实例数据（过泛）。

## 执行结果（task result）

worker 执行完毕后交回平台的单实例结果，结构由 `schemas/task-result.schema.json` 定义，即 complete 请求体本身。**请求体即结果（单层）**，`status` 只有这一处来源。

complete 结果只带核心字段：`instance_id`、`model_patch`、`error`、`steps`、`tokens`、`total_cost`、`duration_seconds`。不回显 `task_id` 与 `agent_config_id`——平台按路径里的 `task_id` 反查，避免双份真相。

平台把结果单独存进 `task_result` 表（主键 `task_id` 同时外键关联 `task`），除请求体七字段外只多存平台接收时间 `completed_at`。**结果表不存 `status`、不存 `worker_id`**：成功/失败由 `task.status`（`succeeded` / `failed`）承载，归属只留在 `task` 行，避免双份真相。`status = ok` 时请求体里的空串 `error` 落库为 `NULL`——「没有错误」与「错误文本为空」不混淆。

判定顺序固定：请求体校验 400 最先；行不存在 404；不是 `claimed` 一律 410（含 `pending`，不看 `worker_id`）；仍 `claimed` 但租约到期一律 410 并惰性刷成 `expired`；`worker_id` 不一致 409；`instance_id` 与 `payload.instance_id` 不一致 409（放在归属之后，避免向非本人泄漏 payload）；已完成且 `worker_id` 一致返回 200 且库里任何行都不动（连 `updated_at` 也不变），不比对请求体内容。幂等只依赖 `task` 行的状态与 `worker_id`，因此服务重启后仍成立。

并发控制与心跳一致：同一事务 `SELECT ... FOR UPDATE` 锁住 `task` 行再判定与写入，与过期扫描器天然串行化；死锁重试 3 次耗尽、或数据库不可用，整个事务回滚并返回 503。

避免使用：结果信封、上报体。

## 租约（lease）

平台授予某个 worker 独占执行某任务的时限，默认 60 秒（配置项 `agentlab.claim.lease-seconds`）。领取时随任务信封的 `lease_seconds` 下发，同时落成任务记录的 `lease_expires_at`（`claimed_at + lease_seconds`，由数据库时钟计算）；此后每次心跳把 `lease_expires_at` 重置为 `NOW(3) + lease_seconds`，`claimed_at` 保持首次领取时刻不变，续租无上限（不设最长执行时长、不设最大续租次数）。

`lease_seconds` 不落库：它始终取当下的配置值，不是任务固有属性。**续租之后 `lease_expires_at - claimed_at` 不再等于 `lease_seconds`**，库里的两列推不出当前租约时长，别再用「两列之差」反推或断言租约参数。

租约到期即任务进入终态 `expired`（见「过期回收」）；`expired` **不自动重投**回待领取队列，是否重新入队由平台后续决定。

避免使用：超时（会与 worker 本地的 `task_timeout` 混淆）、锁定。

## 心跳（heartbeat）

worker 执行期间调用 `POST /api/tasks/{task_id}/heartbeat` 续租，请求体只有 `{"worker_id": ...}`（严格校验，未知字段 / 缺失 / 空串 400），响应只有 `{"lease_seconds": ...}`。heartbeat 只续租，不携带进度、不携带结果，也不因取消而中断正在跑的任务。

心跳的判定顺序固定：行不存在 404；不是 `claimed`（`expired` / `succeeded` / `failed`）一律 410，不看 `worker_id`；仍是 `claimed` 但 `lease_expires_at` 已过期一律 410，并在同一条条件 UPDATE 里顺手把该行刷成 `expired`；`claimed`、未过期、`worker_id` 不一致才 409。即**过期优先于归属**：一个已过期的任务对任何 worker 都是 410，而不是「别人的任务」的 409。数据库不可用统一 503。

避免使用：进度上报、保活。

## 过期回收（lease expiry）

租约到期的任务由 `claimed` 翻成终态 `expired`，写这条状态转换的路径有两条，同时生效：心跳路径上的被动判定（见「心跳」），以及每进程一个的补充扫描器——周期硬编码 5 秒，每次执行一条条件 UPDATE（`status = 'claimed' AND lease_expires_at <= NOW(3)`），天然多实例安全，不加分布式锁。两条路径写的是同一个状态，谁先到都等价。

`expired` 的行**保留** `worker_id` / `claimed_at` / `lease_expires_at` 三列作为归属痕迹（数据库 CHECK 按此放宽：`claimed`、`expired`、`succeeded`、`failed` 要求三列非空，`pending` 要求三列全空）。不写「已过期但仍保留 `claimed` 状态」的行：过期是可被数据库观察到的状态，不是读者脑子里的判断。

避免使用：超时回收、失效清理、租约释放。

## agent 配置（agent config）

按 `agent_config_id` 由平台维护、供 worker 解析的配置。当前覆盖工具集（`tools`）、安全开关（`path_guard`、`kernel_sandbox`）与上下文治理（`window`、`compression_threshold`、`truncation`、`summary`、`recall`），其它维度按需扩展。

所有字段可缺省，worker 对缺失字段回退本地默认值；只有 `tools` 为空数组视为错误。

`agent_config_id` 是平台生成的带连字符 UUID（`CHAR(36)`），由服务端赋值，调用方不可指定。

避免使用：智能体参数、模型配置（指代整个 agent 行为时）、消融配置。

## 配置删除保护（config delete protection）

只要 `task` 表存在引用该 `agent_config_id` 的行（无论任务状态），管理端删除配置就返回 409，错误体为 `ApiResult`，文案为「agent 配置已被 N 个任务引用，禁止删除」。数据库用 `ON DELETE RESTRICT` 外键兜底，避免并发创建任务时漏检。

避免使用：引用检查、级联删除。

## 管理视图（admin view）

agent 配置面向人和管理端前端的输出形状：`agent_config_id`、`name`、`description`、`config`、`created_at`、`updated_at`，挂在 `/api/admin/agent-configs` 下，响应包 `ApiResult`。列表项省略 `config`，只在新增与详情里出现。

单独说「管理视图」时只指 agent 配置；任务的管理端形状叫「任务管理视图」，两者不要混用。

避免使用：管理端配置（与 worker 视图混淆）、完整配置（列表其实不含 config）。

## 任务管理视图（task admin view）

任务面向管理端的输出形状，挂在 `/api/admin/tasks` 下，响应包 `ApiResult`。列表项只有 `task_id`、`agent_config_id`、`executor`、`status`、`created_at`、`updated_at`；详情再加 `payload`。不含 `agent_config_name`，也不含 `lease_seconds`。

避免使用：任务详情（列表也叫详情时）、任务视图（会与任务信封混淆）。

## worker 视图（worker view）

agent 配置面向 worker 的输出形状：只有 `agent_config_id` 与 `config` 两个字段，由 `GET /api/agent-configs/{agent_config_id}` 返回，响应不包装、不允许额外字段（`contracts/schemas/agent-config.schema.json` 的 `additionalProperties: false`）。`name` / `description` 永不出现在 worker 视图里——worker 只认执行参数，不认管理元数据。

两种视图读同一行数据，但字段集各不相同，不要合并。任务的下发形状不叫 worker 视图，叫任务信封。

避免使用：解析视图、配置快照。

## 结果视图（task result view）

执行结果面向管理端的输出形状，挂在 `GET /api/admin/tasks/{task_id}/result` 下，响应包 `ApiResult`。字段集等于 `task_result` 表：`task_id`、`instance_id`、`model_patch`、`error`、`steps`、`tokens`、`total_cost`、`duration_seconds`、`completed_at`。不含 `status`（看任务管理视图里的 `task.status`），不含 `worker_id`（看任务管理视图的归属）。任务不存在、或任务存在但尚未完成（`pending` / `claimed` / `expired`）一律 404「任务结果不存在」。

结果视图不并进任务管理视图：详情保持只带 `payload`，结果要单独一次请求，避免给每一条任务详情都背上一段 `MEDIUMTEXT` 补丁。

避免使用：任务结果视图（会与任务管理视图混淆）、结果详情。

## 单层结果（flat result）

complete 请求体不嵌套 `result` 子对象，执行器产出的字段直接提升到请求体顶层。选它的理由：现有 worker 里 `status` 会在请求体与 `result` 内各存一份，是重复真相的来源；合并成一层后只有一处。

避免使用：扁平化、压平（指代本结构时）。

## 本轮范围（this round）

结果回传的交付范围：worker 在有效租约内用 `POST /api/tasks/{task_id}/complete` 交回执行结果，平台在一个事务里校验归属与租约、把 `task.status` 落成 `succeeded` / `failed`、把执行结果插入独立的 `task_result` 表；重复提交按 `worker_id` 幂等（200 且不改库），其他 worker 409，过期或非 `claimed` 410（过期顺手惰性刷成 `expired`），`instance_id` 与 `payload.instance_id` 不符 409，数据库异常整个事务回滚 503；管理端用 `GET /api/admin/tasks/{task_id}/result` 查看结果视图。明确不在本轮：租约到期自动重投、判分自动入队、前端页面、任务取消/删除、worker 注册、能力缓存与限流；MyCode 的 worker 代码不改。

上一轮（续租与过期回收）已交付：`POST /api/tasks/{task_id}/heartbeat` 续租（`lease_expires_at` 重置为 `NOW(3) + lease_seconds`、无上限）、心跳路径被动判定与每进程 5s 补充扫描器两条路径写入终态 `expired`、迟到的 heartbeat 返回 410、`expired` 保留归属三列。

上上轮（任务领取）已交付：`POST /api/tasks/claim` 领取、5s 请求内长轮询、`lease_seconds` 默认 60、并发领取同一任务最多分配一次。

上上轮（任务创建与管理端查询）已交付：任务创建、管理端列表与详情、被引用配置禁止删除。

避免使用：MVP、最小可用版本（过泛）。
