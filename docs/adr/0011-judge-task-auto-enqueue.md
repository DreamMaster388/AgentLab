# 0011 判分任务在生成 complete 事务内自动入队

- 状态：已被 [ADR 0015](0015-manual-experiment-judge-and-generic-task-submission.md) 取代（2026-12-30）。本记录保留为历史；判分载荷重复校验曾由 ADR 0014 移除。

生成任务提交 `status = ok` 时自动创建一条 `swebench_judge` 任务，本轮没有任何主动创建判分任务的入口。

**三件事同一个事务。** 「生成任务刷终态」「生成结果插 `task_result`」「插入判分任务」在 complete 的同一个短事务里完成，锁的是同一个生成任务行。这是需求里唯一不可让步的不变量：分成两次写入就会出现「生成 `succeeded` 但没有判分任务」或「有判分任务但生成结果没落库」这两个都不可自动修复的中间态——前者无人会再触发，后者的判分任务会去拷一个不存在的 `model_patch`。校验器拒绝（400）时整个事务回滚，因此不会留下「终态已落、判分任务没建」的半成品。

**判分任务是独立的一条 `task` 行，不是生成任务上的子状态。** 它有自己 `task_id`、`attempt`、租约、worker 归属与 `task_result` 行，直接复用现有 claim / heartbeat / complete 机制：不为判分再造队列、不引入父子事务、不在 `task` 上挂第二组状态列。代价是「一个 SWE-bench 实例」在库里可能有两行，管理端列表要能看出哪行是哪行，因此加 `source_task_id`（自引用外键 `ON DELETE RESTRICT` + `executor = swebench_judge ⇔ source_task_id IS NOT NULL` 的 CHECK + `UNIQUE(source_task_id)` 保证一生成一判分）。选「另起一行」而不是「同一条任务上跑两阶段」，是因为判分与生成由不同 worker、不同能力（`executors` 匹配）执行，共享一行的 `attempt` 与租约会让「判分 worker 领取一条生成任务」这种不可靠语义进入协议。

**判分载荷自包含：生成载荷八字段原样 + `result.model_patch`。** 不改成「只带判分必需子集」也不加新环境字段：复用同一份实例运行集让判分 worker 不必回查平台、也不必理解第二套载荷形状，代价是判分载荷把 `problem_statement` 这类判分用不到的字段一起带下去（一条记录几十 KB，可接受）。`model_patch` 只在生成 `ok` 时才存在，因此它只在判分载荷里出现——两边载荷用两个 `$defs` 分流，而不是把 `model_patch` 做成生成载荷的可选字段（可选字段会让「生成载荷里有 `model_patch`」成为合法状态，等于把判分输入混进生成输入）。生成载荷里不放 `resolved`，判分结果里要求 `ok` 时 `resolved` 是布尔值。

**判分任务 `agent_config_id` 为 null。** 判分不读配置：判分 worker 拿的是官方 harness 与 `image` / `eval_script`，没有 agent 行为可配置。选放开 NOT NULL（保留外键，生成任务仍受 `ON DELETE RESTRICT` 保护、判分任务不参与配置引用计数）而不是「让判分任务继承生成配置」：继承会造出一个永远不被读的列，还可能让「配置被 N 个任务引用」这个计数把判分任务算进去、把用户看不见的引用变成删除阻力。代价是 `agent_config_id` 在所有读路径上都要能是 `null`（信封、管理端视图、删除保护的计数），这一点必须写进契约而不是靠调用方自觉。

**触发范围与拒绝边界按「生成提交情况」表钉死。** `ok`（含空补丁）建、`error` 不建、租约过期/旧 `attempt` 不建、重复提交不建（保留原判分任务、回读它的编号）、判分任务自身完成不建。`ok` 但 `result.model_patch` 缺失或不是字符串**拒绝提交 400** 并回滚整个事务——不「当作空补丁继续」：缺字段是 worker 的 bug，静默按空补丁判分会把「未产出补丁」与「产出了空补丁」两种完全不同的执行结果压成同一个结论。为此结果校验器接口从 `validate(task, result)` 扩成 `validate(task, status, result)`：`status` 下传是因为这类「`ok` 才要求某字段」的规则只能看着 `status` 判，而校验器仍旧只是形状校验、不碰归属与终态。

**`judge_task_id` 恒出现在 complete 响应里（无则为 `null`）。** 键始终出现而不是「没有就省略」：worker 侧不需要区分「字段缺失」与「没有判分任务」，重复提交也能拿到同一个编号（查询靠 `UNIQUE(source_task_id)` 反查）。代价是响应体从 `{accepted}` 变成两个键，`contracts/examples` 与全部 complete 相关测试要同步改。

**没有主动创建入口。** 管理端 `POST /api/admin/tasks` 仍固定 `executor = swebench_generate`（该入口后由 [0013](0013-experiment-layer-and-repetition.md) 删除，任务改为只能由创建实验展开，结论「判分任务没有主动创建入口」不变），不接受手工指定判分任务或 `model_patch`：判分任务的输入只能来自一条已完成的生成结果，放开入口就等于允许「凭空造判分任务」这种平台无法解释来源的行。将来要支持手工重判，那是「在已有判分任务上重置」而不是「新建第二个判分任务」，`UNIQUE(source_task_id)` 现在就把这条路留对了。

代价汇总：一条实例两行、载荷多带一个 `model_patch`、`agent_config_id` 可在全链路为 `null`、校验器接口签名变更、complete 响应多一个键。外部协议（信封的 nullable、complete 响应、判分载荷形状）与数据库约束都变了，回退成本高，且「为什么判分入队挂在 complete 事务里」没有本记录很难看懂，因此留档。
