package com.agentlab.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/**
 * 按实验触发判分的响应：返回本次实际新建的判分任务编号，没有新建时列表为空。
 */
@Data
@AllArgsConstructor
public class ExperimentJudgeView {

    private final String experimentId;

    private final List<String> judgeTaskIds;
}
