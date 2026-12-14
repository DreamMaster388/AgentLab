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

避免使用：轮询扫描（会与后台扫描混淆）、等待队列。

## 任务状态（task status）

`task.status` 的取值：`pending` / `claimed` / `succeeded` / `failed` / `expired`，与 `contracts/openapi.yaml` 的任务生命周期一致。任务创建只产生 `pending`，领取写入 `claimed`；`succeeded` / `failed` / `expired` 由后续 complete 与租约到期轮写入，本轮不产生。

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

避免使用：结果信封、上报体。

## 租约（lease）

平台授予某个 worker 独占执行某任务的时限，默认 60 秒（配置项 `agentlab.claim.lease-seconds`），随任务信封的 `lease_seconds` 下发，同时落成任务记录的 `lease_expires_at`（`claimed_at + lease_seconds`，由数据库时钟计算）。worker 执行期间通过心跳续租；租约到期后任务标记 expired，迟到的 heartbeat 与 complete 返回 410。

`lease_seconds` 本身不落库：它是领取时的租约参数，不是任务固有属性；能从 `lease_expires_at - claimed_at` 推出的东西不再存一份。

claim 轮**到期不自动重投**，是否重新入队由平台决定。

避免使用：超时（会与 worker 本地的 `task_timeout` 混淆）、锁定。

## 心跳（heartbeat）

worker 执行期间调用 `POST /api/tasks/{task_id}/heartbeat` 续租。heartbeat 只续租，不携带进度、不携带结果，也不因取消而中断正在跑的任务。

避免使用：进度上报、保活。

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

## 单层结果（flat result）

complete 请求体不嵌套 `result` 子对象，执行器产出的字段直接提升到请求体顶层。选它的理由：现有 worker 里 `status` 会在请求体与 `result` 内各存一份，是重复真相的来源；合并成一层后只有一处。

避免使用：扁平化、压平（指代本结构时）。

## 本轮范围（this round）

任务领取的交付范围：worker 用 `POST /api/tasks/claim` 按自己声明的 `executors` 从待领取队列领取一条任务，并发领取时同一条最多分配一次；长轮询按固定 5s 扫描周期在请求内挂起，`wait_seconds` 用尽返回 204；`lease_seconds` 默认 60。明确不在本轮：heartbeat / complete、worker 注册、租约到期自动重投、前端页面、任务取消/删除、判分自动入队、能力缓存与限流。

上一轮（任务创建与管理端查询）已交付：任务创建、管理端列表与详情、被引用配置禁止删除。

避免使用：MVP、最小可用版本（过泛）。
