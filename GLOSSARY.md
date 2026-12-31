# 术语表

本仓库（AgentLab 平台）的术语。每个词只保留一种理解；与 `MyCode` worker 仓库术语重叠时，以本表的协议含义为准。

## 任务（task）

平台持久化的一条单实例工作项，对应 `task` 表的一行：`task_id`（平台生成的 UUID）、`agent_config_id`、`source_task_id`、`dataset_id`、`instance_id`、`experiment_id`、`repetition`、`executor`、`payload`、`status`、`attempt`、`created_at`、`updated_at`。一个任务对应一个 SWE-bench 实例，`dataset_id` + `instance_id` 指向 `dataset_instance` 的一行（载荷里的 `instance_id` 与任务列一致）。生成任务与判分任务是两条独立的 Task 行，各自持有自己的租约、`attempt`、worker 归属与执行结果。

任务**只能经实验产生**（没有独立任务，管理端已取消 `POST /api/admin/tasks`）：创建实验时展开生成任务，管理端按已完成实验触发判分时创建判分任务；每条任务行都属于某个实验，带该实验的 `experiment_id` 与它所在的重复轮次 `repetition`（判分任务继承来源生成任务的那一对值）。`experiment_id` 与 `repetition` 两列均 NOT NULL——这与最初需求给的「允许为空 / 独立任务允许为空」相反，是取消独立创建后的结果。

`task_id` 与 `instance_id` 不可互相推导：前者是平台侧的任务编号，后者是数据集里的实例编号。

需要强调「库里的行」而不是「下发给 worker 的形状」时，用「任务记录」；下发给 worker 的形状用「任务信封」。

避免使用：job、作业项、批次（指代单实例时）、attempt_id（需求口头的说法，字段与契约一律用 `attempt`）。

## 任务记录（task record）

与「任务」同义的强调说法，指 `task` 表里的一行，而不是 claim 时下发的任务信封。字段集是任务的十三个固有字段（`task_id`、`agent_config_id`、`source_task_id`、`dataset_id`、`instance_id`、`experiment_id`、`repetition`、`executor`、`payload`、`status`、`attempt`、`created_at`、`updated_at`），加上领取后写入的三个归属字段（`worker_id`、`claimed_at`、`lease_expires_at`）；不含 `lease_seconds`——那是领取时的租约参数，不是任务固有属性。`attempt` 是固有字段而非归属字段：它由领取计数而来，并且被数据库 CHECK 与状态绑死。`experiment_id` 与 `repetition` 也是固有字段：创建时就定下，永不改写。

避免使用：任务实体、任务行。

## 任务信封（task envelope）

`POST /api/tasks/claim` 命中任务时返回的 200 响应体，结构由 `schemas/task-envelope.schema.json` 定义。信封由任务记录的 `task_id`、`agent_config_id`、`executor`、`payload`、`attempt` 加上 claim 时授予的 `lease_seconds` 组成；`lease_seconds` 不存任务表，因为它是领取时的租约参数，不是任务固有属性。`attempt` 是本次领取授予的编号，worker 在 heartbeat 与 complete 请求体里原样回传；尝试上限不下发。信封是自包含的：worker 拿到即可执行，不需要回查平台。

`source_task_id` **不出现**在信封里：它是平台内部的溯源字段，worker 只按 `executor` 与载荷执行。`agent_config_id` 键始终出现，但判分任务的该字段是 `null`（判分任务不读配置），schema 里 nullable。

避免使用：任务体、任务消息（会与消息队列的 message 混淆）。

## 可领取队列（claimable queue）

`task` 表中 `status IN ('pending', 'expired')` 的行。claim **不定序**：只看状态与 `executor` 匹配，`LIMIT 1` 取到哪条算哪条，不按 `created_at` 排序、不做 FIFO、不设过期重领的退避延迟，也不引入独立队列表或消息中间件。可领取性由状态承载：`expired` 的行 `attempt` 恒小于上限（见「尝试编号」），因此一定还能再被领一次。

生成任务与判分任务共用这一条队列，靠 `executor` 区分；判分任务创建即 `pending`（`attempt = 0`、归属三列全空），走同一套 claim / heartbeat / complete 机制。

避免使用：待领取队列、pending queue（会让人以为只含 `pending`）、任务池、消息队列（会与 MQ 混淆）。

## 领取（claim）

worker 用 `POST /api/tasks/claim` 上报能力、从可领取队列里取走一条任务的完整动作：选中一条 `pending` 或 `expired` 行、把它改成 `claimed`、把 `attempt` 加一、并写入 `worker_id` / `claimed_at` / `lease_expires_at`，返回任务信封。选取与状态更新在同一个短事务内完成，选取语句带 `FOR UPDATE SKIP LOCKED` 且只取主键，因此并发领取时一条任务最多被分配一次。一次成功领取对应一个唯一的新 `attempt`；`pending` 行为 0，首次领取得 1，每次重领再加一。

领取不挑 `worker_id`：`expired` 行对上一次领它的那个 worker 同样可领，反复崩溃的同一 worker 会自己把任务烧到 `exhausted`。

选取只取主键、再在同一事务内按主键回读整行：一次取全列会让执行计划退化，`SKIP LOCKED` 的跳过能力随之失效。改领取 SQL 时必须保证计划显示 `Using index`。

「领取」是一次请求的结果；「可领取队列」是这些行的集合；下发出去的形状叫「任务信封」。长轮询也属于领取的一部分，它只影响「什么时候再试一次」，不影响一次领取的原子性。领取不再定序，队列索引是 `(status, executor)`，不带时间列。

避免使用：领取任务接口、抢任务（后者暗示失败方要重试，claim 的做法是跳过被锁行）。

## 长轮询（long polling）

`POST /api/tasks/claim` 在无任务时挂起请求的机制。请求内循环：先立即尝试一次领取，失败则等待固定 5s 再试，直到 `wait_seconds` 用尽返回 204；`wait_seconds = 0` 只试一次、立即返回。扫描周期硬编码 5s，不做后台扫描线程，也不做任务入队通知。

