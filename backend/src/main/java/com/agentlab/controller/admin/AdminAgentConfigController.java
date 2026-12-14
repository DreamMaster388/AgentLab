package com.agentlab.controller.admin;

import com.agentlab.common.ApiResult;
import com.agentlab.common.NotFoundException;
import com.agentlab.dto.AdminAgentConfigSummary;
import com.agentlab.dto.AdminAgentConfigView;
import com.agentlab.dto.CreateAgentConfigRequest;
import com.agentlab.dto.PageResult;
import com.agentlab.service.AgentConfigService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 面向管理端的 agent 配置接口。响应一律包 {@link ApiResult}。
 */
@RestController
@RequestMapping("/api/admin/agent-configs")
@RequiredArgsConstructor
public class AdminAgentConfigController {

    private final AgentConfigService agentConfigService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResult<AdminAgentConfigView> create(@Valid @RequestBody CreateAgentConfigRequest request) {
        return ApiResult.ok(agentConfigService.create(request));
    }

    @GetMapping
    public ApiResult<PageResult<AdminAgentConfigSummary>> list(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String keyword) {
        return ApiResult.ok(agentConfigService.findPage(page, size, keyword));
    }

    @GetMapping("/{agentConfigId}")
    public ApiResult<AdminAgentConfigView> detail(@PathVariable String agentConfigId) {
        AdminAgentConfigView view = agentConfigService.findById(agentConfigId);
        if (view == null) {
            throw new NotFoundException("agent 配置不存在");
        }
        return ApiResult.ok(view);
    }

    @DeleteMapping("/{agentConfigId}")
    public ApiResult<Void> delete(@PathVariable String agentConfigId) {
        if (!agentConfigService.delete(agentConfigId)) {
            throw new NotFoundException("agent 配置不存在");
        }
        return ApiResult.ok(null);
    }
}
