package com.agentlab.service;

import com.agentlab.dto.AdminTaskSummary;
import com.agentlab.dto.AdminTaskView;
import com.agentlab.dto.PageResult;
import com.agentlab.entity.Task;
import com.agentlab.mapper.TaskMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 任务的查询。
 *
 * <p>任务只能由业务模块经通用提交通道创建（如实验创建展开任务），本类不提供 SWE 专用的创建入口。
 */
@Service
@RequiredArgsConstructor
public class TaskService {

    /** 每页条数上限；请求超过即夹紧到该值。 */
    public static final int MAX_PAGE_SIZE = 100;

    /** 每页条数缺省值。 */
    public static final int DEFAULT_PAGE_SIZE = 20;

    private final TaskMapper taskMapper;

    /**
     * 查询任务管理视图；不存在时返回 {@code null}，由控制器翻译成 404。
     */
    public AdminTaskView findById(String taskId) {
        Task entity = taskMapper.selectById(taskId);
        return entity == null ? null : AdminTaskView.from(entity);
    }

    /**
     * 分页查询任务列表项，按创建时间倒序，不按执行器、来源或实验过滤。
     *
     * <p>越界的 {@code page} / {@code size} 被夹到合法值而不报错；
     * 列表项只取元数据，不带 {@code payload}。
     */
    public PageResult<AdminTaskSummary> findPage(int page, int size) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        Page<Task> result = taskMapper.selectPage(new Page<>(safePage, safeSize),
                new LambdaQueryWrapper<Task>().orderByDesc(Task::getCreatedAt));

        return new PageResult<>(safePage, safeSize, result.getTotal(),
                result.getRecords().stream().map(AdminTaskSummary::from).toList());
    }

    /**
     * 统计引用了某配置的任务数，供删除保护判断。
     */
    public long countByAgentConfigId(String agentConfigId) {
        return taskMapper.selectCount(new LambdaQueryWrapper<Task>()
                .eq(Task::getAgentConfigId, agentConfigId));
    }
}
