package com.agentlab.service;

import com.agentlab.common.ConflictException;
import com.agentlab.dto.AdminAgentConfigSummary;
import com.agentlab.dto.AdminAgentConfigView;
import com.agentlab.dto.CreateAgentConfigRequest;
import com.agentlab.dto.PageResult;
import com.agentlab.entity.AgentConfig;
import com.agentlab.mapper.AgentConfigMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

/**
 * agent 配置的读写。
 *
 * <p>{@code config} 的 JSON 序列化在这一层完成：入库存 Map，出库仍为 Map，
 * 不做字段级校验也不裁剪键。后续任务下发需要读取配置时复用本类。
 */
@Service
@RequiredArgsConstructor
public class AgentConfigService {

    private final AgentConfigMapper agentConfigMapper;

    private final TaskService taskService;

    private final ExperimentService experimentService;

    @Transactional
    public AdminAgentConfigView create(CreateAgentConfigRequest request) {
        AgentConfig entity = new AgentConfig();
        // 带连字符的 UUID，与 CHAR(36) 列和契约示例一致
        entity.setAgentConfigId(UUID.randomUUID().toString());
        entity.setName(request.getName());
        entity.setDescription(request.getDescription());
        entity.setConfig(request.getConfig());

        agentConfigMapper.insert(entity);

        // 时间戳由数据库默认值生成，回读一次才能拿到真实值
        return AdminAgentConfigView.from(agentConfigMapper.selectById(entity.getAgentConfigId()));
    }

    /**
     * 查询管理视图；不存在时返回 {@code null}，由控制器翻译成 404。
     */
    public AdminAgentConfigView findById(String agentConfigId) {
        AgentConfig entity = agentConfigMapper.selectById(agentConfigId);
        return entity == null ? null : AdminAgentConfigView.from(entity);
    }

    /**
     * 查询 worker 需要的配置内容；不存在时返回 {@code null}。
     *
     * <p>只取编号与配置内容，管理元数据不出这一层。
     */
    public Map<String, Object> findConfigForWorker(String agentConfigId) {
        AgentConfig entity = agentConfigMapper.selectById(agentConfigId);
        return entity == null ? null : entity.getConfig();
    }

    /**
     * 分页查询管理视图的元数据。越界的 {@code page} / {@code size} 被夹到合法值而不报错。
     */
    public PageResult<AdminAgentConfigSummary> findPage(int page, int size, String keyword) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        LambdaQueryWrapper<AgentConfig> wrapper = new LambdaQueryWrapper<AgentConfig>()
                .orderByDesc(AgentConfig::getCreatedAt)
                .orderByDesc(AgentConfig::getAgentConfigId);

        if (keyword != null && !keyword.isBlank()) {
            String like = keyword.trim();
            wrapper.and(w -> w
                    .like(AgentConfig::getName, like)
                    .or().like(AgentConfig::getDescription, like)
                    .or().like(AgentConfig::getAgentConfigId, like));
        }

        Page<AgentConfig> result = agentConfigMapper.selectPage(new Page<>(safePage, safeSize), wrapper);

        return new PageResult<>(safePage, safeSize, result.getTotal(),
                result.getRecords().stream().map(AdminAgentConfigSummary::from).toList());
    }

    /** 每页条数上限；请求超过即夹紧到该值。 */
    public static final int MAX_PAGE_SIZE = 100;

    /** 每页条数缺省值。 */
    public static final int DEFAULT_PAGE_SIZE = 20;

    /**
     * 物理删除；行不存在时返回 {@code false}，由控制器翻译成 404。
     *
     * <p>返回受影响行数而不是「先查再删」，避免两步之间的竞态。
     *
     * <p>删除前先统计引用该配置的任务数与实验数：存在引用即抛 {@link ConflictException}
     * （409，文案带合并后的数量）。并发撞车时（统计时还没有引用、删除瞬间新实验或新任务
     * 插入）由 {@code ON DELETE RESTRICT} 外键拒绝删除，这里捕获该异常并同样翻译成 409。
     * 因此本方法刻意<b>不</b>包在单个事务里：两次调用各走自己的事务，
     * 让外键在数据库侧兜底，而不是在应用侧假装原子。
     */
    public boolean delete(String agentConfigId) {
        long referencing = countReferences(agentConfigId);
        if (referencing > 0) {
            throw referencedByTasks(referencing);
        }

        try {
            return agentConfigMapper.deleteById(agentConfigId) > 0;
        } catch (DataIntegrityViolationException ex) {
            // 撞车：统计之后、删除之前有新引用插进来，外键兜底拒绝
            throw referencedByTasks(countReferences(agentConfigId));
        }
    }

    /** 引用数 = 任务引用 + 实验引用；两类一起算，文案沿用「被 N 个任务引用」。 */
    private long countReferences(String agentConfigId) {
        return taskService.countByAgentConfigId(agentConfigId)
                + experimentService.countByAgentConfigId(agentConfigId);
    }

    private static ConflictException referencedByTasks(long count) {
        return new ConflictException("agent 配置已被 " + count + " 个任务引用，禁止删除");
    }
}
