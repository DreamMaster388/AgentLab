# AgentLab

前后端分离项目：`backend`（Spring Boot 3.3 + MyBatis-Plus + MySQL）、`frontend`（待搭建）。

## 环境要求

| 组件 | 版本 |
| --- | --- |
| JDK | 21 |
| Maven | 3.9+ |
| MySQL | 8.0 |
| Docker / Compose | 25+ / v2+（容器化与测试均需） |

## 快速开始（Docker Compose）

一条命令同时拉起 MySQL 与应用，数据持久化在 `agentlab-mysql-data` 卷中：

```bash
cp .env.example .env          # 可选，按需修改端口/密码
docker compose up -d --build
docker compose ps             # 等两个服务都变成 healthy
curl http://127.0.0.1:8080/actuator/health
```

常用命令：

```bash
docker compose logs -f backend     # 查看后端日志
docker compose restart backend     # 只重启后端
docker compose down                # 停止并删除容器（保留数据卷）
docker compose down -v             # 连同数据卷一起删除（清空数据库）
```

端口默认：应用 `8080`、MySQL `3307`（避免与本机已有 MySQL 的 3306 冲突）。改端口只需在 `.env` 里调整 `APP_PORT` / `MYSQL_PORT`。

容器内应用通过服务名 `mysql:3306` 连库，不会走宿主机的 3307。

可调变量（`.env`）：`APP_PORT`、`MYSQL_PORT`、`DB_NAME`、`DB_USER`、`DB_PASSWORD`、`JAVA_OPTS`、`MAVEN_MIRROR_URL`（构建时 Maven 镜像，留空则用中央仓库）。

## 后端

### 目录结构

```
backend/src/main/java/com/agentlab
├── AgentLabApplication.java      # 启动类
├── common/                       # 统一响应体与错误
├── controller/                   # 按调用方分包：admin/ 面向管理端，worker/ 面向 worker
├── dto/
├── entity/
├── mapper/
├── validation/                   # 结果校验器（按执行器只校验业务必需字段）
└── service/
backend/src/main/resources
├── application.yaml              # 数据源、Flyway、MyBatis-Plus、Actuator 配置
└── db/migration                  # Flyway 迁移脚本（版本化，启动时自动执行）
    ├── V1__create_agent_config.sql
    └── V2__create_task.sql
```

### 数据库与版本管理（Flyway）

默认连接 `127.0.0.1:3306/agentlab`，用户 `root/root`。首次启动会自动建库（`createDatabaseIfNotExist=true`）。

可通过环境变量覆盖：`DB_HOST`、`DB_PORT`、`DB_NAME`、`DB_USER`、`DB_PASSWORD`。

表结构与初始化数据全部由 **Flyway** 管理，`spring.sql.init.mode=never`：

- 脚本位置：`backend/src/main/resources/db/migration`
- 命名规范：`V{版本}__{描述}.sql`（如 `V3__add_user_status.sql`）
- 已执行记录存于 `flyway_schema_history` 表

关键配置（`application.yaml`）：

| 配置 | 值 | 说明 |
| --- | --- | --- |
| `spring.flyway.baseline-on-migrate` | `true` | 库中已有表但无历史表时自动基线化 |
| `spring.flyway.baseline-version` | `0` | 基线设为 0，保证已有脚本仍会执行 |
| `spring.flyway.validate-on-migrate` | `true` | 校验历史与脚本是否一致 |
| `spring.flyway.clean-disabled` | `true` | 禁止 `clean`，防止误删生产数据 |

新增一次表结构变更：

```bash
# 1. 新建脚本，版本号递增
cat > backend/src/main/resources/db/migration/V2__add_agent_config_enabled.sql <<'SQL'
ALTER TABLE agent_config ADD COLUMN enabled TINYINT NOT NULL DEFAULT 1 COMMENT '是否启用' AFTER description;
SQL
# 2. 重启应用即自动执行
```

已经执行过的脚本不要修改内容（`validate-on-migrate` 会报 checksum 不一致）；需要修复时请新增一个版本脚本。

现有迁移：

