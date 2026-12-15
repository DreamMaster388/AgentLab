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

`task.executor` 也是结果入站分派的键：平台按它挑选「结果校验器」子类，一类执行器对应一个子类与一份结果形状（见「结果校验器」）。任务载荷的形状同样按执行器区分，`executor` 是唯一的类型标识，没有独立的 `task_type` 列或字段。

避免使用：任务类型（指代协议字段 `executor` 的取值时）、工具（会与 Agent 的 Tool 混淆）。

## 载荷（payload）

任务记录与任务信封里承载实例数据的字段。`swebench_generate` 的载荷是 SWE-bench 实例的最小运行集：`instance_id`、`image`、`problem_statement`、`eval_script`、`test_patch`、`test_files`、`FAIL_TO_PASS`、`PASS_TO_PASS`，八个字段必填。

创建任务时按这八个字段与类型严格校验，未知字段（含 gold `patch`）直接拒绝；通过后原样存进 `task.payload` 的 JSON 列。不含 gold `patch` 字段：那是标准答案，下发即泄漏。`test_patch` 允许空串，`test_files` 允许空数组，因为部分数据集记录没有该字段。

避免使用：参数、实例数据（过泛）。

## 执行结果（task result）

worker 执行完毕后交回平台的单实例结果，即 complete 请求体，结构由 `schemas/task-result.schema.json` 定义。请求体顶层只有三个键：`worker_id`、`status`、`result`；执行器产出的全部字段收在「结果体」`result` 里，平台不列举、不解释其中的键。

`status` 仍是 `ok` / `error` 二值，且只有这一处来源：`ok` 落任务终态 `succeeded`、`error` 落 `failed`。`status = error` 的提交与 `ok` 走同一条路径，同样要过执行器的结果校验器。

平台把结果存进 `task_result` 表，全表只有三列：`task_id`（主键兼外键关联 `task`，`ON DELETE RESTRICT`）、`result`（`JSON`，存请求体 `result` 子节点的原文）、`completed_at`（平台接收时间，数据库时钟 `NOW(3)`）。**结果表不存 `status`、不存 `worker_id`**：成功/失败由 `task.status` 承载，归属只留在 `task` 行。所有执行器的结果共用这一张表、同一种列形状；新增一类实验只需要加一个结果校验器子类，不加表也不加列。

`result` 列是 MySQL `JSON` 类型，读回时语义等价但键顺序、空白可能被规范化，重复键只留一个——平台不承诺字节级原样回显。

判定顺序固定：公共协议校验 400 最先；锁 `task` 行后行不存在 404；不是 `claimed` 一律 410（含 `pending`，不看 `worker_id`）；仍 `claimed` 但租约到期一律 410 并惰性刷成 `expired`；`worker_id` 不一致 409；已完成且 `worker_id` 一致返回 200 且库里任何行都不动（连 `updated_at` 也不变），不比对请求体内容、也不跑结果校验器；首次提交按 `task.executor` 取结果校验器，校验不过 400 且整个事务回滚（任务状态不变、不落结果行）；通过后落终态并插结果行。幂等只依赖 `task` 行的状态与 `worker_id`，因此服务重启后仍成立。

并发控制与心跳一致：同一事务 `SELECT ... FOR UPDATE` 锁住 `task` 行再判定与写入，与过期扫描器天然串行化；死锁重试 3 次耗尽、或数据库不可用，整个事务回滚并返回 503。

避免使用：结果信封、上报体、执行结果字段（平台不定义执行器专属字段，那些属于结果体）。

## 结果校验器（result validator）

按执行器分派的结果校验子类，一个执行器对应一个实现：`com.agentlab.validation.ResultValidator` 声明 `String executor()` 与 `void validate(Task task, JsonNode result)`，实现类各自声明自己负责的 `executor` 字符串，由 Spring 自动收集成注册表（`ResultValidatorRegistry`）。注册表在启动时装配：同一个 `executor` 被两个实现声明则启动即失败；某个 `executor` 没有实现时，入站提交按平台缺陷处理，返回 500。

