package com.agentlab.controller.admin;

import com.agentlab.common.ApiResult;
import com.agentlab.common.NotFoundException;
import com.agentlab.dto.DatasetInstanceSummary;
import com.agentlab.dto.DatasetView;
import com.agentlab.dto.PageResult;
import com.agentlab.service.DatasetService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 面向管理端的数据集只读接口：列出全部数据集、分页查看某数据集的实例。
 *
 * <p>本轮不提供数据集的增删改；响应一律包 {@link ApiResult}。
 */
@RestController
@RequestMapping("/api/admin/datasets")
@RequiredArgsConstructor
public class AdminDatasetController {

    private final DatasetService datasetService;

    @GetMapping
    public ApiResult<List<DatasetView>> list() {
        return ApiResult.ok(datasetService.findAll());
    }

    /**
     * 某数据集的实例标识分页；数据集不存在时 404（先判存在，而不是查完返回空列表：
     * 「数据集不存在」与「数据集没有实例」是两件事）。
     */
    @GetMapping("/{datasetId}/instances")
    public ApiResult<PageResult<DatasetInstanceSummary>> instances(
            @PathVariable String datasetId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (!datasetService.exists(datasetId)) {
            throw new NotFoundException("数据集不存在");
        }
        return ApiResult.ok(datasetService.findInstancePage(datasetId, page, size));
    }
}
