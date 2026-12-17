# 评审：引入数据集与实例表，任务载荷按实例解析为 16 / 17 字段，并新增 mock worker

对照：spec `docs/sdlc/feat/task-dataset/spec.md`、`docs/sdlc/feat/task-dataset/issues/` 下 8 张票、`develop`（`3bb1cd25`）..HEAD 的 diff（2 个提交，75 个文件）。

## 结论

有条件通过：方向与实现基本对齐 spec，但 V10 迁移在已有判分任务的库上会失败、CI 的 compose 冒烟仍按旧接口创建任务，合并前必须修掉；其余问题改法明确，不阻塞。

## 必须修（阻塞）

- [ ] [bug] 库中存在判分任务及其来源生成任务时，V10 的 `DELETE FROM task` 会因自引用外键 `fk_task_source_task`（RESTRICT）报 1451，Flyway 迁移失败、后端起不来 — `backend/src/main/resources/db/migration/V10__add_task_dataset_instance.sql:6`；影响：已有库升级被卡死，且 MySQL 下 DDL 隐式提交，失败后需人工修库；怎么改：在删全表之前先删判分任务（`DELETE FROM task WHERE source_task_id IS NOT NULL;`），再 `DELETE FROM task;`，或迁移段显式关闭/恢复 `FOREIGN_KEY_CHECKS`。
- [ ] [测试] CI 的 compose 冒烟仍用旧请求体创建任务（只给 `agent_config_id` 与 `payload`，且 `payload` 含已删除的 `test_files`），也没有先写入任何数据集实例 — `.github/workflows/ci.yml:141`；影响：合并后 `compose-smoke` 在「建任务」一步稳定拿到 400「dataset_id 必填」，CI 变红；怎么改：在容器内先插入一条 `dataset` + `dataset_instance`（`mysql` 客户端即可），请求体改为 `{agent_config_id, dataset_id, instance_id}`，并同步调整后续对 `payload` 的断言。
- [ ] [测试] mock worker 端到端用例的清理把同一数据集的生成任务与判分任务放在一条 `DELETE` 里，生成任务 `task_id` 字典序较小时触发同样的自引用外键 1451，用例约一半概率在 `@AfterEach` 失败 — `backend/src/test/java/com/agentlab/MockWorkerEndToEndIntegrationTest.java:66`；影响：新增的端到端用例随机挂；怎么改：先 `delete from task where source_task_id is not null and dataset_id = ?`，再删该数据集剩余任务。

## 建议修（不阻塞）