「挂起」期间不持有数据库连接，也不持有任何行锁。并发领取偶发死锁（改 `status` 会动队列索引的首列），尝试层做有界重试，重试耗尽才翻译成 503。

避免使用：轮询扫描（会与过期回收的周期扫描器混淆）、等待队列。

## 死锁重试（deadlock retry）

平台在数据库事务执行层对 MySQL 死锁（`SQLException` 错误码 1213）的有界重做：每次尝试开一个新事务，沿异常 cause 链找到 1213 且未达上限（总共最多尝试 3 次、无退避）就重做事务体；耗尽或其它数据库访问异常（`DataAccessException` / `TransactionException`）统一翻译成 503 `ServiceUnavailableException`，其它异常原样上抛。实现集中在 `com.agentlab.transaction.DeadlockRetryTemplate`；调用方给出事务体、操作描述（用于日志）与 503 文案。业务判定（`Outcome` → 404 / 409 / 410 / 400）不属于死锁重试，留在各 service。

死锁重试与 worker 收到 503 后的退避重试、任务被重新领取生成新 `attempt` 是三件事。

避免使用：数据库重试、事务重试（都过泛，读不出只针对死锁）、重试次数（会与 `attempt` 混淆）。

## 任务状态（task status）

`task.status` 的取值：`pending` / `claimed` / `expired` / `succeeded` / `failed` / `exhausted`，与 `contracts/openapi.yaml` 的任务生命周期一致。

- `pending`：等待首次领取，`attempt = 0`，归属三列全空。
- `claimed`：正在执行、租约有效，`attempt` 是本次领取授予的那个编号（1..3）。
- `expired`：租约到期、等待重领，只可能是 `attempt` 1 或 2——`attempt = 3` 的到期直接落 `exhausted`，所以 `expired` 永远意味着「还能再领一次」。
- `succeeded` / `failed`：由 worker 的 complete 写入，取值对应请求体 `status` 的 `ok` / `error`。`failed` **只**来自 worker 提交，不复用于「尝试耗尽」。
- `exhausted`：终态，最后一次尝试（`attempt = 3`）的租约到期且没人提交结果。只有到期回收路径写它，写入即终态，本轮不提供重置回 `pending` 的入口。

可领 / 可续租 / 可首次提交 / 可幂等提交的完整矩阵见 README 的状态表；`exhausted` 四项全否，回报 410。成功与失败是任务级事实，不另在结果表存一份。

避免使用：任务阶段、任务结果（结果另有「执行结果」）、尝试耗尽失败（会与 `failed` 混淆）。

## 尝试编号（attempt）

`task.attempt` 列，整数，硬编码上界 3（`MAX_ATTEMPTS = 3`，不做配置项）。它是「这条任务已经被领取了几次」的计数器，也是区分同一任务不同执行者的唯一凭据：一次成功领取对应一个唯一的新 `attempt`，`attempt` 在下一次领取前不变、被取代后永不回到当前值。

- 任务创建时 `attempt = 0`（`pending`）；每次 claim 加一（`pending → claimed` 得 1，`expired → claimed` 得 2、3）。
- 数据库约束写死对应关系：`pending` ⇔ 0；`claimed` / `succeeded` / `failed` 要求 1..3；`expired` 要求 1..2；`exhausted` 要求 3。归属三列的非空规则对 `exhausted` 沿用（必须非空）。
- **不保留逐次尝试的历史**：一任务只有一行，重领时覆盖 `worker_id` / `claimed_at` / `lease_expires_at`，旧那次尝试的归属不留档、不可查。
- heartbeat 与 complete 请求体各必须有 `attempt`（整数、≥1，缺失 / 非整数 / 小于 1 一律 400），它与 `worker_id` 一起参与判定：`attempt` 小于当前 → 410（旧执行，结果丢弃）；大于当前 → 409（执行编号冲突）；等于当前才继续比归属与租约。`succeeded` / `failed` 的幂等 200 也要求 `attempt` 等于当前。
- 任务信封下发 `attempt`（本次领取授予的编号），不下发上限。

避免使用：attempt_id（需求口头的说法，实现与契约一律用 `attempt`）、尝试次数上限、重试次数。

## 能力（capability）

worker 上报给平台的能力声明，结构由 `schemas/capability.schema.json` 定义，即 claim 请求体本身（`worker_id` + `executors` + 可选 `wait_seconds`）。capability 不包含资源维度（CPU/GPU/磁盘），平台只按 `executors` 匹配派发。

平台只校验服务真正用到的部分：缺 `worker_id` / `executors`、`executors` 为空或不是字符串数组、`wait_seconds` 不是 `[0, 60]` 内的数字，一律 400。未知字段、未知执行器与重复执行器不拒绝（查询匹配不到就返回 204）。`wait_seconds` 缺省 30，允许小数，向下取整到毫秒作为挂起截止点。

避免使用：worker 画像、能力画像。

## 执行器（executor）

worker 内按任务类型分派的执行单元，取值为 `swebench_generate` 或 `swebench_judge`。一个 worker 进程可同时启用多个执行器，并在 claim 时上报；平台只分配 `executor` 落在该 worker `executors` 里的任务。

管理端只能通过创建实验展开 `swebench_generate`（`POST /api/admin/tasks` 已下线，没有独立建任务的入口）；`swebench_judge` 任务**只由管理端按实验触发判分时创建**——实验完成后调用 `POST /api/admin/experiments/{experiment_id}/judge`，生成任务结果回传不会自动创建判分任务。两类任务 claim 时都按 `executors` 匹配。

`task.executor` 也是结果入站分派的键：平台按它挑选「结果校验器」子类，一类执行器对应一个子类与一份结果形状（见「结果校验器」）。任务载荷的形状同样按执行器区分，`executor` 是唯一的类型标识，没有独立的 `task_type` 列或字段。

