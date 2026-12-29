# 评审：实验层落地（实验创建展开、实验列表、任务归属实验、判分继承与完成态扫描）

对照：`docs/sdlc/feat/experiment/spec.md`、8 张票、基点 `af3945a` 到当前工作区的未提交改动（0 个提交，47 个已跟踪文件 + 17 项未跟踪文件/目录，含本轮 spec 与票据）。

## 结论

有条件通过：实验表/展开/列表、任务视图、判分继承、完成态扫描和删除保护的核心实现与规格一致，后端 `./mvnw verify` 全绿、契约校验通过；但任务列表删掉了原有的同时间排序兜底、创建实验与删配置并发时会返回 500，另有旧入口 500 与契约 README 未同步，改掉这四处即可合。

## 必须修（阻塞）

- [ ] [bug] 任务列表翻页失去稳定次序 — `backend/src/main/java/com/agentlab/service/TaskService.java:56`；影响：`task.created_at` 只到毫秒，创建实验时同一事务连续插入的 N×R 条任务常共享时间戳，排序只按 `created_at`，删除原有 `task_id` 兜底后分页可能重复或漏任务，也违反票 04「任务列表 / 详情 / 结果的既有路径与行为不变」；怎么改：恢复 `.orderByDesc(Task::getTaskId)` 作为次级排序（实验列表 `ExperimentService.java:154` 同理可补 `experiment_id` 兜底），并补一条同毫秒多条任务翻页不重不漏的测试。
- [ ] [bug] 创建实验与删除配置并发时返回 500 — `backend/src/main/java/com/agentlab/service/ExperimentService.java:119`；影响：`selectById` 确认配置存在后、`insert(experiment)` 前配置被删，外键 `fk_experiment_agent_config` 抛 `DataIntegrityViolationException` 落到兜底 500，而不是规格要求的 404「agent 配置不存在」；旧 `TaskService.create` 专门捕获 MySQL 1452 并翻译，这条迁移丢了该处理；怎么改：在 `experimentMapper.insert` 外包捕获并识别该外键错误，转 `NotFoundException("agent 配置不存在")`（或在写入前锁住配置行）。
- [ ] [bug] 已下线的 `POST /api/admin/tasks` 返回 500 — `backend/src/main/java/com/agentlab/common/GlobalExceptionHandler.java:86`；影响：该路径仍有 GET 映射，旧调用方的 POST 抛 `HttpRequestMethodNotSupportedException`，被 `Exception.class` 兜底成 500「服务器内部错误」，而规格要求落到 405 或 404，`TaskCreateIntegrationTest.java:48` 只断言非 2xx 把这个 500 掩盖了；怎么改：为 `HttpRequestMethodNotSupportedException` 增加处理器返回 405 包装体（或让它走 Spring 默认解析），并把旧入口测试收紧为断言 405/404。
- [ ] [需求] 契约 README 未同步 — `contracts/README.md:24`；影响：端点表仍把已删除的 `POST /api/admin/tasks` 列为可用接口并写着旧入参，同时缺少 `POST/GET /api/admin/experiments` 两行，第 25 行任务列表字段说明也没补 `experiment_id` / `repetition`，违反票 08「仓库文档里描述被删接口的地方（建任务入参、可创建任务的入口表述）同步更新为实验口径」；怎么改：按 `contracts/openapi.yaml` 重写该端点表，删旧建任务行、补两条实验路径与新字段。

## 建议修（不阻塞）

- [ ] [bug] 超长实验名或描述返回 500 — `backend/src/main/java/com/agentlab/service/ExperimentService.java:72`；影响：`name` 超过 128 字符或 `description` 超过 TEXT 上限时写库抛异常落 500，而同仓库配置创建用 `@Size(max=128)` 在入站拦成 400，且 DTO 注释声称字段级校验在服务层做；怎么改：在 `requireText` 之外补长度校验，超限抛带受控文案的 `BadRequestException`。
- [ ] [测试] 迁移清空旧行的用例并未验证迁移 — `backend/src/test/java/com/agentlab/ExperimentSchemaIntegrationTest.java:183`；影响：用例在已完成 V11 的库上造行再手抄 DELETE，且 `experiment_id is null` 因列 NOT NULL 恒为 0；即使迁移漏删旧行也显示通过，同时清空全库任务破坏用例隔离；怎么改：从迁移到 V10 的独立库插入旧 `task_result` 与旧 `task`（含判分任务引用生成任务），再升到 V11 后断言两表已清空，或删掉该误导用例。
- [ ] [测试] 回滚用例只覆盖了写库前校验 — `backend/src/test/java/com/agentlab/ExperimentCreateIntegrationTest.java:186`；影响：坏载荷在 `ExperimentService.java:101` 写库前就被拒，事务回滚路径从未被触发，票 02 要求的「展开失败时整条实验与全部任务都不落库（含写库冲突）」没有回归保护；怎么改：构造实验行或前几条任务已写入后在第 k 条失败（触发数据库约束或注入写库异常），断言实验与任务都不留行。
- [ ] [测试] 实验列表分页断言偏松 — `backend/src/test/java/com/agentlab/ExperimentListIntegrationTest.java:58`、`:113`；影响：`size=-1` 只断言为正数、分页只请求第 1 页且 `total` 用 `>= 3`，实现忽略页码或算错总数仍全绿；怎么改：断言夹紧后的精确值 1，补第 2 页与两页不重叠、精确 `total` 的断言。
- [ ] [测试] 轮次字段只验证了第 1 轮 — `backend/src/test/java/com/agentlab/TaskCreateIntegrationTest.java:70`；影响：R=2 的实验里仍只断言 `repetition` 为 1，若视图把轮次固定写成 1 或映射错列不会失败；怎么改：对同一实验的两条任务分别断言轮次 1 和 2。
- [ ] [质量] 创建实验的方法用两个平行列表按下标对齐，且一个方法承担六件事 — `backend/src/main/java/com/agentlab/service/ExperimentService.java:102`；影响：增删或重排 `instances` / `payloads` 会静默错位，展开步骤难以单独测试（可讨论）；怎么改：合成「实例 + 载荷」单一结构列表，并把双层展开循环抽成独立方法。
- [ ] [质量] 测试夹具 Javadoc 指向不存在的方法 — `backend/src/test/java/com/agentlab/TestDatasets.java:18`；影响：`TestExperiments#ensure(JdbcTemplate, String)` 不存在，读者找不到夹具入口，且两个夹具类互相调用形成隐藏副作用；怎么改：把链接改为 `TestExperiments#ensureShared(JdbcTemplate)`，并整理夹具入口。
- [ ] [文档] 删除保护 ADR 与术语表历史段仍是旧口径 — `docs/adr/0005-agent-config-delete-protection.md:5`、`GLOSSARY.md:327`；影响：ADR 0005 只写 `task` 引用，未记录本轮扩到实验引用；GLOSSARY「上一轮已交付」仍以现况语气描述已下线的 `POST /api/admin/tasks` 入参；怎么改：ADR 追加「后由 0013 扩展为任务与实验引用之和」，GLOSSARY 该句标注接口已下线。