- [ ] [质量] 误提交 Python 字节码生成物，且 `.gitignore` 没有 `__pycache__/`、`*.pyc` 规则 — `scripts/__pycache__/mock_worker.cpython-312.pyc:1`；影响：二进制污染 diff、跨 Python 版本产生无意义冲突；怎么改：移出版本库并在 `.gitignore` 补规则。
- [ ] [需求] 术语表仍按九字段 / 八字段描述现行载荷并保留 `test_files`，任务管理视图也没写 `dataset_id` / `instance_id` — `GLOSSARY.md:103`（另见 `:115`、`:125`、`:127`、`:7`、`:223`）；影响：与票 06「契约说明文档同步去掉『载荷八字段』『`test_files`』等失效表述」不符，会误导 worker 对接；怎么改：按 16 / 17 字段与两张新表同步现行术语条目，历史轮次段落标明是旧轮次。
- [ ] [需求] 契约校验脚本没有加载或校验 `CreateTaskRequest`，票 06 要求的「创建任务缺 `dataset_id` / `instance_id`」反向用例实际不存在 — `contracts/validate.py:142`；影响：`ALL PASS` 守不住本轮新入参约束（删掉 required 字段脚本仍绿）；怎么改：把 `CreateTaskRequest` 拆成独立 schema 或从 openapi 加载，补缺 `dataset_id`、缺 `instance_id` 的 `_reject` 用例。
- [ ] [需求] `CreateTaskRequest` 声明 `additionalProperties: false`，与接口描述「多余字段宽松忽略」、后端 Jackson 忽略策略、`legacyPayloadFieldIsIgnored` 用例直接矛盾 — `contracts/openapi.yaml:697`；影响：按契约校验请求的客户端会拒绝实际合法的请求（含旧 `payload` 的请求后端回 201）；怎么改：改为允许额外属性（或删除该键），或反向收紧实现与规格并改测试。
- [ ] [测试] 原创建任务用例中「载荷缺字段 400」「字段类型错误 400」「`instance_id` 格式不合规 400」「空串与空数组可接受」被整段删除，替换后只剩未知字段 `patch` 一条 — `backend/src/test/java/com/agentlab/TaskCreateIntegrationTest.java:211`；影响：票 02 要求「既有行为断言不变」，`SwebenchPayloadValidator` 的这些分支此后再无后端断言（生成载荷混入 `model_patch` 也未测）；怎么改：改写为向 `dataset_instance.data` 写入对应坏/好样本后调创建接口断言 400 / 201。
- [ ] [测试] complete 的判分入队回滚用例只构造了缺字段样本，spec 测试决策点名的「实例 `data` 混入未知字段（如 `patch`）时 400 且整次提交回滚」没有对应测试 — `backend/src/test/java/com/agentlab/JudgeTaskAutoEnqueueIntegrationTest.java:121`；影响：若判分校验器放行 `patch`，现用例仍通过；怎么改：先建合法生成任务，再把实例 `data` 更新为 16 字段加 `patch`，complete 后断言 400、生成任务仍 `claimed`、无结果行与判分任务。
- [ ] [测试] 判分信封用例只断言 `model_patch` 与 `instance_id` 两个值，没有断言 claim 透出的载荷恰好 17 字段、无 `test_files` / `patch` — `backend/src/test/java/com/agentlab/JudgeTaskLifecycleIntegrationTest.java:79`；影响：spec 测试决策「claim 接口：生成 16 字段、判分 17 字段，均无 `test_files`、无 `patch`」在 claim 侧无断言守护；怎么改：对该用例的 `payload` 补 `containsOnlyKeys`（17 字段）与 `doesNotContainKeys`。
- [ ] [测试] mock worker 失败路径诊断会挂死，且跳过条件不完整：超时分支对仍在运行、无限循环的 worker 子进程调用 `readAllBytes()` 会一直等 EOF；`findPython()` 只检查可执行不看 `requests`，与跳过文案不符 — `backend/src/test/java/com/agentlab/MockWorkerEndToEndIntegrationTest.java:193`（另见 `:76`、`:243`）；影响：链路失败时 CI 卡住而不是报错，缺 `requests` 时也不按预期跳过；怎么改：把子进程输出重定向到临时文件、超时后读文件，并在 `findPython()` 里实际探测 `import requests`。
- [ ] [测试] 导入幂等用例在找不到 `agent_env` 或本机 HF 缓存 arrow 时静默跳过，CI 上没有这两个私有前置条件 — `backend/src/test/java/com/agentlab/ImportSwebenchLiteIntegrationTest.java:62`、`:66`；影响：票 03「跑两遍仍是 300 条」在 CI 显示 skipped 而不是被执行；怎么改：把前置条件变成显式准备步骤或独立 CI job，缺失时失败而非 `assumeTrue` 跳过。
- [ ] [需求] `dataset_instance.id` 定义为 `VARCHAR(192)`，但按 `<dataset_id>`（64）+ `:` + `<instance_id>`（128）最长 193 字符，边界组合在严格模式下插不进去 — `backend/src/main/resources/db/migration/V9__create_dataset_and_instance.sql:22`；影响：列约束与同表两列的长度上限不一致；怎么改：扩到 `VARCHAR(193)`，或在 schema 测试补最大长度组合断言。

## 需求完成度

