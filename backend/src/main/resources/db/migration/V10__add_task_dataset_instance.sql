-- 任务绑定数据集实例：task 记住自己来自哪条 dataset_instance（数据集编号 + 实例编号两列）。
--
-- 旧行没有数据集关联、载荷也缺字段（16 字段变更前），开发阶段不留兼容：
-- 先删结果再删任务（外键 RESTRICT 要求如此），再加非空列。
DELETE FROM task_result;
-- 判分任务通过 source_task_id 引用生成任务，自引用外键 RESTRICT 要求先删判分任务，
-- 再删其余生成任务；否则删除生成任务时会撞上仍指向它的判分任务。
DELETE FROM task WHERE source_task_id IS NOT NULL;
DELETE FROM task;

ALTER TABLE task
    ADD COLUMN dataset_id  VARCHAR(64)  NOT NULL COMMENT '所属数据集编号' AFTER agent_config_id,
    ADD COLUMN instance_id VARCHAR(128) NOT NULL COMMENT '数据集内的实例编号' AFTER dataset_id;

-- 只建到 dataset 的外键：本轮数据集与实例都不可删改，外键兜底的是「数据集不悬空」。
-- 不建到 dataset_instance 的复合外键（那需要额外的 UNIQUE(dataset_id, instance_id)）。
ALTER TABLE task
    ADD CONSTRAINT fk_task_dataset FOREIGN KEY (dataset_id)
        REFERENCES dataset (id) ON DELETE RESTRICT;

-- 判分入队按任务行的两列回读同一实例，这段查找走这个索引
ALTER TABLE task
    ADD INDEX idx_task_dataset_instance (dataset_id, instance_id);