校验器只约束结果体的形状，不碰 `worker_id`、`status`、租约、幂等——那些是公共协议校验与归属判定的职责。校验不通过抛 `BadRequestException`，一律 400，文案由校验器给出。当前只实现 `swebench_generate`：要求 `result.instance_id` 是非空字符串且等于 `task.payload.instance_id`，其余字段一律不校验、未知字段放行；旧的九字段严格校验与 `instance_id` 正则都不再执行，也不再在服务里的归属判定分支比对 `instance_id`。

结果校验器不是任务载荷校验器：载荷校验（`SwebenchPayloadValidator`）仍然服务于任务创建，是另一条入站边界。

避免使用：校验插件、结果校验接口（指代协议端点时会混淆）。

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

执行结果面向管理端的输出形状，挂在 `GET /api/admin/tasks/{task_id}/result` 下，响应包 `ApiResult`。字段集等于 `task_result` 表的三列：`task_id`、`result`、`completed_at`，其中 `result` 原样回显。不按执行器分强类型视图，也不定义执行器专属字段。不含 `status`（看任务管理视图里的 `task.status`），不含 `worker_id`（看任务管理视图的归属）。任务不存在、或任务存在但尚未完成（`pending` / `claimed` / `expired`）一律 404「任务结果不存在」。

结果视图不并进任务管理视图：详情保持只带 `payload`，结果要单独一次请求，避免给每一条任务详情都背上一份结果体。

避免使用：任务结果视图（会与任务管理视图混淆）、结果详情。

## 结果体（result）

complete 请求体里的 `result` 子对象，承载执行器产出的全部字段（`swebench_generate` 是 `instance_id`、`model_patch`、`error`、`steps`、`tokens`、`total_cost`、`duration_seconds` 这些）。平台在协议层只要求它是 JSON 对象，不列举也不解释其中的键；具体有哪些键由该执行器的结果校验器决定。落库时原样存进 `task_result.result` 这一列，管理端原样回显。

顶层的 `status` 与 `worker_id` 不属于结果体：前者是平台的任务级事实，后者是归属。

避免使用：结果载荷（与「载荷」混淆）、结果数据、实例结果。~~单层结果~~、扁平结果（这两个旧术语随本次重构废弃，complete 请求体现在是嵌套形状）。

## 本轮范围（this round）

结果回传的交付范围（本次重构后）：worker 在有效租约内用 `POST /api/tasks/{task_id}/complete` 交回请求体 `{worker_id, status, result}`，平台在一个事务里校验归属与租约、按 `task.executor` 取结果校验器校验结果体、把 `task.status` 落成 `succeeded` / `failed`、把 `result` 原样插入 `task_result` 表（三列）；重复提交按 `worker_id` 幂等（200 且不改库、不跑结果校验器），其他 worker 409，过期或非 `claimed` 410（过期顺手惰性刷成 `expired`），结果校验器不通过按该子类的判断 400 且整个事务回滚，执行器没有对应校验器 500，数据库异常整个事务回滚 503；管理端用 `GET /api/admin/tasks/{task_id}/result` 查看结果视图。本轮只实现 `swebench_generate` 的结果校验器（仅校验 `instance_id`）。明确不在本轮：租约到期自动重投、判分自动入队、前端页面、任务取消/删除、worker 注册、能力缓存与限流；MyCode 的 worker 代码不改；任务载荷校验不并入结果校验器。

上一轮（任务完成）已交付：`POST /api/tasks/{task_id}/complete`、独立的 `task_result` 表、`GET /api/admin/tasks/{task_id}/result`；其中的单层结果协议、九列强类型结果表与服务内 `instance_id` 比对分支已被本次重构取代。

上一轮（续租与过期回收）已交付：`POST /api/tasks/{task_id}/heartbeat` 续租（`lease_expires_at` 重置为 `NOW(3) + lease_seconds`、无上限）、心跳路径被动判定与每进程 5s 补充扫描器两条路径写入终态 `expired`、迟到的 heartbeat 返回 410、`expired` 保留归属三列。

上上轮（任务领取）已交付：`POST /api/tasks/claim` 领取、5s 请求内长轮询、`lease_seconds` 默认 60、并发领取同一任务最多分配一次。

上上轮（任务创建与管理端查询）已交付：任务创建、管理端列表与详情、被引用配置禁止删除。

避免使用：MVP、最小可用版本（过泛）。
