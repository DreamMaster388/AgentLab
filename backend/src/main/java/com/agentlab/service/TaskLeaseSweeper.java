package com.agentlab.service;

import com.agentlab.entity.Task;
import com.agentlab.mapper.TaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 过期租约的补充扫描器：周期把「仍是 {@code claimed} 但租约已到期」的行翻到它的落点——
 * {@code attempt < 3} 落 {@code expired}（回到可领取队列），{@code attempt = 3} 落终态
 * {@code exhausted}。
 *
 * <p>心跳路径上已有被动判定，但那只在 worker 再来心跳时才发生；worker 崩溃、失联或被
 * 杀掉之后没人再来，这一行就会永远僵在 {@code claimed}。扫描器补的就是这段：不需要任何
 * 请求到达，时间一到自己刷。
 *
 * <p>一次扫描就是一条条件 UPDATE（{@code status = 'claimed' AND lease_expires_at <= NOW(3)}），
 * 落点由同一条语句里的 {@code CASE} 一步决定，不分批、不加锁：多实例同时扫时同一行只会被
 * 刷一次，后写者影响 0 行，天然幂等。
 *
 * <p>周期 5 秒写死，不做配置项——与领取的长轮询扫描周期同一个理由：它决定「过期后多久
 * 能被看见」，是行为的一部分。扫描异常被吞掉并记日志，一个周期失败不影响下一个周期。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskLeaseSweeper {

    /** 扫描周期（毫秒）。写死为 5 秒，见类注释。 */
    static final long SWEEP_INTERVAL_MILLIS = 5_000L;

    private final TaskMapper taskMapper;

    /**
     * 定时入口：按固定周期扫一次。异常不外抛——定时任务抛异常会被调度器停掉后续执行，
     * 而一次扫描失败（比如数据库抖动）不该让回收永久停摆。
     */
    @Scheduled(fixedDelay = SWEEP_INTERVAL_MILLIS)
    public void sweep() {
        try {
            int expired = sweepOnce();
            if (expired > 0) {
                log.info("回收过期租约 {} 条", expired);
            }
        } catch (Exception ex) {
            log.warn("回收过期租约失败，下个周期继续: {}", ex.getMessage());
        }
    }

    /**
     * 扫描一次并返回被翻成 {@code expired} 或 {@code exhausted} 的行数。
     *
     * <p>单独暴露成方法是为了让测试能直接触发一次扫描，不必等 5 秒周期。
     */
    public int sweepOnce() {
        return taskMapper.expireOverdueLeases(Task.MAX_ATTEMPTS);
    }
}
