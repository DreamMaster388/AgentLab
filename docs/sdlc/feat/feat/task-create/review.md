# 评审：任务创建、列表/详情与配置删除保护

对照：spec、4 张票、`ff8a8cc..HEAD` 的 diff（2 个提交，28 个文件，+1629/−31）。基点 `ff8a8cc` 是 `develop` 上本分支的分叉点。

## 结论

有条件通过：spec 与票里的功能全部落地，65 个集成测试、契约校验和本地冒烟脚本都通过；但两处错误路径仍返回 500——分页参数非法、建任务与删配置并发——修掉并补上分页与字段级错误文案的回归测试后即可合。

> 修复复核（2026-12-14）：两处阻塞项已修并验证，见文末「修复复核」；当前 HEAD 可合。

## 必须修（阻塞）

- [x] [bug] `page` / `size` 非数字或超出 int 时返回 500 — `backend/src/main/java/com/agentlab/controller/admin/AdminTaskController.java:39`；影响：`GET /api/admin/tasks?page=abc`、`?size=abc`、`?page=99999999999` 都报「服务器内部错误」，一个手误查询参数就 500；怎么改：在 `GlobalExceptionHandler` 增加 `MethodArgumentTypeMismatchException` → 400，或参数改收 `String`、解析失败回退默认值。
- [x] [bug] 并发「建任务」与「删配置」时建任务返回 500 — `backend/src/main/java/com/agentlab/service/TaskService.java:74`；影响：`selectById` 与 `insert` 之间配置被删，外键 1452 落到兜底 500（本机 60 次并发实测 56 次创建 500、任务不落库），管理员无法判断该重试还是换配置；怎么改：在 `insert` 外包 `DataIntegrityViolationException` 并翻译成 404「agent 配置不存在」（或对配置行 `SELECT ... FOR UPDATE` 消灭窗口）；spec 明确不把该竞态纳入自动测试，修完用并发脚本回归即可。

## 建议修（不阻塞）

- [ ] [test] 分页只验证第 1 页与回显值 — `backend/src/test/java/com/agentlab/TaskListAndDetailIntegrationTest.java:46`；影响：`findPage` 若忽略页码或上限，现有 8 个列表用例仍全绿；怎么改：建 5 条后请求 `page=2&size=2` 断言与第 1 页不相交，再请求 `page=99` 断言 `items=[]`、`total=5`，并补 21/101 条数据断言默认 20 条、上限 100 条。
- [ ] [test] 载荷反例不校验 `code=400` 与字段级文案 — `backend/src/test/java/com/agentlab/TaskCreateIntegrationTest.java:294`；影响：把校验器文案统一改成「请求不合法」仍通过，规格的「失败返回 400，文案按字段给出」没有被验证；怎么改：helper 断言 `code==400`，每个反例传期望字段名并断言 `message` 含该字段，再补顶层缺 `agent_config_id` / `payload` 的用例。
- [ ] [test] 空表列表与非 pending 状态引用没有用例 — `backend/src/test/java/com/agentlab/TaskListAndDetailIntegrationTest.java:32`、`backend/src/test/java/com/agentlab/AgentConfigDeleteProtectionIntegrationTest.java:34`；影响：票 02 的「空表返回空列表与总数 0」和票 03 的「任意状态的任务引用都阻止删除」缺少回归保护（补充验证已确认当前行为正确）；怎么改：加空表用例，并用直接 SQL 把一条任务改成 `claimed` 后断言 409。
- [ ] [test] 同一毫秒创建时排序断言可能偶发失败 — `backend/src/test/java/com/agentlab/TaskListAndDetailIntegrationTest.java:88`；影响：`created_at` 只到毫秒，服务用随机 `task_id` 兜底，`containsExactlyElementsOf(reversed)` 把创建顺序当成同毫秒次序；怎么改：断言 `created_at` 非严格递增，或先写入三个不同毫秒。
- [ ] [test] 表结构用例只查存在性，未验证默认值与 CHECK 实际生效 — `backend/src/test/java/com/agentlab/TaskSchemaIntegrationTest.java:79`、`:126`；影响：迁移漏掉 `CURRENT_TIMESTAMP(3)` / `ON UPDATE`，或 CHECK 写成恒真，用例仍通过；怎么改：断言 `is_nullable=NO`、默认值与 `extra`，并直接插入非法 `status` / `executor` 断言被数据库拒绝。
- [ ] [contract] 校验器比契约更严：拒绝纯空白字符串 — `backend/src/main/java/com/agentlab/validation/SwebenchPayloadValidator.java:76`；影响：契约 `minLength: 1` 接受 `" "`，后端却返回 400，spec 的「规则对齐任务信封契约」不成立；怎么改：把 `isBlank()` 改为 `isEmpty()`，或在 ADR 0004 明确写「拒绝纯空白」并同步 spec。
- [ ] [quality] 删除方法的 Javadoc 与实现相反 — `backend/src/main/java/com/agentlab/service/AgentConfigService.java:101`；影响：注释说「返回受影响行数而不是先查再删」，实现已先统计再删，维护者可能把下一段的外键兜底当冗余删掉；怎么改：删掉旧句，只保留「先统计引用数，删除失败由外键兜底，故不包事务」。
- [ ] [quality] 分页常量与夹紧逻辑重复，`DEFAULT_PAGE_SIZE` 无人引用 — `backend/src/main/java/com/agentlab/service/TaskService.java:39`、`backend/src/main/java/com/agentlab/service/AgentConfigService.java:95`；影响：默认值/上限各有两份，改一处会分叉；怎么改：抽一个共用分页工具，controller 与两个 service 共用。
- [ ] [test/doc] `AgentConfigSchemaIntegrationTest` 仍声称「库里只有 agent_config 与迁移历史」 — `backend/src/test/java/com/agentlab/AgentConfigSchemaIntegrationTest.java:48`；影响：V2 已建 `task` 表，名字误导，且该用例发现不了 `task` 表缺失；怎么改：改 DisplayName/方法名，并让表清单断言包含 `task`。