| 版本 | 脚本 | 内容 |
| --- | --- | --- |
| V1 | `V1__create_agent_config.sql` | `agent_config` 表：UUID 主键、名称/描述、JSON 配置列、两个时间戳 |
| V2 | `V2__create_task.sql` | `task` 表：UUID 主键、配置外键（`ON DELETE RESTRICT`）、`executor`、JSON `payload`、`status`、两个时间戳；队列索引 `(status, executor, created_at)`、列表索引 `created_at`、状态与执行器各一条 CHECK |
| V3 | `V3__add_task_claim_columns.sql` | `task` 加领取归属三列 `worker_id` / `claimed_at` / `lease_expires_at`（均可空），并加 CHECK 保证已领的行三列非空、其余状态三列皆空；租约时长本身不落库 |
| V4 | `V4__relax_task_claim_ownership_for_expired.sql` | 放宽归属 CHECK：`expired` 的行保留归属三列（`claimed` 仍要求三列全非空、其余状态仍要求三列全空） |
| V5 | `V5__create_task_result.sql` | 新增 `task_result` 表（主键 `task_id` 兼外键 `ON DELETE RESTRICT`、`model_patch` 为 `MEDIUMTEXT`、`error` 可空）；归属 CHECK 再放宽，`succeeded` / `failed` 也保留归属三列，只剩 `pending` 要求全空 |
| V6 | `V6__rebuild_task_result_as_json.sql` | 结果表改成三列统一形状：`task_id`（主键兼外键 `ON DELETE RESTRICT`）、`result`（JSON，结果体原文）、`completed_at`；旧的多列结构随旧形状一并丢弃 |
| V7 | `V7__add_task_attempt_and_requeue.sql` | 新增 `attempt` 列（`pending` 为 0、领取加一、硬编码上限 3）；`status` 取值加 `exhausted`；`chk_task_attempt` 把状态与 `attempt` 绑死（`expired` 只允许 1..2、`exhausted` 只能是 3）；归属 CHECK 纳入 `exhausted`；队列索引收窄成 `(status, executor)`。历史 `task` / `task_result` 行在迁移里清空（回填 attempt 只能编造） |
| V8 | `V8__add_source_task_id_and_nullable_agent_config.sql` | 新增可空 `source_task_id`（自引用外键 `ON DELETE RESTRICT`、`UNIQUE`、`chk_task_source_task` 卡死「判分执行器 ⇔ 有来源」）；`agent_config_id` 放开为可空（判分任务不读配置）。不清空任何已有行（既有行都是生成任务，`source_task_id` 自然为 `null`） |
| V9 | `V9__create_dataset_and_instance.sql` | 新增 `dataset`（可读 slug 主键、`name` / `revision` 非空定长、`instance_count` 非负）与 `dataset_instance`（主键 `<dataset_id>:<instance_id>`、`dataset_id` 外键 `ON DELETE RESTRICT`、`data` JSON）两张表 |
| V10 | `V10__add_task_dataset_instance.sql` | `task` 新增非空 `dataset_id` + `instance_id`（只建 `dataset_id` 外键 `ON DELETE RESTRICT`），并清空旧 `task_result` / `task` 行（旧行没有数据集关联、载荷也缺字段） |
| V11 | `V11__create_experiment_and_task_columns.sql` | 新增 `experiment` 表（实验名 / 配置 / 数据集 / 前 N 条 / 重复轮数 / 状态 `running`\|`completed` / 完成时间；配置与数据集外键 `ON DELETE RESTRICT`）；`task` 新增非空 `experiment_id`（外键 `ON DELETE RESTRICT` + 索引）与 `repetition`；旧 `task_result` / `task` 行在迁移里清空（旧行没有实验归属） |

`task` 表含 `source_task_id`（可空、自引用外键）：判分任务指向来源生成任务，生成任务自身为空；`agent_config_id` 自 V8 起可为空（判分任务不读配置）。`task` 表含 `attempt` 列（整数，领取计数）与五个保留归属三列（`worker_id` / `claimed_at` / `lease_expires_at`）的状态（`claimed` / `expired` / `exhausted` / `succeeded` / `failed`），但不含 `lease_seconds` 与结果字段。`lease_seconds` 始终取当下的配置值，**续租之后 `lease_expires_at - claimed_at` 不再等于 `lease_seconds`**，别用两列之差反推租约参数。执行结果存于独立的 `task_result` 表（一任务至多一行，主键 `task_id` 兼外键），全表只有三列 `task_id` / `result` / `completed_at`，所有执行器共用同一张表；不存 `status`（看 `task.status`）也不存 `worker_id`（看 `task.worker_id`）。`status IN ('pending', 'expired')` 的行就是可领取队列（**不定序**），不引入独立队列表。

