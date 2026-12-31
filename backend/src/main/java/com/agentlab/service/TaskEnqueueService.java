package com.agentlab.service;

import com.agentlab.entity.Task;
import com.agentlab.mapper.TaskMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 通用任务入队通道：业务模块把任务描述批量交给它落成待领取任务。
 *
 * <p>这里不认识任何具体执行器，也不解释载荷：只做通用字段检查并写入初始状态与尝试编号。
 * 事务使用调用方已有事务（没有则新开一个），一批任务要么全部落库、要么全部回滚。
 */
@Service
@RequiredArgsConstructor
public class TaskEnqueueService {

    private static final String STATUS_PENDING = "pending";

    private final TaskMapper taskMapper;

    /**
     * 批量入队任务并返回新建编号。调用方必须保证业务先决条件已满足。
     */
    @Transactional
    public List<String> enqueueAll(List<TaskEnqueue> enqueues) {
        List<String> taskIds = new ArrayList<>(enqueues.size());
        for (TaskEnqueue enqueue : enqueues) {
            requireGenericFields(enqueue);
            Task task = new Task();
            task.setTaskId(UUID.randomUUID().toString());
            task.setExperimentId(enqueue.getExperimentId());
            task.setRepetition(enqueue.getRepetition());
            task.setAgentConfigId(enqueue.getAgentConfigId());
            task.setDatasetId(enqueue.getDatasetId());
            task.setInstanceId(enqueue.getInstanceId());
            task.setSourceTaskId(enqueue.getSourceTaskId());
            task.setExecutor(enqueue.getExecutor());
            task.setPayload(enqueue.getPayload());
            task.setStatus(STATUS_PENDING);
            task.setAttempt(0);
            taskMapper.insert(task);
            taskIds.add(task.getTaskId());
        }
        return taskIds;
    }

    private static void requireGenericFields(TaskEnqueue enqueue) {
        if (enqueue == null
                || enqueue.getExperimentId() == null
                || enqueue.getDatasetId() == null
                || enqueue.getInstanceId() == null
                || enqueue.getPayload() == null
                || enqueue.getExecutor() == null
                || enqueue.getExecutor().isBlank()) {
            throw new IllegalArgumentException("任务描述缺少通用必填字段");
        }
    }
}
