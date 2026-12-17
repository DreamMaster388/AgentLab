-- 判分轮：task 增加来源生成任务列，判分任务不读配置（agent_config_id 可空）。
--
-- 已有行都是生成任务，source_task_id 自然为 null，不清空任何行：
-- 生成任务自身该列为空，判分任务指向来源生成任务，这条不变量由 CHECK 卡死。
ALTER TABLE task
    ADD COLUMN source_task_id CHAR(36) NULL COMMENT '来源生成任务编号；生成任务为空，判分任务必填' AFTER agent_config_id;

-- 判分不读配置：配置编号放开为可空，外键保留（被引用的配置仍不可删除）
ALTER TABLE task
    MODIFY COLUMN agent_config_id CHAR(36) NULL COMMENT '引用的配置编号；判分任务为空';

-- 溯源外键：来源任务不能脱离判分任务被删（与配置外键同一口径）
ALTER TABLE task
    ADD CONSTRAINT fk_task_source_task FOREIGN KEY (source_task_id)
        REFERENCES task (task_id) ON DELETE RESTRICT;

-- 「判分任务 ⇔ 有来源」：判分任务必须有来源，生成任务不能带来源
ALTER TABLE task
    ADD CONSTRAINT chk_task_source_task CHECK (
        (executor = 'swebench_judge' AND source_task_id IS NOT NULL)
            OR (executor = 'swebench_generate' AND source_task_id IS NULL)
    );

-- 一个生成任务至多一个判分任务（NULL 可重复，生成任务不受限）
ALTER TABLE task
    ADD CONSTRAINT uk_task_source_task UNIQUE (source_task_id);