任务状态矩阵（`attempt` 上限硬编码 3，`MAX_ATTEMPTS`）：

| status | 含义 | 可领取 | 可续租 | 可首次提交 | 可幂等提交 |
| --- | --- | --- | --- | --- | --- |
| `pending` | 等待首次领取（`attempt = 0`） | ✅ | ❌ | ❌ | ❌ |
| `claimed` | 正在执行，租约有效（`attempt` 1..3） | ❌ | ✅ | ✅ | ❌ |
| `expired` | 租约过期，等待重领（`attempt` 只可能 1..2） | ✅ | ❌ | ❌ | ❌ |
| `succeeded` | Worker 执行成功 | ❌ | ❌ | ❌ | ✅ |
| `failed` | Worker 执行失败（只来自 worker 提交 `status = error`） | ❌ | ❌ | ❌ | ✅ |
| `exhausted` | 租约过期且尝试次数耗尽（`attempt = 3`，终态） | ❌ | ❌ | ❌ | ❌ |

`exhausted` 与 `failed` 不是一回事：`failed` 是 worker 交回了 `status = error`，`failed` 任务在库里**有**结果行；`exhausted` 是最后一次尝试的租约到期且没人提交，库里**没有**结果行。若把耗尽也写成 `failed`，迟到的 complete 会撞上「已完成且同 worker → 幂等 200」，worker 会以为结果已收下。

手动建库（仅当不想用自动建库时）：

```bash
mysql -uroot -proot -e "CREATE DATABASE IF NOT EXISTS agentlab DEFAULT CHARACTER SET utf8mb4;"
```

### 构建 / 运行（本地）

```bash
cd backend
mvn clean package -DskipTests
java -jar target/agentlab-backend-0.0.1-SNAPSHOT.jar
# 或
mvn spring-boot:run
```

### 测试（Testcontainers）

集成测试不再依赖本地 MySQL，测试启动时用 **Testcontainers** 拉起一次性的 `mysql:8.0` 容器，跑完自动销毁。