避免使用：任务类型（指代协议字段 `executor` 的取值时）、工具（会与 Agent 的 Tool 混淆）。

## 判分任务（judge task）

`executor = swebench_judge` 的 `task` 行，来源是某条 `status = succeeded` 的生成任务。它**只由管理端按实验触发判分时创建**：只有 `status = completed` 的实验可选，平台为该实验下尚无判分任务的 `succeeded` 生成任务（含 `model_patch` 为空串的任务）各创建一条判分任务；`failed`、`exhausted` 与判分任务自身不作为来源。判分任务是独立的一条任务行：自己的 `task_id`、`source_task_id`、`payload`（17 字段）、`status`、`attempt`、租约、worker 归属与 `task_result` 行，与来源生成任务互不共享，走同一套 claim / heartbeat / complete 机制；`dataset_id` 与 `instance_id` 和来源生成任务相同。

`task.agent_config_id` 在判分任务上为 `null`（判分不读配置）；`task.source_task_id` 指向来源生成任务（自引用外键 `ON DELETE RESTRICT`），生成任务自身该列为 `null`。数据库约束把这条不变量卡死：`executor = swebench_judge` ⇔ `source_task_id IS NOT NULL`，且 `UNIQUE(source_task_id)` 保证一个生成任务至多一个判分任务。

触发规则（管理端按实验触发时）：来源已有判分任务（无论状态，含旧数据中已有的）就跳过，只补建缺失的，本轮不支持重判；同一实验的选择在事务内串行化，重复或并发触发时后到请求新建 0 条。任一来源组装不出判分输入时整个请求失败，不新建任何判分任务。判分任务创建不改变实验状态，实验保持 `completed`。

生成任务结果回传只落终态与结果，不创建判分任务；响应体只有 `{"accepted": true}`。

避免使用：判分作业、评分任务、judge job。

## 来源生成任务（source task）

判分任务 `source_task_id` 指向的那条 `swebench_generate` 任务。它不是第二个实体，只是同一张表里被引用的一行；生成任务本身 `source_task_id` 为 `null`。管理端触发判分时，判分任务的载荷来自同一数据集实例：按任务的 `(dataset_id, instance_id)` 再读一次 `dataset_instance.data`，把它的 16 字段原始样本加上从结果体 `result.model_patch` 取得的 `model_patch`。

`source_task_id` 不进任务信封（平台内部溯源字段），只出现在管理端任务管理视图与数据库里。

避免使用：父任务、上游任务、原任务。

## 载荷（payload）

任务记录与任务信封里承载实例数据的字段，形状按 `executor` 区分。载荷由平台从 `dataset_instance.data` 原样复制而来，不是调用方手写的输入；后端不做字段级校验或裁剪，`data` 的形状约束由导入脚本负责（16 字段白名单并剔除金标 `patch`）。

`swebench_generate` 的载荷是 SWE-bench 实例的完整记录（16 字段）：`instance_id`、`image`、`problem_statement`、`eval_script`、`test_patch`、`FAIL_TO_PASS`、`PASS_TO_PASS`、`repo`、`version`、`log_parser`、`eval_type`、`base_commit`、`environment_setup_commit`、`created_at`、`difficulty`、`hints_text`。不含 gold `patch` 字段：那是标准答案，下发即泄漏；也不含 `test_files`。

`swebench_judge` 的载荷是与生成载荷同形的 16 字段加上第 17 个字段 `model_patch`（字符串、允许空串）。`model_patch` 从来源生成任务的结果体 `result.model_patch` 取得，其余 16 字段按任务的 `(dataset_id, instance_id)` 从 `dataset_instance` 重读解析、不依赖生成任务载荷的副本；判分信封自包含，worker 不必回查平台。

通过后原样存进 `task.payload` 的 JSON 列，不裁剪键、不做归一化。

避免使用：参数、实例数据（过泛）。

## 执行结果（task result）

worker 执行完毕后交回平台的单实例结果，即 complete 请求体，结构由 `schemas/task-result.schema.json` 定义。请求体顶层只有四个键：`worker_id`、`attempt`、`status`、`result`；执行器产出的全部字段收在「结果体」`result` 里，平台不列举、不解释其中的键。

`status` 仍是 `ok` / `error` 二值，且只有这一处来源：`ok` 落任务终态 `succeeded`、`error` 落 `failed`。`status = error` 的提交与 `ok` 走同一条路径，同样要过执行器的结果校验器；结果回传不创建判分任务。

平台把结果存进 `task_result` 表，全表只有三列：`task_id`（主键兼外键关联 `task`，`ON DELETE RESTRICT`）、`result`（`JSON`，存请求体 `result` 子节点的原文）、`completed_at`（平台接收时间，数据库时钟 `NOW(3)`）。**结果表不存 `status`、不存 `worker_id`**：成功/失败由 `task.status` 承载，归属只留在 `task` 行。所有执行器的结果共用这一张表、同一种列形状；新增一类实验只需要加一个结果校验器子类，不加表也不加列。

`result` 列是 MySQL `JSON` 类型，读回时语义等价但键顺序、空白可能被规范化，重复键只留一个——平台不承诺字节级原样回显。

complete 响应体只有 `{"accepted": bool}`，首次提交与幂等重复提交同形；判分任务由管理端在实验完成后按实验触发，不在结果回传里创建。

「生成任务」与「判分任务」指同一张 `task` 表里 `executor` 不同的两类行，不是两个实体：判分任务用「判分任务」一词，对应的生成任务用「来源生成任务」（`source_task_id` 指向它）。

