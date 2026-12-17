# Spec: 数据集与数据集实例表，载荷补齐为完整实例记录

本轮只写差异。任务生命周期、`attempt` / 租约 / 过期回收、complete 的公共判定顺序、结果校验器与判分任务自动入队继续有效，见 `contracts/openapi.yaml`、`docs/sdlc/feat/judge-task/spec.md`、`docs/sdlc/refactor/task-result-envelope/spec.md`。术语见 `GLOSSARY.md`，取舍见 `docs/adr/0012-dataset-instance-and-snapshot-payload.md`。

## 问题

平台的实例数据没有落点：`POST /api/admin/tasks` 要调用方手工塞一整份 `payload`，平台无从知道这条任务用的是哪个数据集、哪条实例，也不能保证字段齐。判分 worker 拿到的载荷还少了官方 harness 硬读的四个字段（`repo`、`version`、`log_parser`、`eval_type`），跑判分直接抛 `KeyError 'repo'`；同时载荷里带了一个数据集根本不存在的 `test_files`。

## 方案

平台自己持有数据集（有哪些）与数据集实例（每条 SWE-bench 实例）。创建任务改为指定 `agent_config_id` + `dataset_id` + `instance_id`，平台从实例的原始样本解析出载荷落库；生成成功入队判分任务时再解析同一条实例、加上 `model_patch`。管理端能列出数据集与分页查看某数据集的实例（只读，不做增删改）。载荷固定为生成 16 字段、判分 17 字段（`test_files` 移除，金标 `patch` 从源头就不存在）。原先就存在的库先清空旧任务行，再导入 `SWE-bench Lite` 全部 300 条。

## 用户故事

1. 作为管理端使用者，我想在创建任务时只选数据集与实例编号，以便不必手工拼一份完整载荷。
2. 作为管理端使用者，我想看到平台上有哪些数据集、每个有多少实例、某数据集有哪些实例，以便选用。
3. 作为 worker 运维者，我想生成与判分载荷都带官方 harness 需要的全部字段，以便判分不会再因缺字段跑不起来。
4. 作为平台维护者，我想标准答案补丁永远不进载荷、也不进数据集实例表，以便不会泄漏给 worker。
5. 作为平台维护者，我想实例数据只在写入任务与入队判分时各读一次，以便领取与提交路径不因回查数据集而降并发能力。
6. 作为平台维护者，我想 `SWE-bench Lite` 的 300 条能一条命令可重跑地导入，以便本地库随时能回到最新数据。

## 实现决策

**两张新表**。`dataset`：`id`（可读 slug 主键，如 `swebenchlite`）、`name`、`revision`、`instance_count`。`dataset_instance`：`id`（主键，`<dataset_id>:<instance_id>`）、`dataset_id`（外键 `ON DELETE RESTRICT`）、`instance_id`（数据集内的实例编号）、`data`（`JSON`）。`name` / `revision` NOT NULL 且写入时校验非空、VARCHAR 定长防超长；`instance_count` 由写入方维护、非负，不做触发器重算；不加 `(name, revision)` 唯一约束；`dataset_instance` 的 `instance_id` 只要求同一数据集内唯一（主键拼法已保证）。

**`data` 的字段集**。导入时即剔除金标 `patch`，`data` 恒为 16 字段：`instance_id`、`image`、`problem_statement`、`eval_script`、`test_patch`、`FAIL_TO_PASS`、`PASS_TO_PASS`、`repo`、`version`、`log_parser`、`eval_type`、`base_commit`、`environment_setup_commit`、`created_at`、`difficulty`、`hints_text`。这是生成与判分共用的同一份载荷底本。

**任务关联与删除保护**。`task` 新增 `dataset_id` + `instance_id` 两列（非空），并只建 `task.dataset_id -> dataset.id` 外键（`ON DELETE RESTRICT`），不建到 `dataset_instance` 的复合外键。生成任务与判分任务各自填自己那条实例的两列。管理端任务视图的列表项与详情都带这两列。

**数据流：写入时解析，不回查**。创建生成任务：校验请求与配置存在 → 按 `(dataset_id, instance_id)` 查 `dataset_instance` → 解析 `data` 作 `task.payload`。生成任务 `ok` 的同一事务里入队判分任务：按生成任务的 `(dataset_id, instance_id)` 再查一次同一实例 → 解析 `data` 加 `model_patch` 作判分任务载荷。claim / complete 不回查数据集表。入队回读时实例不存在的窗口不作专门处理分支。

**两份载荷校验器改为 16 / 17 字段白名单**。生成载荷 16 字段、判分载荷 16 + `model_patch`；字段必填、拒绝未知字段（于是生成载荷里出现 `patch` 或 `model_patch`、判分载荷里缺 `model_patch` 都是 400）。允许空串的只有 `test_patch`、`hints_text`、`difficulty`；`FAIL_TO_PASS` / `PASS_TO_PASS` 允许空数组但元素非空；其余字符串非空、`instance_id` 保留格式约束、`model_patch` 是字符串可为空串。任务信封 schema 与示例同步为这份形状（删 `test_files`）。

