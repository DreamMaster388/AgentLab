# 评审：任务完成（complete）与结果查询

对照：spec、5 张票、`88802c2..HEAD` 的 1 个提交（设计文档）与工作区未提交的实现改动（共 29 个文件）。基点 `88802c2` 是 `develop` 上本分支的分叉点。

## 结论

有条件通过（修复复核见文末）：结果落库、归属/租约/`instance_id` 判定、事务与过期扫描串行化、管理端结果查询主体都已落地，本地实跑 54 个相关集成测试全部通过。但有三处阻塞项需要先修：已完成任务的同 worker 重复提交仍比对 `instance_id`（返回 409，违反票 03「不比对内容」）；`steps` 等字段超出列范围时会静默溢出或变成永久 503；`contracts/openapi.yaml` 漏了管理端结果查询路径且 503 说明未包含 complete。

## 必须修（阻塞）

- [x] [bug] 已完成任务的同 worker 重复提交比对 `instance_id`，不同则返回 409 — `backend/src/main/java/com/agentlab/service/TaskCompleteService.java:110`；影响：票 03 与 spec 补充说明要求「同 worker 重发不同内容仍返回 200 且保留第一次结果」，重试时构造出的请求体只要有内容漂移就会拿到 409，worker 会误判为冲突；`backend/src/test/java/com/agentlab/TaskCompleteIdempotencyIntegrationTest.java:127` 还把 409 固化成了期望；怎么改：已完成且 `worker_id` 一致的分支直接 `yield Outcome.DUPLICATE`，删除 `instance_id` 比较，把该测试改为期望 200 且结果行不变。
- [x] [bug] 校验器只校验非负、不校验落库列可容纳范围，`steps` 溢出会写坏数据，其他字段超限会变成永久 503 — `backend/src/main/java/com/agentlab/service/TaskCompleteService.java:145`、`backend/src/main/java/com/agentlab/service/CompleteResultValidator.java:107`；影响：提交合法的 `steps=2147483648` 会被 `(int)` 截成 `-2147483648` 并返回 200（`steps=4294967296` 存成 0）；`status=error` 的 `error` 超过 64KB、`instance_id` 超过 128 字符、`total_cost` 超出 `DECIMAL(12,4)` 时数据库拒绝，随后被统一翻成 503「任务队列不可用」，worker 会无限重试永远存不进去的结果；怎么改：校验 `steps` ≤ `Integer.MAX_VALUE`、`tokens` 用 `canConvertToLong()` 精确判定、`instance_id` ≤128、`total_cost` 按四舍五入后的 `DECIMAL(12,4)` 范围、`duration_seconds` 为有限数，并对 `error` 与列宽统一（校验 400 或把 `error` 改为 `MEDIUMTEXT`）。
- [x] [需求] `contracts/openapi.yaml` 没有新增管理端结果查询路径与结果视图结构，complete 的 503 说明也漏了 complete — `contracts/openapi.yaml:171`、`contracts/openapi.yaml:308`；影响：票 05 要求契约新增 `GET /api/admin/tasks/{task_id}/result`（管理端包装体、未完成 404、结果视图结构），当前 `paths` 下仍只有 4 个 worker 端点，只有 `contracts/README.md:23` 与 README 记了一行，按契约生成客户端或核对文档时看不到该端点；503 共享说明仍写「本轮请求（claim 或 heartbeat）」，未说明 complete 同义退避；怎么改：在 openapi 补管理端路径、结果视图 schema 与管理端包装体说明，并把 `ServiceUnavailable` 的描述覆盖 complete 与对应 404 文案。

## 建议修（不阻塞）

