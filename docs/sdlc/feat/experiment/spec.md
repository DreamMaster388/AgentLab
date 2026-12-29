# Spec: 实验层级（实验表 + 任务归属实验与重复轮次）

本轮只写差异。任务生命周期、`attempt` / 租约 / 过期回收、claim / heartbeat / complete 协议与信封、判分任务自动入队、数据集与实例只读接口继续有效，见 `contracts/openapi.yaml`、`docs/sdlc/feat/task-dataset/spec.md`、`docs/sdlc/feat/judge-task/spec.md`。术语见 `GLOSSARY.md`，取舍见 `docs/adr/0013-experiment-layer-and-repetition.md`。

## 问题

平台现在只能一条一条建任务：想用同一份配置在同一个数据集上跑「取前 N 条实例、每条重复 R 轮」时，操作者得手工建 N×R 条任务，发出去之后也没有任何东西把它们归成一组，看不出这组跑没跑完。任务行也不记「这是第几轮」，事后只能按创建时间人肉归并。

## 方案

新增「实验」一层：一条实验 = 一份配置 + 一个数据集 + 取前 N 条实例 + 每条实例重复 R 轮。创建实验时平台在同一个事务里把 N×R 条生成任务一起建出来，每条都记住自己属于哪个实验、是第几轮。实验状态只有 `running` / `completed`，创建即 `running`；后台周期扫描发现组内所有任务都终态了就落 `completed` 与完成时间。

管理端不再能单独建一条任务（`POST /api/admin/tasks` 下线），任务只能由实验展开；实验列表可分页查，本轮不做实验详情。任务列表与详情多出「所属实验」与「轮次」两个字段。worker 侧一行都不改。

## 用户故事

1. 作为管理端使用者，我想一次提交就发出「取前 N 条实例、每条跑 R 轮」的整组任务，以便不必手工逐条建。
2. 作为管理端使用者，我想在任务列表看出每条任务属于哪个实验、是第几轮，以便把结果按组对上号。
3. 作为管理端使用者，我想在实验列表看到每个实验的参数、状态与完成时间，以便知道哪组还没跑完。
4. 作为平台维护者，我想组内任务全落终态后实验自己变成完成，以便不用人工盯进度。
5. 作为平台维护者，我想被实验引用的配置删不掉，以便不会留下找不到配置的实验。
6. 作为 worker 运维者，我想 worker 侧协议、信封与执行器都不用跟着改，以便这轮不必升级 worker。

## 实现决策

**experiment 表**：`experiment_id`（CHAR(36) 主键，平台生成的 UUID）、`name`（VARCHAR(128)，必填、**允许重名**）、`description`（TEXT，可空）、`agent_config_id`（CHAR(36)，外键 `ON DELETE RESTRICT`）、`dataset_id`（VARCHAR(64)，外键 `ON DELETE RESTRICT`）、`instance_count`（INT，N）、`repetitions`（INT，R）、`status`（VARCHAR(32)，**只允许 `running` / `completed`**）、`created_at`、`completed_at`（可空）。需求字段里的 `started_at` **已删除**（创建即启动，恒等于 `created_at`），需求里的 `pending` 状态也不做：没有草稿态、没有单独的「发布」动作，创建即展开。

**展开规则**：取该数据集 `instance_id` **升序**的前 N 条实例（字典序，与数据集实例分页一致，**不随机**），每条实例展 R 条 `swebench_generate` 任务，`repetition` 取 1..R，共 N×R 条，全部 `pending`、`attempt = 0`，载荷由各自实例的 `data` 解析（沿用现有生成载荷校验）。判分任务**不预建**，仍由生成任务提交 `ok` 时自动入队，并继承该生成任务的 `experiment_id` 与 `repetition`。

**完成态**：一个实验当且仅当它名下所有任务都终态（`succeeded` / `failed` / `exhausted`）时算完成；生成任务全失败也算完成，不要求存在成功任务。由新增的周期扫描器（`@Scheduled`，周期 5 秒写死，异常只记日志不外抛）判定并写入 `completed` / `completed_at`，时间取数据库时钟；实验创建后至少有一条任务，因此不存在「空实验瞬间完成」。

**校验与错误码**：`name` / `agent_config_id` / `dataset_id` 缺失或空白、`instance_count < 1`、`repetitions < 1` 一律 400；配置不存在 404「agent 配置不存在」；数据集不存在 404「数据集不存在」；`instance_count` 超过该数据集在 `dataset_instance` 里的**实际行数** 400（不读 `dataset.instance_count`）。**不设 N×R 的人工上限**：不因量大拒绝，原子性由单事务保证。

**task 新增两列**：`experiment_id`（CHAR(36)，外键 → `experiment(experiment_id)` `ON DELETE RESTRICT`）与 `repetition`（INT）。需求原文写的是「允许为空 / 独立任务允许为空」，**本轮定为两列均 NOT NULL**：独立建任务的入口同时下线，任务只能由实验展开，「无实验的任务」没有产生路径。不加 `repetition >= 1` 之类的 CHECK，也不加 `UNIQUE(experiment_id, instance_id, repetition)`（展开只在创建事务里跑一次）。**`repetition` 与 `attempt` 是两件事**：前者是「同一实例建了第几条互相独立的任务」，定下即不改；后者是「同一条任务被领取了几次」。两列都进管理端任务列表项与详情，**不进任务信封、不进任何 worker 协议**。

