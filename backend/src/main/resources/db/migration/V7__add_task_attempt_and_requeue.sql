-- 尝试轮：新增 attempt 列、expired 重新可领取、耗尽落终态 exhausted。
--
-- 历史行没有 attempt：给一条 claimed 行回填「第几次」只能靠编造，而 claimed / expired /
-- succeeded / failed 按下面的 CHECK 都必须 attempt >= 1。开发阶段不为过期数据作兼容，
-- 直接清空任务与结果两张表（先删结果，外键 RESTRICT 要求如此）。
DELETE FROM task_result;
DELETE FROM task;

ALTER TABLE task
    ADD COLUMN attempt INT NOT NULL DEFAULT 0 COMMENT '领取计数：pending 为 0，每次领取加一，硬编码上限 3' AFTER status;

-- 新状态取值：exhausted（租约过期且尝试次数耗尽）
ALTER TABLE task
    DROP CONSTRAINT chk_task_status;
ALTER TABLE task
    ADD CONSTRAINT chk_task_status CHECK (status IN ('pending', 'claimed', 'expired', 'succeeded', 'failed', 'exhausted'));

-- attempt 与状态绑死：expired 只允许 1..2（attempt = 3 的到期直接落 exhausted），
-- exhausted 只能是 3。数据库把这条不变量卡死，应用侧就不必再判「超限还能不能领」。
ALTER TABLE task
    ADD CONSTRAINT chk_task_attempt CHECK (
        (status = 'pending' AND attempt = 0)
            OR (status IN ('claimed', 'succeeded', 'failed') AND attempt BETWEEN 1 AND 3)
            OR (status = 'expired' AND attempt BETWEEN 1 AND 2)
            OR (status = 'exhausted' AND attempt = 3)
    );

-- 归属三列非空规则沿用 V5，并把新终态 exhausted 加入
ALTER TABLE task
    DROP CONSTRAINT chk_task_claim_ownership;
ALTER TABLE task
    ADD CONSTRAINT chk_task_claim_ownership CHECK (
        (status IN ('claimed', 'expired', 'exhausted', 'succeeded', 'failed')
            AND worker_id IS NOT NULL AND claimed_at IS NOT NULL AND lease_expires_at IS NOT NULL)
            OR
        (status = 'pending'
            AND worker_id IS NULL AND claimed_at IS NULL AND lease_expires_at IS NULL)
    );

-- 领取不再定序：队列索引收窄成 (status, executor)。原先的 (status, executor, created_at)
-- 里 created_at 只服务于 FIFO 排序，而跨 pending / expired 两种状态的 ORDER BY 会引入
-- 排序、覆盖索引退化成回表 + filesort，SKIP LOCKED 的并发度随之塌陷。
ALTER TABLE task
    DROP INDEX idx_task_queue;
ALTER TABLE task
    ADD INDEX idx_task_queue (status, executor);