判定顺序固定：公共协议校验 400 最先；锁 `task` 行后行不存在 404；不是 `claimed`（`pending` / `expired` / `exhausted` 一律 410；`succeeded` / `failed` 只在请求 `attempt` 等于当前且 `worker_id` 一致时 200 幂等，其余 410；幂等 200 不产生新副作用）；仍 `claimed` 但租约到期一律 410 并按「到期回收」规则惰性刷成 `expired` 或 `exhausted`；请求 `attempt` 小于当前 → 410，大于当前 → 409「执行编号冲突」；`attempt` 相等但 `worker_id` 不一致 409「任务不属于该 worker」；首次提交按 `task.executor` 取结果校验器，校验不过 400 且整个事务回滚（任务状态不变、不落结果行）；通过后在同一事务里落终态、插结果行。幂等依赖 `task` 行的状态、`worker_id` 与当前 `attempt`，因此服务重启后仍成立。

并发控制与心跳一致：同一事务 `SELECT ... FOR UPDATE` 锁住 `task` 行再判定与写入，与过期扫描器天然串行化；死锁重试 3 次耗尽、或数据库不可用，整个事务回滚并返回 503。

避免使用：结果信封、上报体、执行结果字段（平台不定义执行器专属字段，那些属于结果体）。

## 结果校验器（result validator）

按执行器分派的结果校验子类，一个执行器对应一个实现：`com.agentlab.validation.ResultValidator` 声明 `String executor()` 与 `void validate(String status, JsonNode result)`，实现类各自声明自己负责的 `executor` 字符串，由 Spring 自动收集成注册表（`ResultValidatorRegistry`）。注册表在启动时装配：同一个 `executor` 被两个实现声明则启动即失败；某个 `executor` 没有实现时，入站提交按平台缺陷处理，返回 500。

校验器只约束结果体的形状，不碰 `worker_id`、租约、幂等——那些是公共协议校验与归属判定的职责。`status`（`ok` / `error`）作为入参下传，因为「`ok` 必须有某个字段」这类规则只能看着 `status` 判；校验器不改 `status`，也不决定任务终态。校验不通过抛 `BadRequestException`，一律 400，文案由校验器给出。两个实现：

- `swebench_generate`：`status = ok` 要求 `result.model_patch` 是字符串（允许空串——空补丁是有效结果，判分任务靠它组装输入），`status = error` 不做要求。不要求 `instance_id`、不与任务载荷比对，其余字段一律不校验、未知字段放行。
- `swebench_judge`：`status = ok` 要求 `result.resolved` 是布尔值，`status = error` 不做要求。不要求 `instance_id`、不与任务载荷比对，其余字段一律不校验、未知字段放行。

避免使用：校验插件、结果校验接口（指代协议端点时会混淆）。

## 租约（lease）

平台授予某个 worker 独占执行某任务的时限，默认 60 秒（配置项 `agentlab.claim.lease-seconds`）。领取时随任务信封的 `lease_seconds` 下发，同时落成任务记录的 `lease_expires_at`（`claimed_at + lease_seconds`，由数据库时钟计算）；此后每次心跳把 `lease_expires_at` 重置为 `NOW(3) + lease_seconds`，`claimed_at` 保持首次领取时刻不变，续租无上限（不设最长执行时长、不设最大续租次数）。

`lease_seconds` 不落库：它始终取当下的配置值，不是任务固有属性。**续租之后 `lease_expires_at - claimed_at` 不再等于 `lease_seconds`**，库里的两列推不出当前租约时长，别再用「两列之差」反推或断言租约参数。

租约到期即按「过期回收」的规则翻成 `expired`（还能再领一次）或 `exhausted`（尝试耗尽，终态）；`expired` 行回到可领取队列，立即可被任何 worker 重领（对上一次领它的 worker 同样开放），没有退避延迟。

避免使用：超时（会与 worker 本地的 `task_timeout` 混淆）、锁定。

## 心跳（heartbeat）

worker 执行期间调用 `POST /api/tasks/{task_id}/heartbeat` 续租，请求体需要 `{"worker_id": ..., "attempt": ...}`（缺失 / `worker_id` 非字符串或空串或超长 / `attempt` 非整数或小于 1 一律 400，多余字段忽略），响应只有 `{"lease_seconds": ...}`。heartbeat 只续租，不携带进度、不携带结果，也不因取消而中断正在跑的任务。

心跳的判定顺序固定：行不存在 404；不是 `claimed`（`expired` / `succeeded` / `failed` / `exhausted` / `pending`）一律 410，不看 `worker_id`；仍是 `claimed` 但 `lease_expires_at` 已过期一律 410，并按「到期回收」规则惰性刷成 `expired` 或 `exhausted`；请求 `attempt` 小于当前 → 410（旧执行，租约已让给新 attempt）；`attempt` 大于当前 → 409「执行编号冲突」；`attempt` 相等且 `worker_id` 不一致 → 409「任务不属于该 worker」；只有 `attempt` 与 `worker_id` 都对且未过期才续租 200。过期仍优先于归属，但归属判定现在要 `attempt` 与 `worker_id` 两项都对。数据库不可用统一 503。

避免使用：进度上报、保活。

## 过期回收（lease expiry）

租约到期的 `claimed` 行按 `attempt` 一次定死落点，写这条转换的路径有两条，同时生效：心跳路径上的被动判定（见「心跳」），以及每进程一个的补充扫描器——周期硬编码 5 秒，每次执行一条条件 UPDATE，天然多实例安全，不加分布式锁。

- `attempt < 3`：落 `expired`，行回到可领取队列，等待下一次领取。
- `attempt = 3`：落 `exhausted`（终态，不可领、不可续租、不可提交，一律 410）。

两条路径写的是同一个结果，谁先到都等价。**`expired` 行 `attempt` 只可能是 1 或 2**：到期回收条件 UPDATE 用 `CASE WHEN attempt >= 3 THEN 'exhausted' ELSE 'expired' END` 一步决定，不先写 `expired` 再转 `exhausted`，因此不存在「已耗尽却仍可领」的窗口。

`expired` 与 `exhausted` 的行**保留** `worker_id` / `claimed_at` / `lease_expires_at` 三列（数据库 CHECK：`claimed`、`expired`、`succeeded`、`failed`、`exhausted` 三列非空，`pending` 三列全空）。重领时这三列被新一次的领取覆盖，旧归属不留档。不写「已过期但仍保留 `claimed` 状态」的行：过期是可被数据库观察到的状态，不是读者脑子里的判断。

