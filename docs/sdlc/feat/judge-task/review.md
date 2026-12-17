# 评审：生成任务成功后自动入队判分任务，并补齐契约

对照：`docs/sdlc/feat/judge-task/spec.md`、5 张票、`c16a51a..HEAD` 的 diff（2 个提交，51 个文件）。

## 结论

有条件通过：自动入队、complete / claim、数据库约束和管理端溯源都按规格实现，未发现主代码运行时缺陷；票 05 有两处契约验收未做完，补齐后可以合。

## 必须修（阻塞）

- [ ] [需求] 管理端任务列表与详情没有进 OpenAPI — `contracts/openapi.yaml:263`；影响：票 05 要求把 `attempt`、`source_task_id` 等按实现补齐，现在契约只有结果查询端点，外部按契约看不到新增字段；怎么改：补 `GET /api/admin/tasks` 与 `GET /api/admin/tasks/{task_id}` 及对应 schema（含可为空的 `agent_config_id`、`source_task_id`、`attempt`）。
- [ ] [需求] 缺少「响应缺 `judge_task_id`」的反向校验 — `contracts/validate.py:149`；影响：票 05 明确要求这条反向用例，现在 `CompleteResponse` 只存在于 `openapi.yaml`，脚本不读它，删掉 `required` 里的 `judge_task_id` 仍会输出 `ALL PASS`；怎么改：把 `CompleteResponse` 抽成可被脚本校验的 schema，或让脚本读取 OpenAPI 定义，并加一条缺 `judge_task_id` 必须被拒绝的断言。

## 建议修（不阻塞）

- [ ] [需求] 判分信封示例没有原样复制生成载荷 — `contracts/examples/task-envelope/astropy-12907-judge.json:8`；影响：同一个 `instance_id` 的判分示例截短了 `problem_statement`、`eval_script`、`test_patch`、`PASS_TO_PASS`，与「生成载荷八字段原样加 `model_patch`」不符，worker 对照示例可能误以为这些字段可裁剪；怎么改：复制生成示例的八字段，只追加 `model_patch`。
- [ ] [测试] 管理端 seam 没有走 complete 自动入队 — `backend/src/test/java/com/agentlab/JudgeTaskAdminViewIntegrationTest.java:39`；影响：spec 测试决策要求「生成 `ok` 提交后列表与详情里出现两条任务」，当前用例用 SQL 直插判分任务，入队与视图的联动未被一起验证；怎么改：对生成任务调用 complete 提交 `ok`，再断言列表和详情里两条任务的字段。
- [ ] [测试] 判分任务没有续租与过期回收用例 — `backend/src/test/java/com/agentlab/TaskHeartbeatIntegrationTest.java:293`；影响：票 04 要求判分任务与生成任务走同一套租约和耗尽规则，现有心跳/扫描测试只造 `swebench_generate` 行，判分行被区别对待时无法发现；怎么改：让夹具支持执行器参数，补 `swebench_judge` 的续租、过期转 `expired`、`attempt = 3` 过期转 `exhausted` 断言。
- [ ] [测试] 「执行器没有校验器」的端到端用例被删掉了 — `backend/src/test/java/com/agentlab/ResultValidatorRegistryStartupIntegrationTest.java:42`；影响：只剩直接调用注册表的单元断言，complete 接口的 500 映射和事务回滚失去回归保护，而 `TaskCompleteResultValidatorIntegrationTest` 的类注释仍宣称覆盖 500；怎么改：补一条走 complete 接口的用例，构造未知执行器的 `claimed` 任务，断言 500 且任务状态、结果行不变。
- [ ] [测试] 「判分结果不回写配置」没有断言 — `backend/src/test/java/com/agentlab/JudgeTaskLifecycleIntegrationTest.java:155`；影响：用例名和票 04 都包含配置，但只快照并比对了生成任务行，若判分完成误改配置行不会失败；怎么改：在判分前后各读一次来源任务引用的 `agent_config` 行并做整行比对。
- [ ] [质量] 判分载荷校验器复制了生成载荷校验器整段规则 — `backend/src/main/java/com/agentlab/validation/SwebenchJudgePayloadValidator.java:27`；影响：正则、必填键循环、未知键循环和四个辅助方法与 `SwebenchPayloadValidator` 基本逐行相同，后续改生成载荷规则要手工同步两处；怎么改：抽出按字段清单参数化的共享校验逻辑或基类，判分校验器只追加 `model_patch`（可讨论）。

## 需求完成度

| 需求 | 结论 | 证据 |
| --- | --- | --- |
| R1 迁移新增 `source_task_id`、放开 `agent_config_id` 可空，并由外键 / CHECK / UNIQUE 兜底（票 01） | 已实现 | `V8__add_source_task_id_and_nullable_agent_config.sql:5`；`JudgeTaskSchemaIntegrationTest` |
| R2 管理端列表与详情返回 `source_task_id`，配置删除保护不计判分任务（票 01） | 已实现 | `AdminTaskSummary.java:24`、`AdminTaskView.java:24`、`TaskService.java:133`；`JudgeTaskAdminViewIntegrationTest` |
| R3 生成 `ok` 提交要求字符串 `model_patch`，`error` 不要求，`instance_id` 规则不变（票 02） | 已实现 | `SwebenchGenerateResultValidator.java:42`；`GenerateModelPatchGateIntegrationTest` |
| R4 生成 `ok` 在同一事务内落终态、结果和判分任务，触发范围与幂等编号按表执行（票 03） | 已实现 | `TaskCompleteService.java:170`、`:201`；`JudgeTaskAutoEnqueueIntegrationTest` |
| R5 判分任务可领取、信封可空配置、结果按 `resolved` 校验、完成后不再入队（票 04） | 已实现 | `TaskClaimService.java:185`、`SwebenchJudgeResultValidator.java:27`；`JudgeTaskLifecycleIntegrationTest` |
| R6 契约与示例按实现对齐（票 05） | 做了一半 | 信封、capability、结果 schema、complete 响应和示例已更新，管理端任务 schema 与 `judge_task_id` 反向用例缺失，见必须修 |
| R7 spec 测试决策中的管理端 seam | 做了一半 | 入队与视图各有测试，但没有「生成 `ok` 后列表出现两条任务」的端到端用例，见建议修 |

## 怎么验证

```bash
cd backend && ./mvnw -B -ntp test
python3 contracts/validate.py
```

本次评审跑了全量 225 个测试，0 失败；`contracts/validate.py` 输出 `ALL PASS`。

## 未覆盖

MyCode worker 的判分执行与前端页面按 spec 不在本轮范围，未审。