- [ ] [需求] spec 测试决策与票 02 对「其他 worker 提交已完成任务」的 409/410 结论相反 — `docs/sdlc/feat/task-complete/spec.md:50`（另见 `docs/adr/0008-complete-result-table-and-idempotency.md`、`GLOSSARY.md:175`）；影响：票 02 与 spec 实现决策第 2 条、实现和 `TaskCompleteGuardsIntegrationTest.java:54` 都是 410，spec 测试决策却写「409 覆盖……其他 worker 提交已完成任务」，ADR 与 GLOSSARY 也残留「其他 worker 409」，后来者按文档复核会误判实现；怎么改：统一按票 02 的 410 口径修改 spec 测试决策、ADR 与 GLOSSARY 的对应句子。
- [ ] [需求] `contracts/README.md` 仍写错误体统一为 `{"detail": ...}` — `contracts/README.md:26`；影响：同一文件第 23 行新增的管理端结果查询实际返回管理端包装体错误，读者按这段说明解析会把管理端 404 读成 worker 错误体；怎么改：注明管理端端点错误体为 `ApiResult`，或把该句限定为 worker 端点。
- [ ] [test] 「complete 与过期扫描竞争」用例把租约预置为 `-10` 秒，`complete` 必然走惰性过期分支，`succeeded` 分支永远不可达 — `backend/src/test/java/com/agentlab/TaskCompleteIdempotencyIntegrationTest.java:158`；影响：用例只验证了「任务已过期且无结果行」，删除租约到期校验或破坏有效租约下 complete 先拿锁的路径都能通过，未覆盖票 03 的「终态为 succeeded/failed 时必有结果行」；怎么改：保留过期用例并补两条确定性用例：有效租约任务先 complete 再 `sweepOnce()`（断言 succeeded 且结果 1 行），先 `sweepOnce()` 再 complete（断言 410 且 0 行）。
- [ ] [test] 写失败回滚用例预置同主键结果行，无法验证「无残留结果行」与 503 后可重试 — `backend/src/test/java/com/agentlab/TaskCompleteIdempotencyIntegrationTest.java:190`；影响：票 03 明确要求 503 后任务仍在可重试状态且重试成功，当前预置行让「无结果行」永远不成立、且没有重试断言，测试类注释第 30 行的「503 之后仍可重试」没有落地；怎么改：用临时触发器或在事务内注入一次性 insert 失败，断言失败后 `task_result` 0 行且 task 行逐列不变，再重试 complete 断言 200、状态 succeeded、结果 1 条。
- [ ] [test] 并发 complete 用例没有断言终态与提交的 `status=ok` 一致，也不核对结果字段 — `backend/src/test/java/com/agentlab/TaskCompleteIdempotencyIntegrationTest.java:146`；影响：把 `task.status` 落成 `failed` 或结果字段写错仍会通过，票 03「任务终态与该结果一致」未被验证；怎么改：断言 `status` 严格等于 `succeeded`，并逐字段断言结果行等于请求（`instance_id`、`model_patch`、`error` 为 NULL、`steps`、`tokens`、`total_cost`、`duration_seconds`）。
- [ ] [test] 400 用例缺 `worker_id` 超长、负数 `total_cost` / `duration_seconds` 与「请求体校验先于 404」 — `backend/src/test/java/com/agentlab/TaskCompleteIntegrationTest.java:133`；影响：票 01 明确列出 `worker_id` 超长 400、schema 的 minimum 约束与 spec「判定顺序固定（请求体校验 400 最先）」，这些分支退化不会被发现；怎么改：在反例列表补 `worker_id="x".repeat(129)`、`total_cost=-0.01`、`duration_seconds=-1`，并新增对不存在 taskId 提交非法请求体断言 400 而非 404。
- [ ] [test] 管理端成功查询没有断言外层包装体，schema 测试缺 `failed` / `expired` 缺归属的反例 — `backend/src/test/java/com/agentlab/AdminTaskResultIntegrationTest.java:48`、`backend/src/test/java/com/agentlab/TaskResultSchemaIntegrationTest.java:129`；影响：票 04 要求断言包装体形状，外层多字段或 `code` 语义错误不会暴露；V5 放宽后的 CHECK 若漏掉 `failed` / `expired`，现有用例仍全绿；怎么改：成功用例断言 `code=0`、`message="ok"`、`containsOnlyKeys("code","message","data")`，并把缺归属反例扩到 `failed` 与 `expired`。
- [ ] [质量] 校验器用 `Set.of` 生成字段检查顺序，且数值溢出报成「不能为负数」 — `backend/src/main/java/com/agentlab/service/CompleteResultValidator.java:23`、`:139`；影响：缺多个必填字段时的 400 文案随 JVM 迭代顺序变化，`1e999` 这类数值范围错误会提示成负数，排查方向被带偏；怎么改：改用 `List.of` 固定顺序（与 `CapabilityValidator` 一致），把 `NumberFormatException` 分支改成独立的「数值超出范围」文案。
- [ ] [质量] 死锁重试与 `isDeadlock` 第三次复制 — `backend/src/main/java/com/agentlab/service/TaskCompleteService.java:75`；影响：与 `TaskClaimService`、`TaskHeartbeatService` 各维护一份重试上限、日志与 503 文案，调整策略要同步改三处；怎么改：抽公共工具（如 `DeadlockRetry`）供三个 service 复用（可讨论）。
- [ ] [质量] 新文档/注释使用了术语表明确禁止的词 — `README.md:204`、`backend/src/main/java/com/agentlab/service/TaskCompleteService.java:26`；影响：`GLOSSARY.md:165` 要求该形状叫「结果视图」，`GLOSSARY.md:19` 避免使用「任务行」，违反仓库明确约定；怎么改：把「任务结果视图」改成「结果视图」，把「锁住任务行」改成「锁住任务记录」或「锁住 task 行」。

