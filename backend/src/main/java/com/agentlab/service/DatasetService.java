package com.agentlab.service;

import com.agentlab.dto.DatasetInstanceSummary;
import com.agentlab.dto.DatasetView;
import com.agentlab.dto.PageResult;
import com.agentlab.entity.Dataset;
import com.agentlab.entity.DatasetInstance;
import com.agentlab.mapper.DatasetInstanceMapper;
import com.agentlab.mapper.DatasetMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 数据集与数据集实例的只读查询。
 *
 * <p>本轮不提供增删改；写入只由导入脚本通过 SQL 完成。数据集列表全量返回、按编号升序
 * （编号是可读 slug，人按它选用）；实例分页按实例编号升序，列表项只取三项标识、不读
 * {@code data}（避免每条实例背一份完整样本）。
 */
@Service
@RequiredArgsConstructor
public class DatasetService {

    /** 每页条数上限；请求超过即夹紧到该值，与任务列表一致。 */
    public static final int MAX_PAGE_SIZE = 100;

    /** 每页条数缺省值。 */
    public static final int DEFAULT_PAGE_SIZE = 20;

    private final DatasetMapper datasetMapper;

    private final DatasetInstanceMapper datasetInstanceMapper;

    /**
     * 全部数据集，按编号升序。不做分页：数据集是人工维护的少量维度，列表一次给出便于选用。
     */
    public List<DatasetView> findAll() {
        return datasetMapper.selectList(new LambdaQueryWrapper<Dataset>()
                        .orderByAsc(Dataset::getId))
                .stream().map(DatasetView::from).toList();
    }

    /** 数据集是否存在，供实例分页接口在数据集不存在时回 404。 */
    public boolean exists(String datasetId) {
        return datasetMapper.selectById(datasetId) != null;
    }

    /**
     * 分页查询某数据集的实例标识，按实例编号升序。越界的 {@code page} / {@code size}
     * 被夹到合法值而不报错，口径与任务列表一致。
     */
    public PageResult<DatasetInstanceSummary> findInstancePage(String datasetId, int page, int size) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        LambdaQueryWrapper<DatasetInstance> wrapper = new LambdaQueryWrapper<DatasetInstance>()
                .select(DatasetInstance::getId, DatasetInstance::getDatasetId, DatasetInstance::getInstanceId)
                .eq(DatasetInstance::getDatasetId, datasetId)
                .orderByAsc(DatasetInstance::getInstanceId);

        Page<DatasetInstance> result = datasetInstanceMapper.selectPage(new Page<>(safePage, safeSize), wrapper);
        return new PageResult<>(safePage, safeSize, result.getTotal(),
                result.getRecords().stream().map(DatasetInstanceSummary::from).toList());
    }
}
