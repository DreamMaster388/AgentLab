# 0012 数据集实例表与写入时解析载荷快照

- 状态：已接受（2026-12-17）；"后端载荷校验器与契约共用形状"已由 ADR 0014 放宽，判分触发与回查时机已由 [ADR 0015](0015-manual-experiment-judge-and-generic-task-submission.md) 调整；导入时剔除 gold `patch` 与快照重读仍有效

平台引入 `dataset` 与 `dataset_instance` 两张表，`dataset_instance.data` 存**剔除 gold `patch` 后的完整原始样本（16 字段）**，作为生成与判分共用的同一份载荷底本；生成任务创建与管理端触发判分时各读一次 `dataset_instance` 解析 `data` 写进 `task.payload`，claim 与 complete **都不回查**数据集表，只有管理端按实验触发判分时按 `dataset_id` + `instance_id` 回查一次。`task` 以 `dataset_id` + `instance_id` 两列记住实例。

**为什么是「写入时解析快照」而不是 claim 时 join。** claim 的取件语句只 `SELECT` 主键保住 `FOR UPDATE SKIP LOCKED` 的并发度（ADR 0006），若换成 join 取实例数据会退化成回表或改变锁范围，把整个领取路径的并发模型重新推一遍；而 complete 在 `task` 行上做结果校验与判分入队，也要求载荷随手可取。代价是同一实例的字段在 `task.payload` 里多存一份副本（几十 KB/行），且 dataset_instance 若在任务创建后改了数据，已建任务仍跑旧快照——本轮数据集只读、不做增删改，这个「旧快照」窗口在协议上不存在。`task` 记 `dataset_id` + `instance_id` 两列而不是单一实例主键外键或 UUID 引用：两列在管理端视图里直接可读，也使得判分入队回读「同一实例」时不依赖 `dataset_instance.id` 的拼接规则。

**为什么 `dataset_instance.data` 就剔除 gold `patch`。** gold `patch` 是标准答案，下发即泄漏（ADR 0004 已用白名单拒绝未知字段来挡它）；若原始样本含 `patch` 而装载时才剥，剥离逻辑写漏一处就泄漏，且「`data` 里有什么」和「载荷里有什么」两个答案各有各的口径。导入时一次剔除、`data` 就是 16 字段白名单，校验器与契约共用这一形状；代价是 `dataset_instance.data` 不是字面意义上的「完整原始样本」，日后若需要标准答案做对照，得另建列或另存数据集原文件。

**为什么 `task` 只建到 `dataset` 的外键，不建到 `dataset_instance` 的复合外键。** `dataset_instance` 的 `instance_id` 不缺唯一性约束（同数据集内唯一），复合外键 `(dataset_id, instance_id)` 需要额外 `UNIQUE` 键。本轮数据集与实例都不可删改，外键的兜底价值尚未体现，代价却是多一条复合键与索引维护；生成任务的 `dataset_id` 外键已经保证引用不悬空。将来引入数据集删除或重导时，再决定是否补上这条复合外键。

**代价汇总**：`task` 多两列与一个外键、`task.payload` 多一份副本、数据集写入方（导入脚本）负责维持 `instance_count`、旧行的历史载荷形状不再兼容（本轮迁移清空旧任务）。外部载荷形状（16 / 17 字段、删 `test_files`）、表结构与契约都变了，回退成本高，且「为什么载荷是快照而不是 join」不看本记录很难解释，因此留档。
