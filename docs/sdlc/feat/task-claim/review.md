# 评审：任务领取、长轮询与并发唯一分配

对照：spec、4 张票、`178be03..HEAD` 的 diff（2 个提交，23 个文件，+1453/−25）。基点 `178be03` 是 `develop` 上本分支的分叉点。

## 结论

有条件通过：领取信封、长轮询、并发跳过与文档同步主体都已落地，本地实跑 33 个相关集成测试全部通过；但数据库取不到连接时仍返回 500，`wait_seconds` 的 `null` 与超大指数值也没做到立即 400，修掉这两处并补回归后即可合。

> 修复复核（2026-12-15）：两处阻塞项的处理与验证见文末「修复复核」；当前 HEAD 可合。

## 必须修（阻塞）

- [x] [bug] 数据库取不到连接时 claim 返回 500 而不是 503 — `backend/src/main/java/com/agentlab/service/TaskClaimService.java:105`；影响：事务开启阶段取不到连接抛 `CannotCreateTransactionException`，提交阶段出错抛 `TransactionSystemException`，两者都属于 `TransactionException` 而非 `DataAccessException`，现有 catch 接不住，落到全局兜底 500，worker 会当成致命错误退出而不是退避重试；怎么改：同时捕获 `TransactionException`，把连接/超时/死锁耗尽翻译成 `ServiceUnavailableException("任务队列不可用")`，并补一条数据库不可达返回 503 的集成测试（当前 31 个用例没有覆盖 503）。
- [x] [bug] `wait_seconds` 的 `null` 与超大指数值没有返回 400 — `backend/src/main/java/com/agentlab/service/CapabilityValidator.java:110`、`:116`；影响：显式 `"wait_seconds": null` 被当成缺省 30，空队列下会挂起约 30 秒才返回 204；`"wait_seconds": 1e309` 被 Jackson 解析成 `Infinity`，`decimalValue()` 抛 `NumberFormatException` 落成 500；怎么改：只有字段缺失（`node == null`）才默认 30，`null` 与非有限数都抛 `BadRequestException`，`invalidRequestsReturn400` 补这两条反例。

## 建议修（不阻塞）

