package com.agentlab.controller.worker;

import com.agentlab.common.NotFoundException;
import com.agentlab.service.AgentConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 面向 worker 的 agent 配置接口。
 *
 * <p>响应是裸对象，不带管理端包装；失败体由全局异常处理按包分流成只含
 * {@code detail} 的对象。字段集只有编号与配置内容，管理元数据不出现。
 */
@RestController
@RequestMapping("/api/agent-configs")
@RequiredArgsConstructor
public class WorkerAgentConfigController {

    private final AgentConfigService agentConfigService;

    @GetMapping("/{agentConfigId}")
    public Map<String, Object> detail(@PathVariable String agentConfigId) {
        Map<String, Object> config = agentConfigService.findConfigForWorker(agentConfigId);
        if (config == null) {
            throw new NotFoundException("agent 配置不存在");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agent_config_id", agentConfigId);
        body.put("config", config);
        return body;
    }
}
