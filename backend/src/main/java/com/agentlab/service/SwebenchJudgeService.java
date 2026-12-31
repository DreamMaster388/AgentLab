package com.agentlab.service;

import com.agentlab.common.ConflictException;
import com.agentlab.common.NotFoundException;
import com.agentlab.dto.ExperimentJudgeView;
import com.agentlab.entity.DatasetInstance;
import com.agentlab.entity.Experiment;
import com.agentlab.entity.JudgeSource;
import com.agentlab.entity.TaskResult;
import com.agentlab.mapper.DatasetInstanceMapper;
import com.agentlab.mapper.ExperimentMapper;
import com.agentlab.mapper.SwebenchJudgeMapper;
import com.agentlab.mapper.TaskResultMapper;
import com.agentlab.validation.SwebenchGenerateResultValidator;
import com.agentlab.validation.SwebenchJudgeResultValidator;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SWE 判分业务的触发：管理端在实验完成后按实验提交判分，本服务负责挑选来源、
 * 组装判分输入，再经通用任务提交接口批量创建判分任务。
 */
@Service
@RequiredArgsConstructor
public class SwebenchJudgeService {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ExperimentMapper experimentMapper;

    private final SwebenchJudgeMapper swebenchJudgeMapper;

    private final TaskResultMapper taskResultMapper;

    private final DatasetInstanceMapper datasetInstanceMapper;

    private final TaskEnqueueService taskEnqueueService;

    /**
     * 为已完成实验里尚无判分任务的 succeeded 生成任务创建判分任务。
     *
     * <p>锁住实验行串行化同一实验的选择，并让并发后到请求看到前一个请求刚建的判分任务；
     * 整个选择在一个事务里，任一来源组装失败时不新建任何任务。
     */
    @Transactional
    public ExperimentJudgeView judgeExperiment(String experimentId) {
        Experiment experiment = experimentMapper.selectByIdForUpdate(experimentId);
        if (experiment == null) {
            throw new NotFoundException("实验不存在");
        }
        if (!Experiment.STATUS_COMPLETED.equals(experiment.getStatus())) {
            throw new ConflictException("实验未完成，不能触发判分");
        }

        List<JudgeSource> sources = swebenchJudgeMapper.selectJudgeSources(
                experimentId, SwebenchGenerateResultValidator.EXECUTOR);
        List<TaskEnqueue> enqueues = new ArrayList<>(sources.size());
        for (JudgeSource source : sources) {
            String modelPatch = modelPatchOf(source.getTaskId());
            Map<String, Object> payload = judgePayloadOf(source, modelPatch);
            enqueues.add(TaskEnqueue.builder()
                    .experimentId(source.getExperimentId())
                    .repetition(source.getRepetition())
                    .datasetId(source.getDatasetId())
                    .instanceId(source.getInstanceId())
                    .executor(SwebenchJudgeResultValidator.EXECUTOR)
                    .payload(payload)
                    .sourceTaskId(source.getTaskId())
                    .build());
        }
        List<String> judgeTaskIds = taskEnqueueService.enqueueAll(enqueues);
        return new ExperimentJudgeView(experimentId, judgeTaskIds);
    }

    private String modelPatchOf(String generateTaskId) {
        TaskResult result = taskResultMapper.selectByTaskId(generateTaskId);
        if (result == null || result.getResult() == null) {
            throw new IllegalStateException("生成任务 " + generateTaskId + " 缺少执行结果");
        }
        try {
            JsonNode resultNode = JSON.readTree(result.getResult());
            JsonNode modelPatch = resultNode.get("model_patch");
            if (modelPatch == null || !modelPatch.isTextual()) {
                throw new IllegalStateException(
                        "生成任务 " + generateTaskId + " 的结果缺少字符串 model_patch");
            }
            return modelPatch.textValue();
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("生成任务 " + generateTaskId + " 的结果不是合法 JSON", ex);
        }
    }

    private Map<String, Object> judgePayloadOf(JudgeSource source, String modelPatch) {
        DatasetInstance instance = datasetInstanceMapper.selectOne(
                new LambdaQueryWrapper<DatasetInstance>()
                        .eq(DatasetInstance::getDatasetId, source.getDatasetId())
                        .eq(DatasetInstance::getInstanceId, source.getInstanceId()));
        if (instance == null || instance.getData() == null) {
            throw new IllegalStateException(
                    "生成任务 " + source.getTaskId() + " 引用的数据集实例不存在: "
                            + source.getDatasetId() + ":" + source.getInstanceId());
        }
        Map<String, Object> payload = new LinkedHashMap<>(instance.getData());
        payload.put("model_patch", modelPatch);
        return payload;
    }
}