**管理端创建任务**。`POST /api/admin/tasks` 入参为 `{agent_config_id, dataset_id, instance_id}`；旧 `payload` 字段不再支持、传入被忽略。缺 `dataset_id` / `instance_id` 400；实例不存在 404「数据集实例不存在」；配置不存在保持 404。仍只产生 `swebench_generate`。

**管理端只读接口**。`GET /api/admin/datasets`：全量列表不分页，按 `id` 升序，字段 `id / name / revision / instance_count`。`GET /api/admin/datasets/{id}/instances`：分页，`page` / `size` 口径与错误体与任务列表一致（缺省 1/20、越界夹紧、非整数 400 包装体），响应为统一分页形状，列表项只含 `id / dataset_id / instance_id`（不含 `data`），按 `instance_id` 升序；数据集不存在 404。

**迁移与导入**。新迁移建两表、给 `task` 加两列与外键，并清空旧 `task_result` / `task` 行（旧行没有数据集关联、载荷也缺字段）。导入脚本（跑在 `agent_env`，读本机 HF 缓存快照）生成 SQL 经 `mysql` 客户端执行，幂等可重跑，导入 `SWE-bench Lite` 全部 300 条：`id = swebenchlite`、`name = SWE-bench Lite`、`revision = b0dde1093fe417d83b7184254edf8199c1f0dff5`、`instance_count = 300`、实例 `id = swebenchlite:<instance_id>`。本地 `agentlab` 库 drop 重建后由后端启动时 Flyway 从 V1 跑到最新。

## 测试决策

均走真实 MySQL 与真实 Flyway；按接口 seam，断言到意图：

- **管理端任务接口**：按数据集实例创建任务成功并落库，管理端列表与详情带 `dataset_id` / `instance_id`；缺两字段 400、实例不存在 404、配置不存在 404；被引用配置删除仍 409。
- **complete 接口**：生成 `ok` 自动入队的判分任务载荷是 17 字段且含 `model_patch`、无 `patch`；实例 `data` 混入未知字段（如 `patch`）或载荷形状不对时 400 且事务回滚。
- **claim 接口**：生成信封载荷为 16 字段、判分信封 17 字段，均无 `test_files`、无 `patch`。
- **数据集只读接口**：列表按 `id` 升序返回四字段；实例列表分页、只含三项、按 `instance_id` 升序；分页参数越界夹紧、非整数 400；不存在的数据集 404。
- **迁移与导入**：Flyway 后两表与 `task` 新列/外键存在；导入脚本跑两遍结果仍是 300 条且 `instance_count = 300`、`data` 全 16 字段无 `patch`。
- **契约**：`contracts/schemas` 与 `contracts/examples` 按 16/17 字段与新入参更新，跑 `contracts/validate.py` 通过；反向用例断言生成载荷含 `model_patch` / `patch` 被拒。

不测：worker 实际判分执行、claim 并发与租约行为（沿用既有测试）、前端、导入脚本的 HF 下载路径。

规格已写；新增第六个 seam（mock worker + 其集成测试）。

## 测试决策（增补）

- **mock worker**：`scripts/mock_worker.py`（`/usr/bin/python3`，零新依赖，仿 MyCode 主循环：claim → 定时 heartbeat → sleep 代替工作 → complete），可同时跑多个实例。CLI 控制 sleep 秒数（默认 3s）、`--worker-id`（缺省进程唯一）、能力集（默认两种执行器都报）、`--fail`（回 `error`）、`--empty-patch`（生成 `ok` 但空补丁）。
- **mock worker 集成测试**：后端集成测试（真实 MySQL + Flyway + 随机端口）拉起两个并发 mock worker 子进程，验证完整链路：创建生成任务 → worker 领取并续租 → 生成 `ok` 回传 → 平台自动入队判分任务 → 判分 worker 领取并续租 → 判分 `ok` 回传 `resolved`，断言最终任务与结果状态齐全。该 seam 不止验证 mock worker 自身，同时端到端验证本轮数据流（数据集实例 → 载荷 → 判分入队 → 信封）。

## 不在范围

- 数据集与实例的任何增删改接口、前端页面。
- `instance_count` 的自动维护（触发器或查询时重算）。
- `dataset_instance` 到 `task` 的复合外键、`(name, revision)` 唯一约束。
- 重导数据集后刷新已建任务的载荷快照。
- 修改 `MyCode` 的 worker 代码、让 mock worker 执行真实生成/判分（均以 sleep 代替）。

## 补充说明

已知限制：`task.payload` 是写入时快照，数据集若日后改动不会回溯到已有任务（本轮数据集只读，无此窗口）；判分任务与生成任务的 `agent_config_id` 可为空是上一轮既有语义。术语见 `GLOSSARY.md` 的「数据集」「数据集实例」，取舍见 `docs/adr/0012-dataset-instance-and-snapshot-payload.md`。`contracts/schemas` 与 `contracts/examples` 长期未跟上实现，本轮一并对齐。