```
backend/src/test/java/com/agentlab
├── TestcontainersConfiguration.java          # MySQL 容器定义 + @ServiceConnection
├── AgentLabApplicationTests.java             # 上下文加载冒烟测试
├── AgentConfigSchemaIntegrationTest.java     # 迁移脚本 / 表结构 / demo 已清场
├── AdminAgentConfigCreateAndDetailIntegrationTest.java
├── AdminAgentConfigListIntegrationTest.java
├── AdminAgentConfigDeleteIntegrationTest.java
├── AgentConfigDeleteProtectionIntegrationTest.java
├── WorkerAgentConfigViewIntegrationTest.java
├── TaskSchemaIntegrationTest.java            # task 表结构、外键、索引、CHECK
├── TaskCreateIntegrationTest.java            # 旧建任务入口已下线；任务视图带实验与轮次
├── ExperimentSchemaIntegrationTest.java      # experiment 表结构、CHECK、任务两列外键
├── ExperimentCreateIntegrationTest.java      # 创建实验即展开 N×R 条任务、校验与错误码
├── ExperimentListIntegrationTest.java        # 实验分页列表、倒序、分页夹紧
├── ExperimentJudgeActionIntegrationTest.java # 管理端按实验触发判分、幂等与并发
├── ExperimentCompletionSweeperIntegrationTest.java # 实验完成态扫描器
├── ExperimentConfigDeleteProtectionIntegrationTest.java # 配置删除保护计入实验引用
├── TaskListAndDetailIntegrationTest.java     # 任务列表分页与详情
├── TaskClaimSchemaIntegrationTest.java       # 领取归属三列与 CHECK 约束
├── TaskClaimIntegrationTest.java             # 领取命中 / 204 / 400 / 租约落库
├── TaskClaimLongPollingIntegrationTest.java  # 长轮询挂起、命中与超时
├── TaskClaimConcurrencyIntegrationTest.java  # 并发领取不重复分配
├── TaskLeaseSchemaIntegrationTest.java       # 放宽后的归属 CHECK（expired 保留归属）
├── TaskHeartbeatIntegrationTest.java         # 续租命中 / 400 / 404 / 409 / 410 与落库
├── TaskHeartbeatConfiguredLeaseIntegrationTest.java  # 租约配置项对响应与落库同步生效
├── TaskHeartbeatUnavailableIntegrationTest.java      # 心跳数据库不可用 503
├── TaskLeaseSweeperIntegrationTest.java      # 扫描器回收过期租约（expired / exhausted）、幂等
├── TaskAttemptSchemaIntegrationTest.java     # attempt 与状态绑死的 CHECK、归属 CHECK 含 exhausted
├── TaskAttemptClaimIntegrationTest.java      # 领取递增 attempt、过期重领、exhausted 不可领、执行计划
├── TaskAttemptHeartbeatIntegrationTest.java  # 续租的 attempt 判定矩阵（410 / 409 / 200）
├── TaskAttemptCompleteIntegrationTest.java   # 提交的 attempt 判定矩阵与幂等条件
├── TaskAttemptRaceIntegrationTest.java       # 心跳 / 提交 / 重领 / 扫描并发串扰下的不变量
├── TaskResultSchemaIntegrationTest.java      # task_result 三列结构与放宽后的归属 CHECK
├── TaskCompleteIntegrationTest.java          # 首次提交成功 / 失败、结果体原样落库、协议 400 / 404
├── TaskCompleteGuardsIntegrationTest.java    # 非 claimed 410、惰性过期、归属 409
├── TaskCompleteResultValidatorIntegrationTest.java   # 按执行器分派的结果校验器、400 / 500、幂等短路
├── ResultValidatorRegistryStartupIntegrationTest.java # 重复声明执行器则启动失败
├── TaskCompleteIdempotencyIntegrationTest.java       # 重复提交幂等、并发、与扫描竞争、回滚
├── TaskCompleteUnavailableIntegrationTest.java       # 提交结果数据库不可用 503
└── AdminTaskResultIntegrationTest.java       # 管理端结果查询与未完成 404
```

```bash
cd backend
mvn test                            # 需要可用的 Docker 守护进程
mvn test -Dtest=AgentConfigSchemaIntegrationTest
```

实现要点：

- `@ServiceConnection` 由 `spring-boot-testcontainers` 自动把容器连接信息注入 `DataSource`，无需 `@DynamicPropertySource` 手写属性。
- 容器数据库名固定为 `agentlab`，与生产一致，因此 Flyway 迁移脚本是在真实 schema 下被验证的。
- 通过 `@Import(TestcontainersConfiguration.class)` 共享配置；各测试类统一使用 `webEnvironment = RANDOM_PORT`，这样两个测试类复用同一个 Spring 上下文，只启动一个容器。
- 容器启动超时放宽到 240s（`withStartupTimeoutSeconds`），避免冷镜像初始化数据目录较慢时误判失败。
- 数据目录挂内存盘（`withTmpFs("/var/lib/mysql")`），并关闭 `innodb-flush-log-at-trx-commit` / `innodb-doublewrite` / binlog。测试容器不需要崩溃恢复能力，而 MySQL 初始化数据目录是几万次 4K 同步写——在慢盘上每次 fsync 可达 40–100ms，不优化时单个容器启动就要一分钟以上。实测同一台机器：默认 69s，加参数 15s，再加内存盘 8s。
- `testcontainers.version` 在 `pom.xml` 中覆盖为 `1.21.4`：Boot 3.3.5 BOM 默认的 1.19.8 内嵌 docker-java 使用 Docker API `1.32`，会被 Docker 25+（最低 API `1.44`）拒绝。

> 若 CI 环境用 rootless Docker 或远程 Docker，可通过 `DOCKER_HOST` / `TESTCONTAINERS_RYUK_DISABLED` 等标准环境变量调整。

### 容器化

