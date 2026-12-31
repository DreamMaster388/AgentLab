package com.agentlab.controller.admin;

import com.agentlab.common.ApiResult;
import com.agentlab.dto.CreateExperimentRequest;
import com.agentlab.dto.ExperimentJudgeView;
import com.agentlab.dto.ExperimentView;
import com.agentlab.dto.PageResult;
import com.agentlab.service.ExperimentService;
import com.agentlab.service.SwebenchJudgeService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 面向管理端的实验接口。响应一律包 {@link ApiResult}。
 *
 * <p>提供实验创建、分页列表与按实验触发判分；不做实验详情、删除、取消或重跑。
 */
@RestController
@RequestMapping("/api/admin/experiments")
@RequiredArgsConstructor
public class AdminExperimentController {

    private final ExperimentService experimentService;

    private final SwebenchJudgeService swebenchJudgeService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResult<ExperimentView> create(@Valid @RequestBody CreateExperimentRequest request) {
        return ApiResult.ok(experimentService.create(request));
    }

    @GetMapping
    public ApiResult<PageResult<ExperimentView>> list(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResult.ok(experimentService.findPage(page, size));
    }

    @PostMapping("/{experimentId}/judge")
    public ApiResult<ExperimentJudgeView> judge(@PathVariable String experimentId) {
        return ApiResult.ok(swebenchJudgeService.judgeExperiment(experimentId));
    }
}
