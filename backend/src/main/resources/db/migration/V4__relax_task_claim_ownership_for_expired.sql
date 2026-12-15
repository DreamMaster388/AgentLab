-- 续租/过期轮：expired 的行保留领取归属三列作为排查痕迹。
-- V3 的约束要求非 claimed 状态三列全空，那样过期任务的归属信息只能翻日志找。
-- 改为：pending 仍必须三列全空，claimed 与 expired 必须三列全非空。
-- 只有被领走的任务才会过期，所以「过期却无人认领」的行不该存在。
-- succeeded / failed 的归属归 complete 轮定义，本轮保持「三列全空」不变。
ALTER TABLE task
    DROP CONSTRAINT chk_task_claim_ownership;

ALTER TABLE task
    ADD CONSTRAINT chk_task_claim_ownership CHECK (
        (status IN ('claimed', 'expired')
            AND worker_id IS NOT NULL AND claimed_at IS NOT NULL AND lease_expires_at IS NOT NULL)
            OR
        (status NOT IN ('claimed', 'expired')
            AND worker_id IS NULL AND claimed_at IS NULL AND lease_expires_at IS NULL)
    );
