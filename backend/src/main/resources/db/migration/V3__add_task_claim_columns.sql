-- 领取轮：记录任务归属与租约。
-- 三列只在 status = 'claimed' 期间有值；租约时长本身不落库，
-- 可由 lease_expires_at - claimed_at 推出，避免第二份真相。
ALTER TABLE task
    ADD COLUMN worker_id        VARCHAR(128) NULL COMMENT '领取该任务的 worker 身份，claim 时写入' AFTER status,
    ADD COLUMN claimed_at       DATETIME(3)  NULL COMMENT '领取时刻，由数据库时钟生成' AFTER worker_id,
    ADD COLUMN lease_expires_at DATETIME(3)  NULL COMMENT '租约到期时刻，= claimed_at + lease_seconds' AFTER claimed_at;

-- 已领的任务必须能说清是谁、何时领的、租约何时到期；其余状态不允许残留租约。
-- 用显式命名，便于迁移与测试按名断言，也便于回滚时定位。
ALTER TABLE task
    ADD CONSTRAINT chk_task_claim_ownership CHECK (
        (status = 'claimed' AND worker_id IS NOT NULL AND claimed_at IS NOT NULL AND lease_expires_at IS NOT NULL)
            OR
        (status <> 'claimed' AND worker_id IS NULL AND claimed_at IS NULL AND lease_expires_at IS NULL)
    );
