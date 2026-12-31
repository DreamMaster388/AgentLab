# 0013 实验层级：任务只能由实验展开，`experiment_id` 与 `repetition` 均为 NOT NULL

- 状态：已接受（2026-12-17）；判分任务的触发方式已由 [ADR 0015](0015-manual-experiment-judge-and-generic-task-submission.md) 改为管理端按实验触发

平台新增 `experiment` 表作为一组任务的分组与发布单位：一条实验 = 一份 `agent_config_id` + 一个 `dataset_id` + 取前 N 条实例（`instance_count`）+ 每条实例重复 R 轮（`repetitions`）。`POST /api/admin/experiments` 创建即在同一个事务里展开 N×R 条 `swebench_generate` 任务（`instance_id` 升序 × `repetition` 1..R），每行带 `experiment_id` 与 `repetition`；判分任务不预建，当前由管理端在实验完成后按实验触发并继承同一对值（见 ADR 0015）。实验状态 `running` / `completed`，`completed` 由新建的 `ExperimentCompletionSweeper`（`@Scheduled` 5s，一条条件 UPDATE）在该实验下所有任务都落终态（`succeeded` / `failed` / `exhausted`）时写入。

**为什么删掉 `POST /api/admin/tasks`、把 `task.experiment_id` / `task.repetition` 改成 NOT NULL。** 需求原文写的是这两列「允许为空，独立任务允许为空」，但访谈中决定取消独立创建任务的入口：既然任务只能由实验展开，「无实验的任务」这个状态就没有任何产生路径，留着可空只会造出一个协议上存在、代码里永不出现的分支，并且让「每个实验的所有任务都已终态」这条完成态判据多一种 NULL 情形要考虑。代价是管理端不能再用一个接口手工下发单条任务（要单条就跑一条 N=1、R=1 的实验），且迁移必须清空旧 `task` 行（旧行没有实验归属，两列又 NOT NULL）。日后若要恢复独立任务，得把这两列的 NOT NULL 放开并补一条 CHECK 绑成对，属于一次回退成本不低的表结构变更——这是真实取舍，故记于此。

**为什么实验没有草稿态与单独的「发布」动作，也没有 `started_at`。** 创建接口必然带齐全部参数，没有「先存着后补参数」的需求；做成草稿 + publish 两步就得维护一个中间态和幂等 / 重发语义，而展开是一次性不可重复的动作。既然创建即展开、创建即算开始，`started_at` 恒等于 `created_at`，留一列冗余时间只会给「两者不同」制造解释空间，因此从需求字段里删除。

**为什么 `repetition` 与 `attempt` 是两列而不是复用。** `repetition` 是「同一实例建了第几条互相独立的任务」（创建时定下、永不改写、每行有独立 `task_id`），`attempt` 是「同一条任务被领取了几次」（claim 递增、硬编码上限 3、与状态 CHECK 绑死）。一个实验第 2 轮的生成任务被重领到 `attempt = 2`，这是正常的两层计数，合并后无法区分「第 2 轮实验」与「第 2 次重试」。代价是 `task` 多一列且判分任务要继承它。

**为什么不给 `task` 加 `UNIQUE(experiment_id, instance_id, repetition)`、也不设 N×R 上限。** 展开只在创建事务里跑一次，事务外没有任何重发入口，「同实验同实例同轮次两行」没有产生路径，加唯一键要付索引维护与「worker 想重跑就得先删行」的约束成本；反过来 N×R 的规模由使用者决定（量表插入慢是慢，但原子性由单事务保证），人工阈值会在上线后被调高，与 `Task.MAX_ATTEMPTS` 不做配置项是同一个理由。代价是这两条不变量只能靠发布逻辑自觉，而不是数据库兜底。

**为什么 `task.experiment_id` 不参与 worker 协议。** worker 只认 `executor` 与载荷，`experiment_id` / `repetition` 是平台侧的分组与统计字段，下发它们就得同步 MyCode 的 worker 仓库与信封 schema，而本轮承诺不改 worker（协议、信封、执行器均不动）。判分任务继承这两个值，所以「某个实验的进展」在库里一次查询可得，无需 worker 回传。

**代价汇总**：新增一张表与一个周期扫描器、`task` 多两列 + 一个外键、管理端少一个创建任务的入口、旧任务数据必须清空、配置删除保护的引用计数扩到两类引用。这些对外可观测（表结构、接口集、删除保护的 409 计数）的变更回退成本高，且不看本记录很难解释「为什么 `experiment_id` NOT NULL」和「为什么没有草稿态」，因此留档。
