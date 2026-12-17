# Spec: 生成成功后自动入队判分任务

本轮只写差异。任务生命周期、`attempt` / 租约 / 过期回收、complete 的公共判定顺序与按执行器分派的结果校验器继续有效，见 `contracts/openapi.yaml`、`docs/sdlc/refactor/task-result-envelope/spec.md` 与 `docs/sdlc/feat/task-lease/spec.md`。术语见 `GLOSSARY.md`，取舍见 `docs/adr/0011-judge-task-auto-enqueue.md`。

## 问题

worker 交回补丁后就断线了：平台拿到一份 `model_patch`，没有任何机制把它变成「跑一遍官方 harness 判分」的工作项，操作者只能手工拼一条判分任务。而手工拼出来的判分任务和生成任务没有关联，事后无法从一条判分结果追回它是哪个生成任务产出的补丁。同时生成的 `ok` 提交只要 `result.instance_id` 对得上就收，`model_patch` 缺失也会入队，判分方能拿到的输入没有保证。

## 方案

生成任务提交 `status = ok` 时，平台在同一个 complete 事务里把生成任务刷成终态、把结果入库、并插入一条新的 `swebench_judge` 任务。判分任务是独立的一条任务行，有自己的 `task_id`、载荷（生成载荷八字段原样加上刚产出的 `model_patch`）、租约、`attempt`、worker 归属与结果，直接走现有的 claim / heartbeat / complete。`source_task_id` 把判分任务指回它的来源生成任务。没有任何主动创建判分任务的入口；生成 `ok` 但 `model_patch` 不是字符串时整次提交被 400 拒绝。complete 响应多一个 `judge_task_id`。

## 用户故事

1. 作为平台运维者，我想生成成功后判分任务自动出现在队列里，以便不必手工补一条任务就能拿到判分结果。
2. 作为管理端使用者，我想从一条判分任务看出它来自哪个生成任务，以便补丁与判分结论能对上号。
3. 作为管理端使用者，我想在生成任务列表里同时看到生成与判分两类任务，以便一次查完一条实例的完整链路。
4. 作为平台维护者，我想一次生成提交要么全部生效、要么完全不留痕迹，以便不出现「终态已落但没有判分任务」这种无法自修复的中间态。
5. 作为 worker 运维者，我想 `model_patch` 缺失的 `ok` 提交被直接拒绝，以便判分任务不会拿到一份没有补丁的输入。
6. 作为 worker 运维者，我想重复提交时拿到与首次相同的判分任务编号且不新建第二个判分任务，以便重试不会造出重复判分。

## 实现决策

**触发范围**：生成任务 complete 时按下表决定，没有其它入口。

| 生成提交情况 | 行为 |
| --- | --- |
| `ok`，正常补丁 | 创建判分任务 |
| `ok`，空字符串补丁 | 创建判分任务（空补丁是有效结果） |
| `ok`，缺失 `model_patch` | 拒绝提交 400，整个事务回滚 |
| `ok`，`model_patch` 不是字符串 | 拒绝提交 400，整个事务回滚 |
| `error` | 不创建 |
| 租约过期、旧 `attempt` | 不创建（走既有 410 分支） |
| 重复提交 | 不创建，也不覆盖既有判分任务，只回读它的编号 |
| 判分任务自身 complete | 不创建 |

**同一个事务**：生成任务刷终态、结果插 `task_result`、判分任务插入三件事在一个事务内，锁同一生成任务行；校验器拒绝时整个事务回滚。判分任务入库即 `pending`、`attempt = 0`、归属三列全空，与其它新建任务同形。

**溯源列**：`task.source_task_id` 可空，判分任务指向来源生成任务，生成任务自身为空。数据库约束三层：自引用外键 `ON DELETE RESTRICT`；CHECK 卡死「`executor = swebench_judge` ⇔ `source_task_id IS NOT NULL`」；`UNIQUE(source_task_id)` 保证一个生成任务至多一个判分任务。不加防自引 CHECK。