避免使用：超时回收、失效清理、租约释放、重投（本轮是「回到可领取队列」，不是重新入队一条新行）。

## agent 配置（agent config）

按 `agent_config_id` 由平台维护、供 worker 解析的配置。当前覆盖工具集（`tools`）、安全开关（`path_guard`、`kernel_sandbox`）与上下文治理（`window`、`compression_threshold`、`truncation`、`summary`、`recall`），其它维度按需扩展。

所有字段可缺省，worker 对缺失字段回退本地默认值；只有 `tools` 为空数组视为错误。

`agent_config_id` 是平台生成的带连字符 UUID（`CHAR(36)`），由服务端赋值，调用方不可指定。

避免使用：智能体参数、模型配置（指代整个 agent 行为时）、消融配置。

## 配置删除保护（config delete protection）

只要 `task` 表或 `experiment` 表存在引用该 `agent_config_id` 的行（无论任务状态、无论实验是否完成），管理端删除配置就返回 409，错误体为 `ApiResult`，文案沿用「agent 配置已被 N 个任务引用，禁止删除」（计数为两类引用之和）。数据库用 `ON DELETE RESTRICT` 外键兜底，避免并发创建实验 / 任务时漏检。判分任务的 `agent_config_id` 为 `null`，不参与任务侧计数；但判分任务仍带 `experiment_id`，实验那一行已把引用计上。

避免使用：引用检查、级联删除。

## 管理视图（admin view）

agent 配置面向人和管理端前端的输出形状：`agent_config_id`、`name`、`description`、`config`、`created_at`、`updated_at`，挂在 `/api/admin/agent-configs` 下，响应包 `ApiResult`。列表项省略 `config`，只在新增与详情里出现。

单独说「管理视图」时只指 agent 配置；任务的管理端形状叫「任务管理视图」，两者不要混用。

避免使用：管理端配置（与 worker 视图混淆）、完整配置（列表其实不含 config）。

## 任务管理视图（task admin view）

任务面向管理端的输出形状，挂在 `/api/admin/tasks` 下，响应包 `ApiResult`。列表项只有 `task_id`、`agent_config_id`、`dataset_id`、`instance_id`、`experiment_id`、`repetition`、`source_task_id`、`executor`、`status`、`attempt`、`created_at`、`updated_at`；详情再加 `payload`。`status` 取值含 `exhausted`。判分任务的 `agent_config_id` 为 `null`，`source_task_id` 指向来源生成任务的编号；生成任务的 `source_task_id` 为 `null`。本轮起列表项与详情都带 `experiment_id` 与 `repetition`（判分任务两者继承来源生成任务），但不加按 `experiment_id` 的列表过滤参数。列表不分执行器过滤，生成与判分任务一同返回。不含 `agent_config_name`，也不含 `lease_seconds`。

避免使用：任务详情（列表也叫详情时）、任务视图（会与任务信封混淆）。

## worker 视图（worker view）

agent 配置面向 worker 的输出形状：只有 `agent_config_id` 与 `config` 两个字段，由 `GET /api/agent-configs/{agent_config_id}` 返回，响应不包装、不允许额外字段（`contracts/schemas/agent-config.schema.json` 的 `additionalProperties: false`）。`name` / `description` 永不出现在 worker 视图里——worker 只认执行参数，不认管理元数据。

两种视图读同一行数据，但字段集各不相同，不要合并。任务的下发形状不叫 worker 视图，叫任务信封。

避免使用：解析视图、配置快照。

## 结果视图（task result view）

执行结果面向管理端的输出形状，挂在 `GET /api/admin/tasks/{task_id}/result` 下，响应包 `ApiResult`。字段集等于 `task_result` 表的三列：`task_id`、`result`、`completed_at`，其中 `result` 原样回显。不按执行器分强类型视图，也不定义执行器专属字段。不含 `status`（看任务管理视图里的 `task.status`），不含 `worker_id`（看任务管理视图的归属）。任务不存在、或任务存在但尚未完成（`pending` / `claimed` / `expired` / `exhausted`）一律 404「任务结果不存在」。

结果视图不并进任务管理视图：详情保持只带 `payload`，结果要单独一次请求，避免给每一条任务详情都背上一份结果体。

避免使用：任务结果视图（会与任务管理视图混淆）、结果详情。

## 结果体（result）

complete 请求体里的 `result` 子对象，承载执行器产出的全部字段（`swebench_generate` 是 `instance_id`、`model_patch`、`error`、`steps`、`tokens`、`total_cost`、`duration_seconds` 这些）。平台在协议层只要求它是 JSON 对象，不列举也不解释其中的键；具体有哪些键由该执行器的结果校验器决定。落库时原样存进 `task_result.result` 这一列，管理端原样回显。

顶层的 `status` 与 `worker_id` 不属于结果体：前者是平台的任务级事实，后者是归属。

避免使用：结果载荷（与「载荷」混淆）、结果数据、实例结果。~~单层结果~~、扁平结果（这两个旧术语随本次重构废弃，complete 请求体现在是嵌套形状）。

## 数据集（dataset）

`dataset` 表的一行，声明平台「有哪些数据集」：`id`（可读 slug，主键，如 `swebenchlite`）、`name`（展示名，如 `SWE-bench Lite`）、`revision`（数据版本，Lite 取 HF 快照 commit `b0dde1093fe417d83b7184254edf8199c1f0dff5`）、`instance_count`（样本数量，写入方随导入一并落定，不做触发器重算）。`dataset.revision` 是数据集版本，**不是**实例行里的 `version`（那是仓库版本，如 `4.3`），两者不要互换。

本轮不给管理端提供数据集或实例的增删改入口，只落表、由导入脚本写入、提供只读接口。

避免使用：数据集元数据表、数据集目录（会与「目录」文件系统含义混淆）、benchmark。