- `backend/Dockerfile`：多阶段构建（`maven:3.9-eclipse-temurin-21` 编译 → `eclipse-temurin:21-jre` 运行），非 root 用户 `app` 启动，内置 `/actuator/health` 探针。
- `docker-compose.yml`：`mysql` + `backend` 两个服务，MySQL 健康检查通过后才启动后端。
- `.env.example`：环境变量模板。

### 后端目录树补充：

```
backend
├── Dockerfile                # 多阶段构建镜像
├── .dockerignore
├── .mvn/wrapper/             # Maven Wrapper 配置（CI 用 ./mvnw）
├── mvnw / mvnw.cmd
├── pom.xml
└── src/...
```

### 接口

管理端（`controller/admin`，响应统一包 `{code, message, data}`）：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/admin/agent-configs` | 新增配置，返回 201 与完整管理视图 |
| GET | `/api/admin/agent-configs` | 分页列表，只出元数据；支持 `page` / `size` / `keyword` |
| GET | `/api/admin/agent-configs/{id}` | 配置详情，含 `config` |
| DELETE | `/api/admin/agent-configs/{id}` | 物理删除；被任务引用时返回 409 |
| POST | `/api/admin/experiments` | 创建实验（配置 + 数据集 + 前 N 条实例 + 重复 R 轮），同一事务内展开 N×R 条生成任务，返回 201 与实验管理视图 |
| GET | `/api/admin/experiments` | 实验分页列表，按 `created_at` 倒序；支持 `page` / `size` |
| POST | `/api/admin/experiments/{experiment_id}/judge` | 仅对已完成实验触发判分：为尚无判分任务的 `succeeded` 生成任务创建判分任务，返回 `{experiment_id, judge_task_ids}`；实验不存在 404，未完成 409 |
| GET | `/api/admin/datasets` | 数据集列表（不分页，按 `id` 升序，`id` / `name` / `revision` / `instance_count`） |
| GET | `/api/admin/datasets/{id}/instances` | 某数据集的实例分页（列表项只含 `id` / `dataset_id` / `instance_id`，不含 `data`），数据集不存在 404 |
| GET | `/api/admin/tasks` | 分页列表，只出元数据；支持 `page` / `size` |
| GET | `/api/admin/tasks/{task_id}` | 任务详情，含完整 `payload` |
| GET | `/api/admin/tasks/{task_id}/result` | 任务结果视图（三字段 `task_id` / `result` / `completed_at`，`result` 原样回显）；任务不存在或尚未完成返回 404「任务结果不存在」 |

任务接口的请求体与响应形状：

- 任务只能由实验展开：`POST /api/admin/tasks` 已下线，没有单独建任务的入口。`POST /api/admin/experiments` 只认 `name`、`description`、`agent_config_id`、`dataset_id`、`instance_count`、`repetitions` 六个字段，其余不受理并宽松忽略；`name` / `agent_config_id` / `dataset_id` 缺失或空白、`instance_count < 1`、`repetitions < 1` 返回 400 包装体；配置不存在返回 404「agent 配置不存在」，数据集不存在返回 404「数据集不存在」；`instance_count` 超过 `dataset_instance` 实际条数返回 400（不看 `dataset.instance_count`）。没有草稿态、也没有单独的发布接口，创建即 `running` 并一次性展开 N×R 条 `swebench_generate` 任务。
- 载荷由平台从 `dataset_instance.data` 原样复制，不接收调用方手写的载荷，也不在创建实验时重复做字段级校验或裁剪；`dataset_instance.data` 的形状由导入脚本负责（按 16 字段白名单落库并剔除金标 `patch`）。管理端触发判分时按来源任务的 `(dataset_id, instance_id)` 重读同一实例，载荷是 `data` 加上来源结果中的 `model_patch`。实验展开与判分创建统一走与 Benchmark 无关的通用任务提交接口，判分资格与载荷组装留在 SWE 业务侧。
- 列表项含 `task_id`、`agent_config_id`、`source_task_id`、`dataset_id`、`instance_id`、`experiment_id`、`repetition`、`executor`、`status`、`attempt`、`created_at`、`updated_at`，按 `created_at` 倒序，不含 `payload` 与配置名；详情再加 `payload`。判分任务的 `agent_config_id` 为 `null`、`source_task_id` 指向来源生成任务；生成任务的 `source_task_id` 为 `null`。列表不按执行器过滤，两类任务混排返回。
- 实验展开只产出生成任务：`executor` 固定 `swebench_generate`、`status` 固定 `pending`、`attempt` 为 0，`agent_config_id` 必填；判分任务不预建，也不在生成任务完成时自动创建。管理端在实验 `completed` 后调用 `POST /api/admin/experiments/{experiment_id}/judge` 按实验触发：只为该实验下尚无判分任务的 `succeeded` 生成任务（含空补丁）创建判分任务，跳过失败、耗尽与已有判分任务的来源；一个来源至多一条判分任务，本轮不支持重判。重复或并发触发最多只有一次请求新建任务，后到请求返回空列表；判分不改变实验完成态。判分任务继承来源任务的 `experiment_id` 与 `repetition`，走既有 claim / heartbeat / complete。
- `repetition` 是「同一实例的第几轮独立任务」（创建时定下、永不改写），与 `attempt`（同一条任务被领取几次的重试计数）是两列两回事；两个字段都不进 worker 协议，任务信封字段集不变。

配置删除保护：只要 `task` 表有引用该 `agent_config_id` 的行（无论任务状态），或 `experiment` 表有引用它的实验，删除返回 409，包装体 `code=409`，文案为「agent 配置已被 N 个任务引用，禁止删除」，其中 N 是任务引用行数与实验引用行数之和（判分任务的 `agent_config_id` 为空，不参与计数）；无引用时维持物理删除。服务层先统计引用数，数据库用 `ON DELETE RESTRICT` 外键兜底，撞车时同样翻译成 409。


worker 端（`controller/worker`，响应为裸对象，错误体 `{"detail": "..."}`）：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/tasks/claim` | 按自己的能力声明领取一条任务；命中 200 返回任务信封，无任务 204，请求体不合规 400，数据库不可用 503 |
| POST | `/api/tasks/{task_id}/heartbeat` | 续租，请求体 `{worker_id, attempt}`；命中 200 返回 `{lease_seconds}`，请求体不合规 400，任务不存在 404，归属冲突或执行编号冲突 409，租约失效 410，数据库不可用 503 |
| POST | `/api/tasks/{task_id}/complete` | 回传执行结果，请求体顶层 `{worker_id, attempt, status, result}`；命中 200 返回 `{accepted}`，协议不合规或结果体被该执行器的校验器拒绝 400，任务不存在 404，归属冲突或执行编号冲突 409，非 `claimed` / 租约失效 410，执行器没有结果校验器 500，数据库不可用 503 |

