package com.agentlab.service;

import com.agentlab.common.BadRequestException;
import com.agentlab.common.NotFoundException;
import com.agentlab.dto.AdminTaskSummary;
import com.agentlab.dto.AdminTaskView;
import com.agentlab.dto.CreateTaskRequest;
import com.agentlab.dto.PageResult;
import com.agentlab.entity.AgentConfig;
import com.agentlab.entity.DatasetInstance;
import com.agentlab.entity.Task;
import com.agentlab.mapper.AgentConfigMapper;
import com.agentlab.mapper.DatasetInstanceMapper;
import com.agentlab.mapper.TaskMapper;
import com.agentlab.validation.SwebenchPayloadValidator;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 任务的创建与查询。
 *
 * <p>本轮只产生 {@code pending} 任务：执行器固定为 {@code swebench_generate}，
 * 状态由服务端赋值，租约与 worker 归属留给 claim/complete 轮。
 */
@Service
@RequiredArgsConstructor
public class TaskService {

    /** 本轮唯一可创建的执行器；{@code swebench_judge} 已在表与原子里预留。 */
    public static final String EXECUTOR_SWEBENCH_GENERATE = "swebench_generate";

    /** 新建任务的初始状态，即可领取队列的标记（领取另含 {@code expired}）。 */
    public static final String STATUS_PENDING = "pending";

    /** 每页条数上限；请求超过即夹紧到该值。 */
    public static final int MAX_PAGE_SIZE = 100;

    /** 每页条数缺省值。 */
    public static final int DEFAULT_PAGE_SIZE = 20;

    private final TaskMapper taskMapper;

    private final AgentConfigMapper agentConfigMapper;

    private final DatasetInstanceMapper datasetInstanceMapper;

    private final SwebenchPayloadValidator payloadValidator;

    /**
     * 按数据集实例解析出载荷、校验配置与载荷后落库，返回完整任务视图。
     *
     * <p>载荷取自 {@code dataset_instance.data}（16 字段、剔除金标补丁的原始样本），
     * 不接收调用方手写的载荷。引用的数据集实例或配置不存在时抛 {@link NotFoundException}，
     * 此时不落行。
     */
    @Transactional
    public AdminTaskView create(CreateTaskRequest request) {
        requireText(request.getAgentConfigId(), "agent_config_id");
        requireText(request.getDatasetId(), "dataset_id");
        requireText(request.getInstanceId(), "instance_id");

        DatasetInstance instance = findInstance(request.getDatasetId(), request.getInstanceId());
        if (instance == null) {
            throw new NotFoundException("数据集实例不存在");
        }
        // 从实例 data 原样拷贝一份当载荷：不裁剪键、不归一化，形状由载荷校验器把关
        Map<String, Object> payload = instance.getData() == null
                ? null : new LinkedHashMap<>(instance.getData());
        payloadValidator.validate(payload);

        AgentConfig config = agentConfigMapper.selectById(request.getAgentConfigId());
        if (config == null) {
            throw new NotFoundException("agent 配置不存在");
        }

        Task entity = new Task();
        entity.setTaskId(UUID.randomUUID().toString());
        entity.setAgentConfigId(request.getAgentConfigId());
        entity.setDatasetId(request.getDatasetId());
        entity.setInstanceId(request.getInstanceId());
        entity.setExecutor(EXECUTOR_SWEBENCH_GENERATE);
        entity.setPayload(payload);
        entity.setStatus(STATUS_PENDING);
        entity.setAttempt(0);

        try {
            taskMapper.insert(entity);
        } catch (DataIntegrityViolationException ex) {
            // 并发：校验配置存在后、插入前配置被删，外键拒绝插入；此时配置已不存在
            if (isAgentConfigForeignKeyViolation(ex)) {
                throw new NotFoundException("agent 配置不存在");
            }
            throw ex;
        }

        // 时间戳由数据库默认值生成，回读一次才能拿到真实值
        return AdminTaskView.from(taskMapper.selectById(entity.getTaskId()));
    }

    /**
     * 识别「引用的配置被并发删除」导致的插入失败：MySQL 外键错误码 1452，
     * 约束名与 V2 迁移里的 {@code fk_task_agent_config} 对应。
     */
    private static boolean isAgentConfigForeignKeyViolation(DataIntegrityViolationException ex) {
        Throwable cause = ex.getMostSpecificCause();
        if (!(cause instanceof SQLException sqlException) || sqlException.getErrorCode() != 1452) {
            return false;
        }
        String message = sqlException.getMessage();
        return message != null && message.contains("fk_task_agent_config");
    }

    /**
     * 按 (dataset_id, instance_id) 取数据集实例；生成任务创建与判分入队都用这个入口回读同一实例。
     */
    private DatasetInstance findInstance(String datasetId, String instanceId) {
        return datasetInstanceMapper.selectOne(new LambdaQueryWrapper<DatasetInstance>()
                .eq(DatasetInstance::getDatasetId, datasetId)
                .eq(DatasetInstance::getInstanceId, instanceId));
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BadRequestException(field + " 必填");
        }
    }

    /**
     * 查询任务管理视图；不存在时返回 {@code null}，由控制器翻译成 404。
     */
    public AdminTaskView findById(String taskId) {
        Task entity = taskMapper.selectById(taskId);
        return entity == null ? null : AdminTaskView.from(entity);
    }

    /**
     * 分页查询任务元数据，按创建时间倒序。越界的 {@code page} / {@code size} 被夹到合法值而不报错。
     */
    public PageResult<AdminTaskSummary> findPage(int page, int size) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        // 同一毫秒内创建的任务靠任务编号兜底定序，避免分页结果在两次请求间抖动
        LambdaQueryWrapper<Task> wrapper = new LambdaQueryWrapper<Task>()
                .orderByDesc(Task::getCreatedAt)
                .orderByDesc(Task::getTaskId);

        Page<Task> result = taskMapper.selectPage(new Page<>(safePage, safeSize), wrapper);

        return new PageResult<>(safePage, safeSize, result.getTotal(),
                result.getRecords().stream().map(AdminTaskSummary::from).toList());
    }

    /**
     * 统计引用了某配置的任务数，供删除保护判断。
     */
    public long countByAgentConfigId(String agentConfigId) {
        return taskMapper.selectCount(new LambdaQueryWrapper<Task>()
                .eq(Task::getAgentConfigId, agentConfigId));
    }
}