## 数据集实例（dataset instance）

`dataset_instance` 表的一行，是某数据集中的一个 SWE-bench 实例：`id`（主键，形如 `swebenchlite:astropy__astropy-12907`，即 `<dataset_id>:<instance_id>`）、`dataset_id`（所属数据集，外键）、`instance_id`（数据集内的实例编号，如 `astropy__astropy-12907`，同数据集内唯一）、`data`（`JSON`，**不含** gold `patch` 的完整原始样本，16 字段）。

`data` 是生成与判分共用的同一份载荷底本：创建实验展开生成任务时解析 `data` 写进 `task.payload`，管理端按实验触发判分时再解析同一个 `data` 并加来源结果中的 `model_patch`。`task` 以 `dataset_id` + `instance_id` 两列记住实例；claim 与 complete 都不回查 `dataset_instance`，只有管理端触发判分时按这两列回查一次。

避免使用：数据集样本表（与「样本」下发的载荷混淆）、实例表、测试用例。

## 实验（experiment）

`experiment` 表的一行，是「用同一份配置、在同一个数据集上、取前 N 条实例、每条重复 R 轮」这一整组任务的分组单位：`experiment_id`（平台生成的 UUID，主键）、`name`（实验名称，必填、允许重名）、`description`（可空）、`agent_config_id`（引用的配置，外键 RESTRICT，纳入配置删除保护）、`dataset_id`（引用的数据集，外键 RESTRICT）、`instance_count`（N，取前 N 条）、`repetitions`（R，每条实例的重复轮数）、`status`（`running` / `completed`）、`created_at`、`completed_at`（完成为空）。

实验**没有草稿态、没有单独的「发布」动作**：`POST /api/admin/experiments` 创建即在同一个事务里展开全部任务，创建即 `running`（没有 `pending`）。`started_at` 字段已从需求里删除，因为创建即启动、`started_at` 恒等于 `created_at`。

**展开规则**：取该数据集 `instance_id` 升序的前 N 条实例（字典序，与数据集实例分页一致，不随机），每条实例生成 R 条生成任务（`repetition` 1..R），共 N×R 条，全部 `pending`、`attempt = 0`、`executor = swebench_generate`，载荷由该实例的 `data` 解析而来。判分任务**不预建**；管理端在实验完成后按实验触发判分时创建，并继承生成任务的 `experiment_id` 与 `repetition`。

**完成态**：`ExperimentCompletionSweeper`（`@Scheduled`，周期 5s 写死，异常只记日志）用一条条件 UPDATE，把「该实验下所有任务都已终态（`succeeded` / `failed` / `exhausted`）」的 `running` 实验翻成 `completed` 并落 `completed_at`。生成任务全失败也算完成，不要求存在成功任务。`completed` 表示生成阶段完成；判分任务只在 `completed` 后追加，不改变实验状态，也不触发重新打开。

**管理端接口**：`POST /api/admin/experiments`（创建即展开，201 返回实验字段）、`GET /api/admin/experiments`（分页，`page` / `size` 夹紧规则同任务列表，按 `created_at` 倒序）与 `POST /api/admin/experiments/{experiment_id}/judge`（管理端在实验完成后按实验触发判分）。**不做实验详情**，也不做实验的删除 / 取消 / 重跑；要看某个实验的任务，用任务列表（不带 `experiment_id` 过滤参数，本轮也不加）。而 `POST /api/admin/tasks`（独立创建单个任务）**已删除**——任务只能由实验产生。

**错误码约定**：`agent_config_id` 为空 / `dataset_id` 为空 / `name` 为空 / `instance_count < 1` / `repetitions < 1` → 400；配置不存在 → 404「agent 配置不存在」；数据集不存在 → 404「数据集不存在」；`instance_count` 超过该数据集在 `dataset_instance` 里的**实际行数** → 400（校验基准是实际行数，不是 `dataset.instance_count`）。

避免使用：批次（会与任务批次混淆）、实验轮次（`repetition` 是每实例的重复轮次，不是实验分组）、job。

## 重复轮次（repetition）

`task.repetition` 列，整数，从 1 开始，上界是该实验的 `repetitions`（R）。它表示「同一实验、同一实例的第几轮独立执行」：R 条同实例任务彼此是**独立创建**的任务，各自有自己的 `task_id`、`attempt` 计数与终态，互不重领。

判分任务继承来源生成任务的 `repetition`（同一个值），因为判分是那一轮生成的一部分。

**`repetition` 与 `attempt` 是两件事，不要混**：`repetition` 是「建了几条互相独立的任务」（实验展开时定下、永不改写），`attempt` 是「同一条任务被领取了几次」（重试计数，由 claim 递增）。`task.experiment_id` 与 `task.repetition` 两列均 NOT NULL（任务只能由实验展开）。

不加唯一约束（如 `UNIQUE(experiment_id, instance_id, repetition)`）：发布只在创建时跑一次，重复展开在应用层已不存在；`experiment_id` + `repetition` 也不进 worker 通信协议与任务信封。

避免使用：重试轮次（与 `attempt` 的重试混淆）、试验次数、run（口头说法）。

## 夹具（test fixture）

测试里为造出前置数据而共用的构造代码（`TestDatasets` / `TestExperiments` / `TestConfigs` / `TestTasks`），区别于被测生产代码。夹具直接写 JDBC，不复用生产的实体与 mapper：夹具要能造出生产路径造不出来的行（任意状态、已过期的租约、故意违规的取值），而这些行一旦经过生产代码就会被校验与默认值改写。夹具集中在单点列清单上，`task` / `agent_config` / `dataset_instance` / `experiment` 加列时只改夹具一处。

避免使用：辅助方法、mock 数据、utils。

## 任务构造器（task builder）

