package com.agentlab.service;

import com.agentlab.mapper.ExperimentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 实验完成态的补充扫描器：周期把「名下任务都已落终态」的运行中实验刷成 {@code completed}
 * 并写入 {@code completed_at}。
 *
 * <p>组内终态 = {@code succeeded} / {@code failed} / {@code exhausted}；只要还有
 * {@code pending} / {@code claimed} / {@code expired} 的任务就还是运行中。生成任务全失败
 * 也算完成，不要求存在成功任务。
 *
 * <p>一次扫描就是一条条件 UPDATE（{@code NOT EXISTS} 未终态任务），不分批、不加锁：
 * 多实例同时扫时同一行只会被刷一次，后写者影响 0 行，天然幂等；完成时间由数据库时钟写入。
 *
 * <p>周期 5 秒写死，不做配置项——与 {@link TaskLeaseSweeper} 同一个理由：它决定「完成后
 * 多久能被看见」，是行为的一部分。扫描异常被吞掉并记日志，一个周期失败不影响下一个周期。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExperimentCompletionSweeper {

    /** 扫描周期（毫秒）。写死为 5 秒，见类注释。 */
    static final long SWEEP_INTERVAL_MILLIS = 5_000L;

    private final ExperimentMapper experimentMapper;

    /**
     * 定时入口：按固定周期扫一次。异常不外抛——定时任务抛异常会被调度器停掉后续执行，
     * 而一次扫描失败（比如数据库抖动）不该让完成态刷新永久停摆。
     */
    @Scheduled(fixedDelay = SWEEP_INTERVAL_MILLIS)
    public void sweep() {
        try {
            int completed = sweepOnce();
            if (completed > 0) {
                log.info("落完成态实验 {} 条", completed);
            }
        } catch (Exception ex) {
            log.warn("刷新实验完成态失败，下个周期继续: {}", ex.getMessage());
        }
    }

    /**
     * 扫描一次并返回被刷成 {@code completed} 的实验数。
     *
     * <p>单独暴露成方法是为了让测试能直接触发一次扫描，不必等 5 秒周期。
     */
    public int sweepOnce() {
        return experimentMapper.completeFinishedExperiments();
    }
}