**管理端接口**：新增 `POST /api/admin/experiments`（创建即展开，201 返回实验字段，不附带展开出的任务）与 `GET /api/admin/experiments`（分页，`page` / `size` 夹紧与分页响应形状同任务列表，按 `created_at` 倒序，列表项为实验全部字段）。**删除 `POST /api/admin/tasks`**（及其请求体、服务方法与契约定义）：这是破坏性接口变更，调用方只能改走实验接口（要一条单任务就建 N=1、R=1 的实验）。任务列表 / 详情 / 结果三个既有接口与路径不变，列表不加按 `experiment_id` 的过滤参数。

**配置删除保护扩到实验**：`experiment.agent_config_id` 也计入引用，有实验引用时删除配置仍 409，文案沿用、计数为任务与实验两类引用之和。

**迁移**：新迁移先清空 `task_result` 再清空 `task`（旧行没有实验归属而两列 NOT NULL；开发阶段不为过期持久化内容作兼容），再建 `experiment`、给 `task` 加两列与外键。

**契约**：`contracts/openapi.yaml` 删掉建任务路径、加上两条实验路径与任务视图两字段；`contracts/schemas/task-envelope.schema.json`、`claim` / `heartbeat` / `complete` 的 schema 与示例**不变**。

## 测试决策

均走真实 MySQL + 真实 Flyway + 真实 HTTP，按接口 seam 断言到意图：

- **创建实验接口**：成功时 201 且返回实验字段、状态为 `running`、完成时间为空；落库任务数恰为 N×R，`instance_id` 取的是实例编号升序的前 N 条（不是随机、不是全集），`repetition` 覆盖 1..R 且每对（实例, 轮次）恰一条；缺字段与 `instance_count = 0` / `repetitions = 0` 400；配置或数据集不存在 404；N 超过该数据集实际实例行数 400（同时断言「实际行数」而非 `dataset.instance_count`：把后者写成更大值也照样 400）；实验重名不报错。
- **实验列表接口**：分页、按创建时间倒序、分页参数越界夹紧与非整数 400，列表项含全部实验字段。
- **任务管理端接口**：列表项与详情含 `experiment_id` / `repetition`；`POST /api/admin/tasks` 已不存在（请求落到 405 或 404，断言不再是 201）。
- **claim / complete 既有接口**：实验展开出的任务能照常被领取，**任务信封字段集不变**（不含 `experiment_id` / `repetition`）；生成任务 `ok` 自动入队的判分任务继承同一个 `experiment_id` 与 `repetition`。
- **完成态扫描**：直接触发一次扫描（不等 5 秒周期）；组内任务全终态（含「生成全失败、无判分任务」与「生成成功且判分也终态」两种）的实验被刷成 `completed` 且写入完成时间，仍有 `pending` / `claimed` 任务的实验不动；重复扫幂等。
- **迁移与表结构**：`experiment` 列的类型、可空性、外键与状态取值范围符合规格；`task` 两新列 NOT NULL 且有外键；迁移前的旧任务行被清空。
- **配置删除保护**：被实验引用但已无任务引用的配置删除仍 409；两者都不引用时删除成功。
- **CI**：验收以 `./mvnw verify` 全绿（这些集成测试即其中一部分）加契约校验通过为准。`compose-smoke` 里依赖已删接口的那一段（建单条任务）必须改：改为 `POST /api/admin/experiments` 建实验，后续领取、被引用配置 409 等既有断言继续跑。

不测：实验详情 / 过滤 / 取消 / 重跑（本轮不做）、worker 侧任何行为（协议不变，沿用既有测试）、定时调度周期本身（只调扫描方法）、超大 N×R 的性能。

## 不在范围

- 实验详情接口、按 `experiment_id` 过滤任务列表、实验的删除 / 取消 / 重跑 / 重判。
- 任何独立创建单条任务的入口（含管理端与脚本）。
- 实验结果的汇总视图或聚合指标（成功率、轮次对比）。
- 前端页面。
- `MyCode` worker 仓库的任何改动。

## 补充说明

已知限制：`dataset.instance_count` 不参与校验与维护；N×R 条任务在创建请求的事务内一次插入，规模很大时该请求会变慢（无上限、无异步）；`POST /api/admin/tasks` 是破坏性删除，旧调用方必须改走实验接口；被引用配置的 409 文案仍只说「任务引用」，计数包含实验引用但不单独区分。

术语见 `GLOSSARY.md` 的「实验（experiment）」「重复轮次（repetition）」，取舍见 `docs/adr/0013-experiment-layer-and-repetition.md`。`contracts/schemas` 与 `examples` 本轮不变。