## 需求完成度

| 需求 | 结论 | 证据 |
| --- | --- | --- |
| R1 `task_result` 表结构与外键、无 `status`/`worker_id` 列 | 已实现 | `backend/src/main/resources/db/migration/V5__create_task_result.sql:3-20`；`TaskResultSchemaIntegrationTest` |
| R2 归属 CHECK 放宽为四状态三列非空、`pending` 全空 | 已实现 | `V5__create_task_result.sql:22-34`；`TaskResultSchemaIntegrationTest.java:98-134` |
| R3 首次 `ok` 提交：200 裸 `{accepted: true}`、`succeeded`、结果字段与数据库时钟 | 已实现 | `TaskCompleteService.java:131-150`、`WorkerTaskCompleteController.java:32-40`；`TaskCompleteIntegrationTest.java:45-80` |
| R4 首次 `error` 提交落 `failed`，`error` 可查、`model_patch` 可为空串 | 已实现 | `TaskCompleteIntegrationTest.java:82-99` |
| R5 请求体严格校验 400 且不写库（缺字段、未知字段、类型、联动、格式、长度） | 已实现（部分反例缺测试） | `CompleteResultValidator.java:34-145`；`TaskCompleteIntegrationTest.java:131-180`；见建议修 |
| R6 任务不存在 404「任务不存在」 | 已实现 | `TaskCompleteService.java:102-103`；`TaskCompleteIntegrationTest.java:182-196` |
| R7 完成后保留归属三列、管理端任务视图/列表不含结果字段 | 已实现 | `TaskCompleteIntegrationTest.java:101-129`；`AdminTaskResultIntegrationTest.java:136-150` |
| R8 已 `expired` / 已完成任务对其他 worker 410（票 02 口径） | 已实现（spec 测试决策有矛盾，见建议） | `TaskCompleteService.java:105-117`；`TaskCompleteGuardsIntegrationTest.java:36-68` |
| R9 `pending` 任务提交 410 | 已实现 | `TaskCompleteService.java:116`；`TaskCompleteGuardsIntegrationTest.java:71-81` |
| R10 仍 `claimed` 但租约到期：410、惰性刷 `expired`、保留归属、无结果行 | 已实现 | `TaskCompleteService.java:119-123`；`TaskCompleteGuardsIntegrationTest.java:84-100` |
| R11 其他 worker 提交未过期 `claimed` 任务 409「任务不属于该 worker」 | 已实现 | `TaskCompleteService.java:124-125`；`TaskCompleteGuardsIntegrationTest.java:116-129` |
| R12 `instance_id` 不匹配 409 且排在归属之后 | 已实现 | `TaskCompleteService.java:127-129`；`TaskCompleteGuardsIntegrationTest.java:131-154` |
| R13 同 worker 重复提交 200、库不变、不比对请求体内容 | 做了一半 | `TaskCompleteService.java:108-112` 仍比对 `instance_id`；`TaskCompleteIdempotencyIntegrationTest.java:126-137` 固化了 409 |
| R14 服务重启后重复提交仍幂等 | 已实现 | `TaskCompleteIdempotencyIntegrationTest.java:106-124` |
| R15 多个并发 complete 只落一份结果、终态与结果一致 | 已实现（测试断言偏弱） | `TaskCompleteService.java:100-150`；`TaskCompleteIdempotencyIntegrationTest.java:140-153` |
| R16 complete 与过期扫描竞争：终态唯一且与结果表对应 | 做了一半（测试未覆盖 complete 先手/有效租约） | `TaskCompleteIdempotencyIntegrationTest.java:157-185` |
| R17 写失败整事务回滚、503「任务队列不可用」、503 后可重试 | 已实现（可重试与无残留缺测试） | `TaskCompleteService.java:75-91`；`TaskCompleteUnavailableIntegrationTest.java:41-58`；`TaskCompleteIdempotencyIntegrationTest.java:190-205` |
| R18 管理端结果查询：200 `ApiResult`、九字段、404 文案 | 已实现（包装体外层断言不足） | `AdminTaskController.java:61-70`；`AdminTaskResultIntegrationTest.java:39-116` |
| R19 结果视图不含多余字段，查询稳定且无写入 | 已实现 | `AdminTaskResultIntegrationTest.java:120-150` |
| R20 契约：complete 503/409/410 与新增管理端结果路径 | 做了一半 | `contracts/openapi.yaml:127-169`；缺管理端路径、503 说明未含 complete |
| R21 README 迁移表、测试清单、端点表与 GLOSSARY/ADR 同步 | 已实现（`contracts/README` 错误体说明待改） | `README.md:102-153`、`:204`、`:221`；`GLOSSARY.md`；`docs/adr/0008-...md` |
| R22 测试决策覆盖 HTTP、数据库层、扫描器直调、管理端查询 | 做了一半 | 见建议修中的竞争用例、回滚用例、校验边界与管理端包装体断言 |