测试里造 `task` 行（含按状态派生列值的预设：`pending` / `claimed` / `finished` / `exhausted` / `judge`）的唯一入口，即 `TestTasks`。显式设过的列一律优先，按状态派生的默认值只补没设过的列；故意违规的用例用列级覆盖（含显式置空）或 raw 入口（完整 SQL 文本 + 参数）。调用方传 `instance_id` 即得到同形的 16 字段载荷，不需要自己拼 payload。

避免使用：task helper、工厂。

## 本轮范围（this round）

本轮交付 **取消生成完成时自动判分，改为管理端按实验主动触发判分，并抽出通用任务提交接口**。

**取消自动判分**：生成任务结果回传只落终态与结果，不再创建判分任务；响应体只含 `{"accepted": true}`，删除 `judge_task_id`。通用结果回传不再读取数据集实例、不组装判分输入、不依赖 SWE 判分规则。

**管理端按实验触发判分**：新增 `POST /api/admin/experiments/{experiment_id}/judge`，无请求体，返回管理端包装体 `{experiment_id, judge_task_ids}`（只含本次实际新建的判分任务编号）。仅 `completed` 实验可选，实验不存在 404、未完成 409；没有可新建来源时返回 200 与空列表。只为该实验下 `succeeded` 的 `swebench_generate` 任务（含空 `model_patch`）创建判分任务，`failed`、`exhausted` 与判分任务自身不参与；来源已有判分任务（无论状态）就跳过，只补建缺失的。同一实验的选择在事务内串行化，重复或并发触发最多一次请求新建任务。判分任务继承来源的 `experiment_id`、`repetition`、`dataset_id`、`instance_id`，`agent_config_id` 为 `null`，`pending`、`attempt = 0`，载荷为数据集实例 16 字段样本加上来源结果中的 `model_patch`；任一来源组装不出判分输入时整个请求失败，不新建任何判分任务。判分不改变实验状态，也不新增实验或任务视图字段与过滤。

**通用任务提交接口**：抽出与 Benchmark 无关的批量任务提交接口，实验展开与判分创建都经它落库；接口接收通用任务描述（`experiment_id`、`repetition`、`agent_config_id`、`dataset_id`、`instance_id`、`executor`、`payload`、可选 `source_task_id`），`executor` 与 `payload` 对其不透明，只做通用字段校验与同一事务内批量落库。SWE 业务模块负责挑选可判分来源、读取并确认 `model_patch`、组装判分载荷。本轮只把通用化做到代码接口边界，不改变数据库约束与接口契约中的 `executor` 枚举，不新增表结构或数据迁移。

**明确不在本轮**：重判与 `failed` / `exhausted` 判分任务的重置、按任务粒度触发、一次选择多个实验、实验或任务视图新增判分状态与过滤、前端页面。旧数据中自动生成的判分任务仍算已有判分任务，选择时跳过，不做清理。

## 历史轮次（实验层级）

本轮交付 **引入实验层级：实验表 + 任务归属实验与重复轮次**。

**新表 `experiment`**：`experiment_id`（CHAR(36) 主键，UUID）、`name`（VARCHAR(128) 非空，允许重名）、`description`（TEXT 可空）、`agent_config_id`（CHAR(36)，外键 `ON DELETE RESTRICT`，纳入配置删除保护）、`dataset_id`（VARCHAR(64)，外键 `ON DELETE RESTRICT`）、`instance_count`（INT，取前 N 条）、`repetitions`（INT，每条实例的重复轮数）、`status`（VARCHAR(32)，CHECK 只允许 `running` / `completed`）、`created_at`（DATETIME(6)）、`completed_at`（DATETIME(6) 可空）。需求里的 `started_at` **已删除**（创建即 `running`，恒等于 `created_at`），需求里的 `pending` 状态也不做。列表索引按 `created_at` 倒序分页。

**`task` 加两列**：`experiment_id`（CHAR(36)，外键 → `experiment(experiment_id)` `ON DELETE RESTRICT`）与 `repetition`（INT），**两列都 NOT NULL**——需求原文写的是「允许为空 / 独立任务允许为空」，但本轮同时取消了独立创建任务的入口（删掉 `POST /api/admin/tasks`），任务只能由实验展开，因此没有无实验的任务。不加额外 CHECK（`repetition >= 1` 与「两列成对可空」都不加），也不加 `UNIQUE(experiment_id, instance_id, repetition)`：展开只在创建时跑一次。两列加进管理端任务列表项与详情，**不进 worker 通信协议与任务信封**（`task-envelope.schema.json`、claim/heartbeat/complete 全不变），worker 侧无需改动。

**接口收敛**：删掉 `POST /api/admin/tasks`（Controller 的 POST、`CreateTaskRequest`、`TaskService.create`、openapi 的该 path 与 `TaskCreateIntegrationTest` 一并处理）；新增 `POST /api/admin/experiments`（创建即在同一事务里展开 N×R 条生成任务，201 返回实验字段）与 `GET /api/admin/experiments`（分页，`page` / `size` 夹紧与 `PageResult` 形状同任务列表，按 `created_at` 倒序，列表项即实验字段全部）。**不做实验详情**，也不做实验的删除 / 取消 / 重跑，不加按 `experiment_id` 过滤任务列表的参数；任务管理端其余接口（列表 / 详情 / 结果）与路径不变。

**校验与错误码**：请求体 `name` / `agent_config_id` / `dataset_id` 必填，`instance_count >= 1`、`repetitions >= 1`，缺失或越界 400；配置不存在 404「agent 配置不存在」；数据集不存在 404「数据集不存在」；`instance_count` 超过该数据集在 `dataset_instance` 里的**实际行数** 400（不读 `dataset.instance_count`）。不设 N×R 的人工上限。

**展开**：取该数据集 `instance_id` 升序前 N 条实例，每条实例展 R 条生成任务（`repetition` 1..R），全部 `pending`、`attempt = 0`、`executor = swebench_generate`，载荷直接复制各自实例的 `data`。判分任务不预建；本轮起改为管理端在实验完成后按实验触发，并继承 `experiment_id` 与同一条 `repetition`。