- [ ] [test] FIFO 断言在当前用例里恒成立，且夹具时间不是严格递增 — `backend/src/test/java/com/agentlab/TaskClaimConcurrencyIntegrationTest.java:87`、`:203`；影响：N 任务 N worker 用例里所有任务都会被领走，`contains(oldestTaskId)` 测不出顺序；`insertPendingTasks` 按微秒递增但 `created_at` 是 `DATETIME(3)`，多行会落在同一毫秒，排序退化成按随机 UUID；怎么改：在任务多于 worker 的用例里断言最早入队的 8 条被领走、最后 3 条仍 pending，夹具改成毫秒级递增或固定基准时间。
- [ ] [test] 单任务并发用例没有验证归属列指向拿到的 worker — `backend/src/test/java/com/agentlab/TaskClaimConcurrencyIntegrationTest.java:70`；影响：实现写错 `worker_id`（写死或写成别的并发 worker）仍能通过，票 03「归属列指向那个拿到任务的 worker」未被验证；怎么改：让并发 helper 返回每个响应及其 `worker_id`，断言库中 `worker_id` 等于唯一 200 的请求者。
- [ ] [test] `wait_seconds` 默认 30、上界 60 与亚毫秒取整没有用例 — `backend/src/test/java/com/agentlab/TaskClaimLongPollingIntegrationTest.java:127`；影响：现有合法请求都显式带 `wait_seconds`，把默认值改成必填或写错仍全绿，而现有 worker 客户端正是靠默认 30；怎么改：加省略 `wait_seconds` 的挂起断言、`wait_seconds=60` 边界与 `0.0005` 立即 204 的用例。
- [ ] [test] 长轮询没有并发挂起和候选被其它 worker 领走的用例 — `backend/src/test/java/com/agentlab/TaskClaimLongPollingIntegrationTest.java:45`；影响：连接池占用、同一任务被两个挂起请求同时领走、候选被领走后继续等待都只在实现注释里，没有回归保护；怎么改：同时挂起多个 `wait_seconds > 5` 的请求，期间插入任务断言恰好一个 200，再由短轮询 worker 领走另一条断言挂起请求不报错并最终 204。
- [ ] [test] 租约配置项从未被测试 — `backend/src/test/java/com/agentlab/TaskClaimIntegrationTest.java:69`；影响：`ClaimProperties` 绑定前缀写错或只改信封不改 `lease_expires_at` 时现有断言仍过，票 01「改动后信封里的租约时长与库里到期时刻同步变化」没有回归；怎么改：新增 `@SpringBootTest(properties = "agentlab.claim.lease-seconds=17")`（或 `@DynamicPropertySource`）用例，同时断言响应 `lease_seconds` 与库中差值。
- [ ] [test] 迁移历史断言被放宽到不再校验 demo 记录 — `backend/src/test/java/com/agentlab/AgentConfigSchemaIntegrationTest.java:39`；影响：测试名仍写「没有 demo 相关记录」，但只校验第一条和全部成功，新增多余迁移不会被发现；怎么改：断言版本集合恰为 1/2/3（或至少显式检查 description 不含 demo），并让 `TaskClaimSchemaIntegrationTest` 断言 V3 的 `success`。
- [ ] [bug] 非瞬态数据库错误也被包装成 503 — `backend/src/main/java/com/agentlab/service/TaskClaimService.java:115`；影响：`BadSqlGrammarException`、`DataIntegrityViolationException` 等永久错误会被翻译成「任务队列不可用」，worker 按可重试持续退避，违反 spec「其它未预期异常仍是 500，不伪装成可重试」；怎么改：只把连接/超时/死锁耗尽等瞬态异常翻译成 503，其余 `DataAccessException` 原样上抛。
- [ ] [质量] `Task` 实体注释与 V3 迁移矛盾 — `backend/src/main/java/com/agentlab/entity/Task.java:20`（`backend/src/main/java/com/agentlab/service/TaskService.java:28` 同）；影响：注释说本轮不落 `worker_id`、等 claim 轮另加迁移，实际 V3 已加三列并实现领取，读者会误判表结构；怎么改：改成实体只映射固有七字段、归属三列由领取 SQL 读写，并同步 `TaskService` 注释。
- [ ] [质量] README 目录树漏了 V3 — `README.md:58`；影响：同一文档上方迁移表列了 V3，目录树仍停在 V2，按目录树找会漏；怎么改：补 V3 行并把 V2 的 `└──` 改成 `├──`。
- [ ] [质量] 死锁重试常量名、注释与判断口径不一致 — `backend/src/main/java/com/agentlab/service/TaskClaimService.java:58`；影响：注释说重试一次、名字叫 `MAX_DEADLOCK_RETRIES=3`、循环实际最多尝试 3 次（重试 2 次），改常量容易 off-by-one；怎么改：统一口径，按总尝试次数命名并修正判断条件或注释。
- [ ] [质量] 新测试复制了多份夹具 — `backend/src/test/java/com/agentlab/TaskClaimIntegrationTest.java:233`；影响：契约示例读取、清空 pending、直接插 pending 任务在四个测试类各有一份，示例路径或表字段改动要改多处；怎么改：抽一个测试夹具类集中复用。
- [ ] [需求] spec 的实现决策没有同步主键回读与死锁重试 — `docs/sdlc/feat/task-claim/spec.md:31`；影响：spec 仍写「事务内只有『选取』与『置为 claimed』两句」，实际多了按主键回读整行并加了 3 次死锁重试；ADR 0006 与 GLOSSARY 已记录但 spec 未改，后续按 spec 复核会误判；怎么改：在 spec 实现决策补上回读原因与死锁重试策略，或注明以 ADR 0006 为准。

## 需求完成度