**判分任务不读配置**：`task.agent_config_id` 从 NOT NULL 放开为可空（外键保留），判分任务为空。判分任务不参与配置删除保护的引用计数。管理端创建入口不变：仍固定 `swebench_generate`、仍要求 `agent_config_id` 必填。

**判分载荷**：生成载荷八字段原样（不重算、不裁剪、不新增环境字段）加上 `model_patch`（从生成结果体拷入）。建判分任务前过一遍独立的载荷校验器（九字段严格、`model_patch` 是字符串可为空串）。两份载荷形状用独立的定义分流，不把 `model_patch` 做成生成载荷的可选字段。

**结果校验器**：接口多一个 `status` 入参（校验器只做形状判断，不改 `status`、不碰归属与终态）。`swebench_generate`：`instance_id` 恒校验；`ok` 还要求 `model_patch` 是字符串（可为空串），`error` 不要求。新增 `swebench_judge`：`instance_id` 恒校验；`ok` 还要求 `resolved` 是布尔值，`error` 只校验 `instance_id`。两个实现都放行未知字段。

**complete 响应**：`judge_task_id` 键总是出现，无判分任务时为 `null`；生成首次 `ok` 返回新任务的编号，幂等重复提交回读同一个编号（反查靠 `UNIQUE(source_task_id)`）。

**任务信封**：`agent_config_id` 键保留但可为 `null`；`source_task_id` 不出现在信封里。载荷定义按 `executor` 分流。

**管理端视图**：列表项与详情都加 `source_task_id`（判分任务给编号，生成任务给 `null`）；列表不加过滤参数，两类任务一同返回。

**迁移**：只加列与约束、不清空已有行（现存行都是生成任务，`source_task_id` 自然为 `null`）。

## 测试决策

五个 seam，均走真实 MySQL 与真实 Flyway。

- **管理端任务接口**：生成 `ok` 提交后列表与详情里出现两条任务，判分任务带 `source_task_id`、`agent_config_id` 为 `null`、`executor` 为 `swebench_judge`；生成任务 `source_task_id` 为 `null`；被引用的配置删除仍 409，判分任务不推高引用数。
- **complete 接口（主行为 seam）**：触发表逐行断言——`ok` 与空补丁各建出一条判分任务且其载荷带对应的 `model_patch`；`model_patch` 缺失/非字符串 400 且任务状态未变、无结果行、无判分任务；`error` 与判分任务自身完成不建；幂等重复提交返回同一 `judge_task_id` 且库里仍只有一条判分任务；响应里 `judge_task_id` 在无判分任务时为 `null`。
- **claim 接口**：只有声明 `swebench_judge` 的 worker 能领到判分任务，信封里 `agent_config_id` 为 `null`、无 `source_task_id`，载荷含 `model_patch`。
- **数据库约束**：CHECK、`UNIQUE`、自引用外键各自拒绝非法写入（判分任务缺来源、生成任务带来源、第二个判分任务、来源任务被删）。
- **契约校验**：schema 与 examples 同时补齐本轮新增与既有未跟上的部分，按最新实现更新，跑 `contracts/validate.py` 通过。

不测：判分 worker 的实际判分流程、worker 侧改造、判分任务领取顺序。

## 不在范围

- 任何主动创建判分任务的入口，含手工重判或 `exhausted` / `failed` 的重推。
- 按 `executor` 或 `source_task_id` 过滤管理端列表。
- 判分结果对生成任务或配置的反向汇总视图。
- 修改 `MyCode` 的 worker 代码（worker 需自行实现 `swebench_judge` 执行器并回传 `resolved`）。
- 前端页面。

## 补充说明

已知限制：一个生成任务至多一个判分任务，本轮没有重判路径；判分任务在管理端列表里与生成任务混排、无过滤（见《不在范围》）。术语见 `GLOSSARY.md` 的「判分任务」「来源生成任务」，取舍见 `docs/adr/0011-judge-task-auto-enqueue.md`。`contracts/schemas` 与 `contracts/examples` 长期未跟上实现，本轮一并对齐。