## 需求完成度

| 需求 | 结论 | 证据 |
| --- | --- | --- |
| R1 task 表七列、主键、外键、队列/列表索引、状态与执行器 CHECK | 已实现 | `backend/src/main/resources/db/migration/V2__create_task.sql:2-24`；`TaskSchemaIntegrationTest#taskColumnsMatchSpec` 等 |
| R2 直接 SQL 删除被引用的配置失败 | 已实现 | `V2__create_task.sql:18-19`；`TaskSchemaIntegrationTest#directSqlDeleteOfReferencedConfigFails` |
| R3 创建返回 201、UUID、pending、swebench_generate、服务端时间戳、载荷键一致 | 已实现 | `AdminTaskController.java:31-35`、`TaskService.java:67-77`；`TaskCreateIntegrationTest#createReturns201AndFullTaskView` |
| R4 请求体只认 `agent_config_id` 与 `payload`，额外字段忽略 | 已实现 | `CreateTaskRequest.java:17-22`；`TaskCreateIntegrationTest#extraBodyFieldsAreIgnored` |
| R5 缺字段、未知字段含 gold `patch`、类型错误、实例编号格式错误返回 400；空串与空数组接受 | 已实现 | `SwebenchPayloadValidator.java:35-68`；`TaskCreateIntegrationTest` 的四个反例与 `#emptyValuesAreAccepted`（纯空白口径见建议） |
| R6 配置不存在返回 404 且不落行 | 已实现 | `TaskService.java:62-65`；`TaskCreateIntegrationTest#missingConfigReturns404AndNoRow`；payload 先于配置存在性校验，spec 未规定优先级，待人工确认 |
| R7 重复提交产生两条任务、不做幂等 | 已实现 | `TaskService.java:68`；`TaskCreateIntegrationTest#duplicateSubmissionCreatesTwoTasks` |
| R8 手写校验器、无 JSON Schema 依赖 | 已实现 | `SwebenchPayloadValidator.java`；`backend/pom.xml` 未新增依赖 |
| R9 分页默认 1/20、上限 100、越界夹紧 | 已实现 | `AdminTaskController.java:39-40`、`TaskService.java:91-93`；`TaskListAndDetailIntegrationTest#listReturnsPagingEnvelopeWithDefaults`、`#outOfRangeParamsAreClamped` |
| R10 按 `created_at` 倒序、列表只出六个元数据字段 | 已实现 | `TaskService.java:96-99`、`AdminTaskSummary.java:15-39`；`TaskListAndDetailIntegrationTest#listItemsAreMetadataOnly`、`#listIsOrderedByCreatedAtDesc`（同毫秒测试风险见建议） |
| R11 只提供分页、不提供过滤；空表返回空列表与总数 0 | 已实现 | `AdminTaskController.java:37-42`；空表路径由分页查询自然返回，缺专门用例 |
| R12 详情返回列表字段加 `payload`；不存在 404 | 已实现 | `AdminTaskView.java:17-43`、`AdminTaskController.java:44-50`；`TaskListAndDetailIntegrationTest#detailIncludesPayload`、`#missingTaskReturns404` |
| R13 列表/详情成功与失败都用包装体 | 已实现 | `GlobalExceptionHandler.java:35-47`、`:76-86`；`TaskListAndDetailIntegrationTest#missingTaskReturns404` |
| R14 任意状态引用时删除返回 409、`code=409`、文案含数量 | 已实现 | `AgentConfigService.java:109-121`；`AgentConfigDeleteProtectionIntegrationTest#deleteReferencedConfigReturns409`（现有用例只覆盖 pending） |
| R15 引用数准确，同一配置两条任务时 N=2 | 已实现 | `AgentConfigDeleteProtectionIntegrationTest#referenceCountIsAccurate` |
| R16 无引用时删除成功、行消失、worker 视图 404；冲突时行仍在 | 已实现 | `AgentConfigDeleteProtectionIntegrationTest#deleteUnreferencedConfigStillWorks`、`#configRowSurvivesConflict` |
| R17 删除不存在的配置返回 404 | 已实现 | `AgentConfigDeleteProtectionIntegrationTest#deleteMissingConfigReturns404`；既有 `AdminAgentConfigDeleteIntegrationTest#secondDeleteReturns404` |
| R18 既有配置新增/列表/详情/worker 视图行为不变 | 已实现 | 本分支只改删除路径；65 个集成测试全部通过 |
| R19 服务层先统计、外键兜底、撞车捕获为 409 | 已实现 | `AgentConfigService.java:109-120`；删除侧并发已手工验证，spec 明确不测该竞态 |
| R20 README 补三条任务接口与响应形状 | 已实现 | `README.md:183-193` |
| R21 README 补迁移说明与新增测试清单 | 已实现 | `README.md:94-101`、`:125-135` |
| R22 README 说明配置删除保护 | 已实现 | `README.md:193` |
| R23 CI compose 冒烟按建配置 → 建任务 → 列表/详情 → 409 → 无引用删除成功 | 已实现 | `.github/workflows/ci.yml:139-217`；本机按该脚本对本地实例跑通（exit 0） |
| R24 contracts 的 openapi 与示例未改、契约校验仍通过 | 已实现 | `git diff ff8a8cc..HEAD -- contracts` 为空；`python3 contracts/validate.py` 输出 `ALL PASS` |

