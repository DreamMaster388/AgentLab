package com.agentlab.service;

import com.agentlab.common.BadRequestException;
import com.agentlab.common.NotFoundException;
import com.agentlab.dto.CreateExperimentRequest;
import com.agentlab.dto.ExperimentView;
import com.agentlab.dto.PageResult;
import com.agentlab.entity.AgentConfig;
import com.agentlab.entity.Dataset;
import com.agentlab.entity.DatasetInstance;
import com.agentlab.entity.Experiment;
import com.agentlab.entity.Task;
import com.agentlab.mapper.AgentConfigMapper;
import com.agentlab.mapper.DatasetInstanceMapper;
import com.agentlab.mapper.DatasetMapper;
import com.agentlab.mapper.ExperimentMapper;
import com.agentlab.mapper.TaskMapper;
import com.agentlab.validation.SwebenchPayloadValidator;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 实验的创建与查询。
 *
 * <p>实验没有草稿态、没有单独的发布动作：{@link #create} 在同一个事务里建实验行并展开
 * 全部生成任务，状态直接落 {@code running}。展开规则：取该数据集 {@code instance_id}
 * 升序的前 N 条实例，每条展 R 条 {@code swebench_generate} 任务，轮次 1..R。
 *
 * <p>判分任务不在创建时预建，仍由生成任务提交 {@code ok} 时自动入队（并继承同一对
 * {@code experiment_id} / {@code repetition}）。
 */
@Service
@RequiredArgsConstructor
public class ExperimentService {

    /** 每页条数上限；请求超过即夹紧到该值，与任务列表一致。 */
    public static final int MAX_PAGE_SIZE = 100;

    /** 每页条数缺省值。 */
    public static final int DEFAULT_PAGE_SIZE = 20;

    private final ExperimentMapper experimentMapper;

    private final TaskMapper taskMapper;

    private final AgentConfigMapper agentConfigMapper;

    private final DatasetMapper datasetMapper;

    private final DatasetInstanceMapper datasetInstanceMapper;

    private final SwebenchPayloadValidator payloadValidator;

    /**
     * 创建实验并在同一事务里展开 N×R 条生成任务，返回实验视图。
     *
     * <p>校验顺序：字段必填与范围（400）→ 配置存在（404）→ 数据集存在（404）→ 该数据集
     * 实际实例行数 ≥ N（400，基准是实际行数而非 {@code dataset.instance_count}）。
     * 任一条失败整个事务回滚，实验与任务都不落行。
     */
    @Transactional
    public ExperimentView create(CreateExperimentRequest request) {
        requireText(request.getName(), "name");
        requireText(request.getAgentConfigId(), "agent_config_id");
        requireText(request.getDatasetId(), "dataset_id");
        requirePositive(request.getInstanceCount(), "instance_count");
        requirePositive(request.getRepetitions(), "repetitions");

        AgentConfig config = agentConfigMapper.selectById(request.getAgentConfigId());
        if (config == null) {
            throw new NotFoundException("agent 配置不存在");
        }
        Dataset dataset = datasetMapper.selectById(request.getDatasetId());
        if (dataset == null) {
            throw new NotFoundException("数据集不存在");
        }

        int instanceCount = request.getInstanceCount();
        int repetitions = request.getRepetitions();

        // 前 N 条 = 按实例编号升序取前 N 条；不随机、不取全集
        List<DatasetInstance> instances = datasetInstanceMapper.selectPage(
                        new Page<>(1, instanceCount, false),
                        new LambdaQueryWrapper<DatasetInstance>()
                                .eq(DatasetInstance::getDatasetId, request.getDatasetId())
                                .orderByAsc(DatasetInstance::getInstanceId))
                .getRecords();
        if (instances.size() < instanceCount) {
            throw new BadRequestException("instance_count 超过数据集可用实例数量");
        }

        // 先校验全部实例的载荷，再开始写：校验失败时连实验行都不必插
        List<Map<String, Object>> payloads = new ArrayList<>(instances.size());
        for (DatasetInstance instance : instances) {
            Map<String, Object> payload = instance.getData() == null
                    ? null : new LinkedHashMap<>(instance.getData());
            payloadValidator.validate(payload);
            payloads.add(payload);
        }

        Experiment experiment = new Experiment();
        experiment.setExperimentId(UUID.randomUUID().toString());
        experiment.setName(request.getName());
        experiment.setDescription(request.getDescription());
        experiment.setAgentConfigId(request.getAgentConfigId());
        experiment.setDatasetId(request.getDatasetId());
        experiment.setInstanceCount(instanceCount);
        experiment.setRepetitions(repetitions);
        experiment.setStatus(Experiment.STATUS_RUNNING);
        experimentMapper.insert(experiment);

        for (int index = 0; index < instances.size(); index++) {
            DatasetInstance instance = instances.get(index);
            Map<String, Object> payload = payloads.get(index);
            for (int repetition = 1; repetition <= repetitions; repetition++) {
                Task task = new Task();
                task.setTaskId(UUID.randomUUID().toString());
                task.setAgentConfigId(request.getAgentConfigId());
                task.setDatasetId(request.getDatasetId());
                task.setInstanceId(instance.getInstanceId());
                task.setExperimentId(experiment.getExperimentId());
                task.setRepetition(repetition);
                task.setExecutor(TaskService.EXECUTOR_SWEBENCH_GENERATE);
                task.setPayload(payload);
                task.setStatus(TaskService.STATUS_PENDING);
                task.setAttempt(0);
                taskMapper.insert(task);
            }
        }

        // 时间戳由数据库默认值生成，回读一次才能拿到真实值
        return ExperimentView.from(experimentMapper.selectById(experiment.getExperimentId()));
    }

    /**
     * 分页查询实验列表，按创建时间倒序。越界的 {@code page} / {@code size} 夹到合法值
     * 而不报错，口径与任务列表一致。
     */
    public PageResult<ExperimentView> findPage(int page, int size) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        Page<Experiment> result = experimentMapper.selectPage(
                new Page<>(safePage, safeSize),
                new LambdaQueryWrapper<Experiment>().orderByDesc(Experiment::getCreatedAt));

        return new PageResult<>(safePage, safeSize, result.getTotal(),
                result.getRecords().stream().map(ExperimentView::from).toList());
    }

    /**
     * 统计引用了某配置的实验数，供删除保护判断。
     */
    public long countByAgentConfigId(String agentConfigId) {
        return experimentMapper.selectCount(new LambdaQueryWrapper<Experiment>()
                .eq(Experiment::getAgentConfigId, agentConfigId));
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BadRequestException(field + " 必填");
        }
    }

    private static void requirePositive(Integer value, String field) {
        if (value == null) {
            throw new BadRequestException(field + " 必填");
        }
        if (value < 1) {
            throw new BadRequestException(field + " 必须大于等于 1");
        }
    }
}