complete 的请求体顶层需要 `worker_id`、`attempt`、`status`、`result` 四个协议键，缺键或类型不对 400，多余字段忽略：`worker_id` 非空字符串、上限 128 字符；`attempt` 是整数且至少 1；`status` 只有 `ok` / `error` 二值，且是任务终态的唯一来源（`ok` → `succeeded`、`error` → `failed`）；`result` 必须是 JSON 对象。**平台不列举、不校验、不裁剪 `result` 里的键**，落库与管理端回显都是原文（`result` 列是数据库 JSON 类型，读回时键顺序与空白可能被规范化，不承诺字节级原样）。

结果体的形状由任务记录的执行器决定：平台内置一个按执行器分派的结果校验接口，实现类各自声明负责的 `executor` 并自动收集成注册表，同一个执行器被两处声明则应用启动失败。校验接口带 `status` 入参（`ok` / `error`），因为「`ok` 才要求某字段」这类规则只能看着它判；校验器不改 `status`、不碰归属与终态。只保留业务真正依赖的两个要求：`swebench_generate` 的 `ok` 要求 `result.model_patch` 是字符串（允许空串，判分任务靠它组装输入），`error` 不要求；`swebench_judge` 的 `ok` 要求 `result.resolved` 是布尔值，`error` 不要求。两个实现都不要求 `instance_id`、不与任务载荷比对、放行未知字段。校验不过 400；某个执行器没有实现则按平台缺陷返回 500。已完成任务、且 `attempt` 等于当前、`worker_id` 一致的重复提交 200 短路，不跑校验器、不改库；上一次尝试的 worker 重发同一份结果一律 410。

