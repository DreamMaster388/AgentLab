package com.agentlab;

import com.agentlab.validation.ResultValidator;
import com.agentlab.validation.ResultValidatorRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 06 结果校验器的装配规则：同一个执行器被两个实现声明时应用上下文启动失败。
 *
 * <p>只看装配结论（上下文是否起得来），不测容器收集本身。
 */
class ResultValidatorRegistryStartupIntegrationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(ResultValidatorRegistry.class);

    @Test
    @DisplayName("两个实现声明同一个执行器：上下文启动失败")
    void duplicateExecutorDeclarationFailsStartup() {
        runner
                .withBean("firstValidator", ResultValidator.class, () -> validator("swebench_generate"))
                .withBean("secondValidator", ResultValidator.class, () -> validator("swebench_generate"))
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    @DisplayName("执行器各不重复：上下文正常启动")
    void distinctExecutorsStartNormally() {
        runner
                .withBean("firstValidator", ResultValidator.class, () -> validator("swebench_generate"))
                .withBean("secondValidator", ResultValidator.class, () -> validator("swebench_judge"))
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("某个执行器没有校验器：入站校验按平台缺陷抛 IllegalStateException")
    void missingValidatorIsPlatformDefect() {
        ResultValidatorRegistry registry = new ResultValidatorRegistry(
                java.util.List.of(validator("swebench_generate")));
        com.agentlab.entity.Task task = new com.agentlab.entity.Task();
        task.setExecutor("swebench_unimplemented");

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        registry.validate(task, "ok", com.fasterxml.jackson.databind.node.JsonNodeFactory
                                .instance.objectNode()))
                .isInstanceOf(IllegalStateException.class);
    }

    private static ResultValidator validator(String executor) {
        return new ResultValidator() {
            @Override
            public String executor() {
                return executor;
            }

            @Override
            public void validate(com.agentlab.entity.Task task, String status, JsonNode result) {
                // 装配规则与校验内容无关
            }
        };
    }
}