| 需求 | 结论 | 证据 |
| --- | --- | --- |
| R1 `task` 新增三个可空列与归属 CHECK | 已实现 | `backend/src/main/resources/db/migration/V3__add_task_claim_columns.sql:4-16`；`TaskClaimSchemaIntegrationTest` 四个用例 |
| R2 已有迁移不改、历史数据迁移后可查 | 已实现（无专门测试） | V1/V2 无 diff；V3 只加可空列 |
| R3 领取返回 200 裸信封、五键齐全、载荷原样无 gold | 已实现 | `WorkerTaskClaimController.java:34-44`、`TaskClaimService.java:165-173`；`TaskClaimIntegrationTest#claimReturnsEnvelope` |
| R4 租约 60 秒、库里 `claimed` 且三列非空、差值 60 秒由数据库时钟算 | 已实现 | `TaskMapper.java:53-64`；`TaskClaimIntegrationTest#claimMarksTaskClaimed` |
| R5 领取后不再待领取，同 worker 再领不重复 | 已实现 | `TaskClaimIntegrationTest#claimedTaskIsNoLongerPendingInAdminView`、`#secondClaimDoesNotReturnSameTask` |
| R6 未声明的执行器返回 204 且不改行 | 已实现 | `TaskMapper.java:30-42`；`TaskClaimIntegrationTest#executorMismatchReturns204` |
| R7 非法请求体立即 400 裸错误体且不改状态 | 已实现 | `CapabilityValidator.java:40-126`；`TaskClaimIntegrationTest#invalidRequestsReturn400`、`#hugeWaitSecondsNumberReturns400` |
| R8 `wait_seconds` 缺省 30、为 0 立即返回 | 已实现（缺默认值用例） | `CapabilityValidator.java:109-112`、`TaskClaimService.java:76-98`；`TaskClaimIntegrationTest#zeroWaitReturnsImmediately` |
| R9 租约默认值可由 `agentlab.claim.lease-seconds` 调整 | 已实现（无测试） | `ClaimProperties.java:15-21`、`TaskClaimService.java:150,158` |
| R10 数据库异常 503「任务队列不可用」，其它未预期异常 500 | 已实现（非瞬态异常分类见建议） | `GlobalExceptionHandler.java:53-57`、`TaskClaimService.java:105-121`；`TaskClaimUnavailableIntegrationTest#databaseUnavailableReturns503` |
| R11 错误体只含 `detail`，成功体不包管理端包装体 | 已实现 | `GlobalExceptionHandler.java:95-104`、`TaskClaimIntegrationTest#claimReturnsEnvelope`、`#invalidRequestsReturn400` |
| R12 契约与 worker 客户端无需改动 | 已实现（外部客户端待人工确认） | `contracts/` 无 diff |
| R13 空队列 `wait_seconds=1` 约 1 秒后 204 | 已实现 | `TaskClaimLongPollingIntegrationTest#emptyQueueWaitsThenReturns204` |
| R14 挂起期间插入匹配任务，扫描周期内转 200 | 已实现 | `TaskClaimService.java:76-98`；`TaskClaimLongPollingIntegrationTest#waitsUntilTaskAppears` |
| R15 挂起期间插入不匹配任务继续等待，到期 204 且任务仍 pending | 已实现 | `TaskClaimLongPollingIntegrationTest#mismatchedTaskDoesNotEndWaiting` |
| R16 挂起不长期占连接，并发挂起不会重复领同一任务 | 已实现（无专门测试） | `TaskClaimService.java:92,101-118`；sleep 在事务外、`SKIP LOCKED` |
| R17 候选被其它 worker 领走后本请求不报错继续等 | 已实现（无专门测试） | `TaskClaimService.java:136-139` 返回 `null` 后继续循环 |
| R18 请求体不合规立即 400 不进入挂起 | 已实现 | `WorkerTaskClaimController.java:36`；`TaskClaimLongPollingIntegrationTest#invalidBodyFailsImmediately` |
| R19 `wait_seconds` 小数按毫秒取整，期限 0 只试一次 | 已实现（0 分支无测试） | `TaskClaimService.java:176-182`；`TaskClaimLongPollingIntegrationTest#fractionalWaitSecondsIsHonoured` |
| R20 不引入后台扫描线程、入队通知或跨请求配对 | 已实现 | `TaskClaimService.java:76-98` 仅请求线程内循环 |
| R21 单任务多 worker 并发恰好一个 200，归属正确 | 做了一半（归属断言只判非空） | `TaskClaimConcurrencyIntegrationTest#singleTaskIsClaimedOnce`；见建议 |
| R22 N 任务 N worker 恰好 N 个 200、编号不重复、无残留 pending | 已实现 | `TaskClaimConcurrencyIntegrationTest#manyTasksEachClaimedOnce` |
| R23 最早入队任务一定出现在 200 之列 | 做了一半（当前断言空转） | `TaskClaimConcurrencyIntegrationTest.java:87`；见建议 |
| R24 任务多于 worker 时多余任务保持 pending | 已实现 | `TaskClaimConcurrencyIntegrationTest#surplusTasksStayPending` |
| R25 并发场景无锁等待超时失败 | 已实现 | 并发用例 `future.get(30s)` 全部通过，31 个用例整体实跑通过 |
| R26 同一 HTTP 入口、不同连接并发且断言库内状态 | 已实现 | `TaskClaimConcurrencyIntegrationTest#runConcurrently` |
| R27 执行器不匹配的 worker 混在并发中不误领 | 已实现 | `TaskClaimConcurrencyIntegrationTest#mismatchedWorkersDoNotStealTasks` |
| R28 README 补接口表、迁移表、测试清单与租约配置说明 | 已实现（目录树漏 V3） | `README.md:100`、`:137-140`、`:205-210` |
| R29 GLOSSARY 同步领取、长轮询、待领取队列、租约与本轮范围 | 已实现 | `GLOSSARY.md` 对应条目 |
| R30 ADR 0006 说明行锁跳过与请求内循环及限制 | 已实现 | `docs/adr/0006-claim-row-lock-and-inline-polling.md:1-15` |
| R31 契约文件与示例无需改动 | 已实现 | `git diff 178be03..HEAD -- contracts` 为空 |
| R32 compose 冒烟走完建配置→建任务→领取→再查非 pending，失败留日志且清理数据卷 | 已实现 | `.github/workflows/ci.yml:176-214`、`:247-253` |