## 没被要求的多余改动

未发现需要拦下的多余改动。README 目录树补 `dto/`、`validation/` 无害；GLOSSARY 对既有条目的改写是任务定义从「信封」改为「记录」后的术语同步，spec 也以它为依据。

## 已核对，不成立

- 「缺 Service 单测、payload 校验器单测、Mapper SQL 测试」不报：spec 的「不测」明确排除这些层，测试只走 HTTP + 真实 MySQL。
- 「Jackson 接受重复键与 JSON 尾随内容」不报：spec 的「严格校验」只约束 payload 的字段集与类型，未要求 JSON 语法层严格。
- 「终态任务也阻止删除配置」不报：spec 与 ADR 0005 明确要求「无论任务状态如何」。
- 「管理端任务接口没有 `@Valid`」不报：仓库没有强制注解校验，`agent_config_id` 已返回 400，只是文案风格与配置接口不同，属于可讨论项。
- 「`status` / `executor` 用裸 String、测试夹具重复」不报：属于设计偏好，未造成行为错误，本轮规格也未要求枚举类型。

## 怎么验证

```bash
# 65 个集成测试，真实 MySQL + Flyway + HTTP
cd backend && ./mvnw test

# 契约与示例
python3 contracts/validate.py

# 两处 500（先 docker compose up -d --build）
curl -s -o /dev/null -w '%{http_code}\n' 'http://127.0.0.1:8080/api/admin/tasks?page=abc'          # 期望 400，当前 500
curl -s -o /dev/null -w '%{http_code}\n' 'http://127.0.0.1:8080/api/admin/tasks?size=99999999999'  # 当前 500
```

并发复现：在同一配置上同时发 `POST /api/admin/tasks` 与 `DELETE /api/admin/agent-configs/{id}`；修复前可稳定看到创建 500，修复后 60 次实测为 404（配置已删）或 201 + 删除 409（任务已落库），无 500。

## 修复复核

两处阻塞项已修并验证：

- `GlobalExceptionHandler` 新增 `MethodArgumentTypeMismatchException` → 400；`page=abc`、`size=abc`、`page=99999999999` 实测 400，回归用例 `TaskListAndDetailIntegrationTest#malformedPagingParamsReturn400`。
- `TaskService.create` 捕获 `fk_task_agent_config` 的 MySQL 1452 并翻译为 404「agent 配置不存在」；60 次并发 POST/DELETE 实测 3 次 201+409、57 次 404+200，无 500。

验证：`mvn test` 66 个测试全部通过（新增 1 个分页参数用例）；并发脚本在本地真实 MySQL 上执行后，容器与临时后端已清理。

## 未覆盖

- 未在 GitHub Actions 上跑完整 CI；只在本地按 `ci.yml` 的 Probe endpoints 脚本跑通（exit 0），Docker 容器已清理。
- 并发创建/删除仍未纳入自动测试（spec 明确不测）；修复后手工 60 次并发验证无 500，但长期回归仍依赖并发脚本。
- 分页在同一毫秒内的次序规格未定义；实现用 `task_id` 兜底，测试建议已提。
- 前端、claim/complete、任务取消/删除不在本轮范围。
- 两处 500 已修并完成回归，见「修复复核」。