| 需求 | 结论 | 证据 |
| --- | --- | --- |
| 01 数据集 / 实例两张表与只读查询 | 已实现 | `V9__create_dataset_and_instance.sql`、`AdminDatasetController.java`、`DatasetService.java`；`DatasetSchemaIntegrationTest`、`AdminDatasetReadIntegrationTest` |
| 02 生成 16 / 判分 17 字段白名单 | 已实现（测试断言缺失，见建议） | `SwebenchPayloadValidator.java:30`、`SwebenchJudgePayloadValidator.java:29`、契约 schema；`TaskCreateIntegrationTest:211` 只覆盖未知字段 |
| 03 SWE-bench Lite 300 例幂等导入 | 已实现 | `scripts/import_swebench_lite.py:96`、`:133`；`ImportSwebenchLiteIntegrationTest`（CI 上会跳过） |
| 04 任务绑定实例、创建时解析载荷 | 做了一半 | 创建与视图已改（`TaskService.java:66`、`CreateTaskRequest.java`）；迁移清旧行在已有判分任务的库上失败（V10:6） |
| 05 判分入队按同一实例重读 | 已实现 | `TaskCompleteService.java:211`；`JudgeTaskAutoEnqueueIntegrationTest.judgePayloadComesFromDatasetInstanceReread` |
| 06 契约与示例对齐 | 做了一半 | 信封 schema 与示例已对齐；`GLOSSARY.md` 旧表述未清、`validate.py` 缺创建任务反向用例、`CreateTaskRequest` 与忽略多余字段矛盾 |
| 07 mock worker 脚本 | 已实现 | `scripts/mock_worker.py` 主循环、心跳、`--fail` / `--empty-patch`；无对应开关测试 |
| 08 mock worker 端到端与本地库 | 做了一半 | 链路用例已覆盖（`MockWorkerEndToEndIntegrationTest.java:116`）；清理存在自引用外键随机失败；本地库只读查得 V10 成功、`swebenchlite` 300 条、生成 + 判分任务各 1 条 succeeded（是否由 mock worker 冒烟产生待人工确认） |

没被要求的多余改动：`scripts/__pycache__/mock_worker.cpython-312.pyc`（见建议）；`scripts/mock_worker.py` 额外提供 `--count` / `--poll-interval`（无副作用，可保留）。

## 已核对，不成立

- `dataset_instance` 未建 `(dataset_id, instance_id)` 唯一键、`selectOne` 可能多行：spec 明确只靠主键拼法保证唯一、不建复合唯一键，数据集只读由导入脚本写入，不单列。
- `TaskCompleteService` 回读不到实例时抛 `IllegalStateException`：spec 明确「入队回读时实例不存在的窗口不作专门处理分支」，不单列。
- JSON Schema `minLength: 1` 与后端 `isBlank()` 对纯空白字符串口径不一致：旧字段契约本来就是这一写法，本轮新字段沿用；属既有约定，不单列。
- mock worker 心跳收到 5xx 后等待一个心跳间隔再试：仍在重试，未发现必然丢结果的确定路径；是否要按 issue 07 做更严格退避计入「未覆盖」供人工拍板。

## 怎么验证

```bash
/usr/bin/python3 contracts/validate.py
cd backend && ./mvnw verify          # 需 Docker / Testcontainers；现有 target/surefire-reports 为 237 tests、0 failures、0 skipped
# 复现 V10：临时库按 V1..V9 建表，插入一条生成任务与一条 source_task_id 指向它的判分任务，
# 让生成任务 task_id 字典序小于判分任务，再执行 V10，可复现 ERROR 1451 fk_task_source_task
# 复现 e2e 清理：同构造下执行 DELETE FROM task WHERE dataset_id = '...'，同样报 1451
```

## 未覆盖

- 本会话未独立重跑 Java 集成测试（工具环境无法写 Maven 本地仓库 / 未跑 Docker）；测试结论基于源码与现有 surefire 报告，合并前仍需在可运行环境重跑。
- 本地 `agentlab` 库只读核对了数据与 Flyway 记录，「drop 重建过程」「用管理端接口实际查到」「是否由 mock worker 冒烟产生」无法从库确认。
- `TaskService.create` 校验顺序与 spec 不一致：spec 数据流写「校验请求与配置存在 → 查实例解析载荷」，实现先查实例、校验载荷、最后查配置，两者同时非法时错误码优先级不同；是否必须严格按 spec 顺序待人工拍板。