### 没被要求的多余改动

- `TaskClaimService` 增加死锁 3 次重试与主键回读两步，`ADR 0006`、`GLOSSARY` 已记录原因，属于为保住并发度与稳定性做的合理补充，但 spec 实现决策未同步（见建议）。
- CI 冒烟额外增加「再领一次 204」「非法能力声明 400」两段断言，超出票 04 链路范围，无风险。

## 已核对，不成立

- 「各领取测试之间会互相串 pending 数据」不成立：领取、长轮询、并发三个测试类都在 `@BeforeEach` 清 `pending`。
- 「并发用例会因锁等待超时失败」不成立：本地实跑 31 个相关集成测试全部通过，并发用例均在 30 秒内拿到 200/204。
- 「worker 错误体被包成 ApiResult」不成立：`GlobalExceptionHandler` 按控制器所属包分流，`controller/worker` 只返回 `{"detail": ...}`。
- 「租约时间取了应用服务器时钟」不成立：`claimed_at`、`lease_expires_at` 都在 SQL 里用 `NOW(3)` 计算。
- 「改动了 V1/V2 迁移脚本」不成立：迁移只新增 V3，旧脚本无 diff。
- 「领取事务里多一次主键回读违反规格」不报：ADR 0006 与 GLOSSARY 已明确这是保住覆盖索引下 `SKIP LOCKED` 并发度的取舍。

## 怎么验证

```bash
# 本地已实跑：33 tests, 0 failures, 0 errors（沙箱不能写 ~/.m2，使用 /tmp Maven 与可写本地仓库）
cd backend && ./mvnw -B -ntp test \
  -Dtest='TaskClaim*IntegrationTest,TaskSchemaIntegrationTest,AgentConfigSchemaIntegrationTest'

# 复现 wait_seconds 两处漏口（队列里先有一条 pending 任务时 null 返回 200，空队列则挂起约 30 秒）
curl -i -X POST http://127.0.0.1:8080/api/tasks/claim -H 'Content-Type: application/json' \
  -d '{"worker_id":"w","executors":["swebench_generate"],"wait_seconds":null}'
curl -i -X POST http://127.0.0.1:8080/api/tasks/claim -H 'Content-Type: application/json' \
  -d '{"worker_id":"w","executors":["swebench_generate"],"wait_seconds":1e309}'

# 停掉 MySQL 后请求领取：期望 503「任务队列不可用」，当前会落到 500
curl -i -X POST http://127.0.0.1:8080/api/tasks/claim -H 'Content-Type: application/json' \
  -d '{"worker_id":"w","executors":["swebench_generate"],"wait_seconds":0}'
```

## 修复复核

2026-12-15 处理两处阻塞项并验证：

- `TaskClaimService.tryClaimOnce` 改为捕获 `DataAccessException | TransactionException`，事务开启/提交阶段的连接失败与死锁都进入同一翻译路径；新增 `TaskClaimUnavailableIntegrationTest`，用不可达数据源经真实 HTTP 链路请求领取，断言 503、错误体只含 `detail: 任务队列不可用`。
- `CapabilityValidator.requireWaitSeconds` 只把字段缺失当默认 30，显式 `null` 与非有限数抛 `BadRequestException`；`TaskClaimIntegrationTest#invalidRequestsReturn400` 增加 `wait_seconds: null` 反例，新增 `#hugeWaitSecondsNumberReturns400` 发送原始 JSON `1e309`。
- 验证：`./mvnw test -Dtest='TaskClaim*IntegrationTest,TaskSchemaIntegrationTest,AgentConfigSchemaIntegrationTest'` 实跑 33 个用例全部通过。

## 未覆盖

- 未在 GitHub Actions 上跑完整 CI 与 `compose-smoke`；只本地执行了 33 个领取相关集成测试。
- 503 路径用不可达数据源验证了事务开启阶段取不到连接；未真停 MySQL 容器，提交阶段异常只按异常类型覆盖。
- 真实 worker（`MyCode`）联调、客户端中断、租约到期与续租、complete 链路不在本轮范围，未审。
- `CapabilityValidator` 放在 `service` 包而既有手写校验器在 `validation` 包、测试夹具重复等判断题留人工确认。