### 没被要求的多余改动

- `README.md`、`GLOSSARY.md`、`docs/adr/0008-complete-result-table-and-idempotency.md` 属于票 05 与设计过程文档，内容与实现一致，无行为影响。
- `TaskCompleteService.findResult` 把管理端查询的数据库异常也翻成 503「任务队列不可用」，spec 未规定该行为，未见负面影响。

## 已核对，不成立

- 「已完成任务被其他 worker 提交应返回 409」不按 bug 报：spec 测试决策与 ADR 有一句写 409，但票 02 与 spec 实现决策第 2 条、代码、测试都明确 410，问题在文档不一致，已列建议修。
- 「数据库写失败全部翻成 503 违反不伪装可重试」不成立：spec 与票 03 明确任意数据库异常整事务回滚并返回 503。
- 「V5 未兼容历史 `succeeded`/`failed` 空归属行」不成立：项目处于开发阶段，且 `AGENTS.md` 明确不为过期持久化内容做兼容。
- 「complete 与过期扫描可能双写」不成立：`SELECT ... FOR UPDATE` 与扫描器条件 `UPDATE` 在同一行锁上串行，54 个相关测试通过。
- 「管理端未完成任务应返回 200 空数据」不成立：spec 明确未完成一律 404「任务结果不存在」。
- 「测试是 mock 的」不成立：本轮测试使用 Testcontainers 真实 MySQL 与 Flyway。

## 怎么验证

```bash
# 本地已实跑 54 个相关集成测试，全部通过
cd backend && MAVEN_USER_HOME=/home/lyd/code/AgentLab/.mvnuser ./mvnw -B -ntp \
  -Dmaven.repo.local=/home/lyd/code/AgentLab/.m2repo test \
  -Dtest='TaskComplete*IntegrationTest,TaskResultSchemaIntegrationTest,AdminTaskResultIntegrationTest,TaskHeartbeatIntegrationTest,TaskLeaseSchemaIntegrationTest'

# 复现幂等分支错误：先对任务提交 ok，再用同一 worker、不同 instance_id 重发
# 期望 200，当前返回 409「instance_id 与任务不一致」

# 复现 steps 溢出：对 claimed 任务提交 steps=2147483648（其余字段合法）
# 当前返回 200，查询 task_result.steps 为负数；steps=4294967296 会存成 0

# 确认契约缺口
grep -n '/api/admin/tasks' contracts/openapi.yaml || echo "openapi 缺少管理端结果查询路径"
```

## 修复复核

2026-12-15 处理三处阻塞项并验证：

- 已完成任务同 worker 重复提交改为直接返回幂等 200，不再比对 `instance_id`；`TaskCompleteIdempotencyIntegrationTest#duplicateWithDifferentInstanceIdIsStillIdempotent` 覆盖。
- `CompleteResultValidator` 校验 `steps` 不超过 `INT`、`tokens` 可转 `long` 且非负、`total_cost` 不超过 `DECIMAL(12,4)`、`duration_seconds` 可表示为有限 `double`，超限返回 400；V5 将 `instance_id`、`error` 放宽为 `MEDIUMTEXT`，避免 schema 合法输入变成永久 503；`TaskCompleteIntegrationTest#invalidBodiesReturn400` 补超长 `worker_id`、`steps`/`tokens`/`total_cost`/`duration_seconds` 越界与负数反例。
- `contracts/openapi.yaml` 补 `/api/admin/tasks/{task_id}/result`、`TaskResultView`、`AdminTaskResultResponse`、`AdminError`，并更新 `ServiceUnavailable` 描述覆盖 complete。
- 验证：本地实跑 complete 相关 54 个集成测试全部通过（0 failures / 0 errors）；OpenAPI YAML 解析通过，5 个路径与 `admin-tasks` tag 存在。

## 未覆盖

- 未在 GitHub Actions 上跑完整 CI 与 `compose-smoke`；只本地执行了 54 个相关测试。
- 仓库没有契约校验脚本，未用独立 OpenAPI 校验器验证修改后的 YAML 语法与引用。
- 未与 `MyCode` worker 做真实网络重试联调，也未实跑多实例并发扫描；长文本/超长字段的 503 行为基于代码与列定义判断，建议补边界测试确认。
- `MEDIUMTEXT` 本身不设应用层长度上限，按 spec 属于存储层错误，未实跑超限写入。