结果回传只落通用任务的结果，不创建判分任务，响应只有 `accepted`。判分任务由管理端在实验完成后按实验触发（见管理端接口）：一次选择在一个事务里为所有尚无判分任务的 `succeeded` 生成任务创建判分任务（`executor = swebench_judge`、`pending`、`attempt = 0`、归属三列全空、`agent_config_id` 为空、`source_task_id` 指向来源生成任务，载荷为数据集实例 16 字段样本加上来源结果中的 `model_patch`），并带上与来源相同的 `dataset_id`、`instance_id`、`experiment_id`、`repetition`；任一来源组装不出判分输入时整个请求失败，不新建任何判分任务。判分任务是独立的一行任务，有自己的 `attempt`、租约、worker 归属与结果，走同一套 claim / heartbeat / complete；一个生成任务至多一个判分任务（`UNIQUE(source_task_id)`），已有判分任务（无论状态，含旧数据中已有的）都被跳过，本轮不支持重判。数据库另有 CHECK 卡死「`executor = swebench_judge` ⇔ `source_task_id IS NOT NULL`」与自引用外键 `ON DELETE RESTRICT`。
| GET | `/api/agent-configs/{id}` | 只返回 `agent_config_id` 与 `config` |

领取的请求体即能力声明（`worker_id` + `executors` + 可选 `wait_seconds`）。只要求识别调用方并让查询可用：`worker_id` 非空字符串、`executors` 是非空字符串数组、`wait_seconds` 是 0～60 的数字，否则 400；未知字段、未知执行器和重复执行器都不拒绝（匹配不到就返回 204）。`wait_seconds` 缺省 30，允许小数；串接挂起时按固定 5 秒周期重试，期限用尽返回 204，`wait_seconds: 0` 只试一次。命中时返回的信封是一份自包含的裸对象，六个键：`task_id`、`agent_config_id`、`executor`、`payload`、`attempt`、`lease_seconds`（`attempt` 是本次领取授予的编号，尝试上限不下发）。判分任务的信封与生成任务同形，但 `agent_config_id` 为 `null`（键仍出现）；`source_task_id` 不进信封。每个 `payload` 的形状按 `executor` 区分。

并发领取用 `FOR UPDATE SKIP LOCKED` 跳过被别的事务锁住的行，因此同一条任务最多被分配一次；可领取队列是 `status IN ('pending', 'expired')`，**不定序**（没有 `ORDER BY`，队列索引是 `(status, executor)`，执行计划仍是 `Using index`）。每次领取把 `attempt` 加一：`pending → claimed` 得 1，`expired → claimed` 得 2 或 3；重领覆盖 `worker_id` / `claimed_at` / `lease_expires_at`，旧那次尝试的归属不留档，也不按 `worker_id` 回避（同一个 worker 可以重领自己上次那条）。租约默认 60 秒，可用 `agentlab.claim.lease-seconds` 调整，`claimed_at` 与 `lease_expires_at` 由数据库时钟计算，`lease_seconds` 本身不落库。

心跳的请求体是 `{"worker_id": ..., "attempt": ...}`：缺字段、`worker_id` 非字符串/空串/超长、`attempt` 非整数/小于 1 返回 400，多余字段忽略。命中时把 `lease_expires_at` 重置为「此刻 + `lease_seconds`」，`claimed_at` 保持首次领取时刻，续租次数与总时长都不设上限；响应只有 `{"lease_seconds": ...}` 一个键，取当下的配置值。

心跳与提交共用同一套判定顺序：**过期优先于归属，`attempt` 优先于归属**。

1. 任务不存在 → 404。
2. 状态不是 `claimed`（`pending` / `expired` / `exhausted`）→ 一律 410，不看 `worker_id` 与 `attempt`。`succeeded` / `failed` 只在请求 `attempt` 等于当前且 `worker_id` 一致时返回 200 幂等（仅 complete），其余一律 410。
3. 仍是 `claimed` 但租约已到期 → 410，并在同一条条件更新里按 `attempt` 惰性翻成 `expired`（`attempt` 1..2）或 `exhausted`（`attempt = 3`）。
4. 请求 `attempt` 小于当前 → 410（旧执行，租约已让给新的一次领取）。
5. 请求 `attempt` 大于当前 → 409「执行编号冲突」。
6. `attempt` 相等而 `worker_id` 不一致 → 409「任务不属于该 worker」。
7. 通过后：heartbeat 续租 200；complete 再按 `task.executor` 跑结果校验器（不过 400 且整个事务回滚），通过后落终态并插结果行。

