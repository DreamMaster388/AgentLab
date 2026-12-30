package com.agentlab.controller.admin;

import com.agentlab.common.ApiResult;
import com.agentlab.dto.CreateExperimentRequest;
import com.agentlab.dto.ExperimentView;
import com.agentlab.dto.PageResult;
import com.agentlab.service.ExperimentService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 面向管理端的实验接口。响应一律包 {@link ApiResult}。
 *
 * <p>本轮只有创建（创建即展开全部任务）与分页列表两条；不做实验详情、删除、取消或重跑。
 */
@RestController
@RequestMapping("/api/admin/experiments")
@RequiredArgsConstructor
public class AdminExperimentController {

    private final ExperimentService experimentService;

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
}
