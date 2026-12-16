package com.agentlab.dto;

import com.agentlab.entity.TaskResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 结果视图：管理端查看某条任务执行结果的输出形状，等于 {@code task_result} 表的三列。
 *
 * <p>{@code result} 原样回显——平台不解释、不裁剪、不按执行器分强类型视图。库里存的是 JSON
 * 文本，这里解析成 JSON 树输出，因此读回来是语义等价的对象而不是一串转义字符串。
 *
 * <p>不含 {@code status}（看任务管理视图的 {@code task.status}），不含 {@code worker_id}
 * （看任务管理视图的归属）。不并进任务管理视图：详情不应给每条任务都背上一份结果体。
 */
@Data
@Builder
public class TaskResultView {

    private static final ObjectMapper JSON = new ObjectMapper();

    private String taskId;

    /** 结果体原文，以 JSON 树输出。 */
    private JsonNode result;

    private LocalDateTime completedAt;

    public static TaskResultView from(TaskResult entity) {
        return TaskResultView.builder()
                .taskId(entity.getTaskId())
                .result(parse(entity.getResult()))
                .completedAt(entity.getCompletedAt())
                .build();
    }

    private static JsonNode parse(String result) {
        if (result == null) {
            // 结果列非空，正常路径不会到这里；真拿到 null 就原样输出 null 而不是抛进 500
            return null;
        }
        try {
            return JSON.readTree(result);
        } catch (Exception ex) {
            throw new IllegalStateException("结果列的 JSON 无法解析", ex);
        }
    }
}
