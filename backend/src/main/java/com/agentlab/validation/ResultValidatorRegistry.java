package com.agentlab.validation;

import com.agentlab.entity.Task;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 结果校验器的注册表：按 {@code task.executor} 挑选实现。
 *
 * <p>构造期装配整个注册表：同一个 {@code executor} 被两个实现声明则启动即失败（安静地取其一
 * 会让另一份校验规则形同不存在）；某个 {@code executor} 没有实现不是启动期问题，而是入站提交时
 * 按平台缺陷返回 500。
 */
@Slf4j
@Component
public class ResultValidatorRegistry {

    private final Map<String, ResultValidator> validatorsByExecutor;

    public ResultValidatorRegistry(List<ResultValidator> validators) {
        Map<String, ResultValidator> byExecutor = new LinkedHashMap<>();
        for (ResultValidator validator : validators) {
            String executor = validator.executor();
            ResultValidator previous = byExecutor.put(executor, validator);
            if (previous != null) {
                throw new IllegalStateException("结果校验器重复声明执行器 " + executor + ": "
                        + previous.getClass().getName() + " 与 " + validator.getClass().getName());
            }
        }
        this.validatorsByExecutor = Map.copyOf(byExecutor);
        log.info("已装配 {} 个结果校验器: {}", validatorsByExecutor.size(), validatorsByExecutor.keySet());
    }

    /**
     * 按执行器校验结果体。没有对应实现时抛 {@link IllegalStateException}——那是平台缺陷
     * （某个执行器被允许创建却没有配校验器），由全局异常处理落成 500，不翻译成 503。
     */
    public void validate(Task task, String status, JsonNode result) {
        ResultValidator validator = validatorsByExecutor.get(task.getExecutor());
        if (validator == null) {
            throw new IllegalStateException("执行器 " + task.getExecutor() + " 没有结果校验器");
        }
        validator.validate(task, status, result);
    }
}