## 需求完成度

| 需求 | 结论 | 证据 |
| --- | --- | --- |
| R1 实验表与任务归属列落库、旧行清空、表结构约束（票 01） | 已实现 | `V11__create_experiment_and_task_columns.sql:10-43`；`ExperimentSchemaIntegrationTest` 各表结构用例（迁移清空用例未真正验证，见建议修） |
| R2 创建实验即展开 N×R 条任务、前 N 条升序、校验与回滚（票 02） | 已实现 | `ExperimentService.java:70-141`；`ExperimentCreateIntegrationTest`（写库冲突回滚缺口见建议修） |
| R3 实验分页列表、按创建时间倒序、参数夹紧与 400（票 03） | 已实现 | `ExperimentService.java:145-160`、`AdminExperimentController.java:36-40`；`ExperimentListIntegrationTest`（分页断言偏松见建议修） |
| R4 任务视图加实验/轮次、下线建任务入口、既有查询不变（票 04） | 做了一半 | 视图两列已实现（`AdminTaskSummary.java:33`、`AdminTaskView.java:33`）；列表排序被改、旧入口 POST 落 500，见必须修 |
| R5 判分任务继承实验与轮次（票 05） | 已实现 | `TaskCompleteService.java:239-241`、`TaskMapper.java:187-188`；`ExperimentJudgeInheritanceIntegrationTest` |
| R6 完成态周期扫描（票 06） | 已实现 | `ExperimentMapper.java:22-34`、`ExperimentCompletionSweeper.java:37-56`；`ExperimentCompletionSweeperIntegrationTest` |
| R7 配置删除保护扩到实验引用（票 07） | 已实现 | `AgentConfigService.java:111-133`；`ExperimentConfigDeleteProtectionIntegrationTest`、`AgentConfigDeleteProtectionIntegrationTest` |
| R8 契约与 CI 冒烟同步（票 08） | 做了一半 | OpenAPI 两路径与两字段、CI 冒烟已改（`contracts/openapi.yaml:267-354`、`.github/workflows/ci.yml:155-213`）；`contracts/README.md` 残留旧端点，见必须修 |

没被要求的多余改动：`ImportSwebenchLiteIntegrationTest.java:150` 新增本机 HF 缓存可读性适配（与本轮无关，无害）；`V11` 新增 `idx_task_experiment`、CI 多一段实验列表断言（服务于扫描与验收，无副作用）。

## 已核对，不成立

- `V11` 先清 `task_result`、再删判分任务、最后删其余任务，删除顺序本身正确（判分任务的自引用外键不会阻塞），只是测试没有证明它，见建议修。
- 配置删除保护的任务数 + 实验数求和、以及删除撞车时捕获外键异常转 409 已核对成立，未发现竞态漏检。
- 任务信封、claim / heartbeat / complete 的 schema 与示例均未变，信封仍只有六个键，worker 侧不受影响。
- 各票的验收测试与既有测试已全量通过，未发现测试通过跳过、删除关键断言来掩盖新增功能缺陷的情况（旧入口 500 与迁移用例的覆盖问题已在上面单列）。

## 怎么验证

```bash
cd backend && ./mvnw -B -ntp verify
python3 contracts/validate.py
```

本次评审实跑后端全量 `./mvnw verify` 通过、`contracts/validate.py` 输出 `ALL PASS`；容器冒烟未在本机运行。

## 未覆盖

`compose-smoke` 容器链路未在本机执行；`MyCode` worker 与前端按 spec 不在本轮范围，未审；创建实验与删配置并发的 500 为代码路径判断，未做并发压测复现。