`expired` **不是终态**：它回到可领取队列，立即可被任何 worker 重领，没有退避延迟。`exhausted` 才是终态，本轮不提供重置回 `pending` 的入口。

过期回收有两条路径、同时生效：心跳路径上的被动判定，加上一个每进程每 5 秒跑一次的补充扫描器（周期硬编码、不做配置项），单条条件更新用 `CASE WHEN attempt >= 3 THEN 'exhausted' ELSE 'expired' END` 一步定死落点，多实例同时扫天然幂等、不需要分布式锁。`expired` / `exhausted` 的行保留 `worker_id` / `claimed_at` / `lease_expires_at` 三列作为排查痕迹，所以「归属列非空 ⇔ 状态为 claimed」这条不变量自续租轮起不再成立。

`attempt` 的三条不变量（验收口径）：

1. 一次成功领取对应一个唯一的 `attempt`（`attempt` 只会因成功领取而加一，且每次领取恰好加一）。
2. 只有当前 `attempt` 的合法持有者（`worker_id` 也一致）能续租与首次提交。
3. 已失效的 `attempt` 永远不能重新生效（永远 410，不改任何列、不写结果）。

探针：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/actuator/health` | 健康检查 |

### 验证

```bash
curl http://127.0.0.1:8080/actuator/health
```

## CI（GitHub Actions）

工作流：`.github/workflows/ci.yml`，在 `develop` / `master` / `main` 的 push 与 PR 上触发，也可手动 `workflow_dispatch`。

| Job | 内容 | 说明 |
| --- | --- | --- |
| `Backend Test` | `./mvnw verify` | 编译 + 全部测试（含 Testcontainers 真实 MySQL 集成测试） |
| `Compose Smoke Test` | `docker compose build/up --wait` + 接口断言 | 校验 Dockerfile、compose 编排、MySQL 联调与配置接口链路 |
| `Frontend Check` | 检测到 `frontend/package.json` 才执行 | 目前目录为空，自动跳过 |

设计要点：

- **Maven Wrapper**：用 `./mvnw` 而非 `mvn`，CI 与本地使用完全一致的 Maven 3.9.16。
- **依赖缓存**：`actions/setup-java` 的 `cache: maven` 缓存 `~/.m2`，`cache-dependency-path` 指向 `backend/pom.xml`。
- **不重复构建镜像**：镜像构建与冒烟合并到 `compose-smoke`，用一次 `docker compose build` 同时验证 Dockerfile 可构建性与编排正确性。
- **镜像卫生检查**：断言运行用户为 `app`（非 root）、`/app/app.jar` 存在。
- **冒烟断言**：不只比 HTTP 200，还走完一条真实链路（新建配置 → 列表可见 → 新建任务 → 任务列表可见（且不含 `payload`）→ 任务详情可取 → 领取得到信封且状态变 `claimed` → 再领得 204 → 非法能力声明得 400 → worker 视图可取 → 删除被引用配置得 409 且文案含数量 → 另建无引用配置并删除成功 → 再取 404），能发现「服务起来了但表没迁移」这类问题。
- **失败留痕**：测试报告与 jar 作为 artifact 上传（保留 7 天）；冒烟失败时自动 dump `docker compose logs`。
- **并发控制**：`concurrency` + `cancel-in-progress`，同一分支新提交会取消旧流水线。
- **最小权限**：`permissions: contents: read`。

本地模拟 CI 步骤：

```bash
# 后端
cd backend && ./mvnw -B -ntp verify

# 镜像与冒烟
docker compose build
docker compose up -d --wait
curl -fsS http://127.0.0.1:8080/actuator/health
docker compose down -v
```

> 本机若有 MySQL 占用 8080/3306，先用 `.env` 改 `APP_PORT`，或使用 `APP_PORT=18080 docker compose up -d --wait`。