**完成态**：新建 `ExperimentCompletionSweeper`（`@Scheduled` 周期 5s 写死，异常只记日志不外抛，仿 `TaskLeaseSweeper`），一条条件 UPDATE 把「该实验下所有 `task` 行都已终态（`succeeded` / `failed` / `exhausted`）」的 `running` 实验翻成 `completed` 并由数据库时钟落 `completed_at`；生成任务全失败也算完成。

**配置删除保护扩到实验**：`countByAgentConfigId` 一并统计 `experiment.agent_config_id`，文案沿用、计数为两类引用之和；数据库侧 `experiment.agent_config_id` 外键 `ON DELETE RESTRICT` 兜底。

**迁移**：新迁移里先清空 `task_result` 再清空 `task`（开发阶段不为过期持久化内容作兼容：旧任务没有 `experiment_id` / `repetition`，两列又要 NOT NULL）。

**明确不在本轮**：前端页面、实验详情 / 列表过滤 / 删除 / 取消 / 重跑 / 重判、`dataset.instance_count` 的自动维护、给 `task` 加唯一约束、MyCode worker 任何改动（协议、信封、执行器都不变）。

## 历史轮次（数据集层级）

上一轮交付 **引入数据集表与数据集实例表，并修复判分载荷缺字段**。

**两张新表 + 任务关联。** 新建 `dataset`（`id` / `name` / `revision` / `instance_count`）与 `dataset_instance`（`id` / `dataset_id` / `instance_id` / `data` JSON）；`task` 新增 `dataset_id` + `instance_id` 两列（外键 `task.dataset_id -> dataset(id) ON DELETE RESTRICT`，不建到 `dataset_instance` 的复合外键），管理端任务管理视图的列表项与详情都带这两列。本轮迁移顺带清空旧 `task_result` / `task` 行（旧行没有数据集关联，载荷字段集也已变更）。

**载荷固定为 16 字段（生成）/ 17 字段（判分）。** 生成载荷 = `dataset_instance.data` 的 16 个字段：`instance_id`、`image`、`problem_statement`、`eval_script`、`test_patch`、`FAIL_TO_PASS`、`PASS_TO_PASS`、`repo`、`version`、`log_parser`、`eval_type`、`base_commit`、`environment_setup_commit`、`created_at`、`difficulty`、`hints_text`；判分载荷 = 这 16 个 + `model_patch`。补进判分载荷的关键四字段是 `repo`、`version`、`log_parser`、`eval_type`——官方 harness 的 `make_test_spec` 硬读它们，缺了直接 `KeyError 'repo'`。**`test_files` 从载荷与契约中删除**（Lite 数据集无此字段）；`hints_text` 与 `difficulty` 允许空串、`FAIL_TO_PASS` / `PASS_TO_PASS` 允许空数组（元素必须非空字符串），其余字符串字段非空。gold `patch` 在导入时即从 `data` 剔除，永不入库、永不下发。两份载荷校验器同步改为这 16 / 17 字段白名单、拒绝未知字段。

**数据流：写入时解析；claim 不回查，管理端触发判分时回查一次。** 管理端 `POST /api/admin/tasks` 入参从 `{agent_config_id, payload}` 改为 `{agent_config_id, dataset_id, instance_id}`（旧 `payload` 字段不再支持、被忽略）：平台查 `dataset_instance`、解析 `data` 落成 `task.payload`。管理端按实验触发判分时，平台按来源任务的 `(dataset_id, instance_id)` 再读一次同一实例、解析 `data` 加 `model_patch` 落成判分任务载荷。请求缺 `dataset_id` / `instance_id` 400；实例不存在 404「数据集实例不存在」；配置不存在保持 404。

**只读查询接口。** `GET /api/admin/datasets` 返回全量列表不分页，字段 `id / name / revision / instance_count`，按 `id` 升序；`GET /api/admin/datasets/{id}/instances` 分页（`page` / `size` 口径与任务列表一致、`PageResult` 形状），列表项只含 `id / dataset_id / instance_id`（不带 `data`），按 `instance_id` 升序，数据集不存在 404。本轮**不做**数据集与实例的增删改接口。

**导入。** 仓库根 `scripts/import_swebench_lite.py`（跑在 `agent_env`，用 `datasets` 读本机 HF 缓存快照，生成 SQL 经 `mysql` 客户端执行），幂等可重跑；导入 Lite test split 全部 300 例，`id = swebenchlite`、`name = SWE-bench Lite`、`revision = b0dde1093fe417d83b7184254edf8199c1f0dff5`、`instance_count = 300`。本地 `agentlab` 库先 drop 重建，再由后端启动时 Flyway 从 V1 跑到最新（旧 `demo_user` 数据丢弃）。

**明确不在本轮**：数据集 / 实例的任何增删改接口与前端页面、`instance_count` 的自动维护、`(name, revision)` 唯一约束、`dataset_instance` 上 `(dataset_id, instance_id)` 到 `task` 的复合外键、MyCode worker 代码（`swebench_judge` 已能消费 16 字段 + `model_patch`，不改）。

历史记录（“生成任务自动入队判分任务”已被本轮取代）：当时 `task` 表新增 `source_task_id`（可空、自引用外键 `ON DELETE RESTRICT`、`UNIQUE(source_task_id)`）与一条 CHECK（`executor = swebench_judge` ⇔ `source_task_id IS NOT NULL`）；`agent_config_id` 从 NOT NULL 放开为可空（外键保留），判分任务该列为 `null`；V8 迁移只加列与约束、不清空旧行（已有行都是生成任务，`source_task_id` 自然为 `null`）；当时 complete 响应体带 `judge_task_id`，判分任务在生成 complete 的同一事务内创建；后来判分载荷改为按数据集实例重读并扩为 17 字段，结果校验器收敛与载荷校验器的去留见 ADR 0014。当前触发方式、响应形状与判分任务定义见「判分任务」「执行结果」与「本轮范围（this round）」。


避免使用：MVP、最小可用版本（过泛）。
