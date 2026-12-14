package com.agentlab.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/**
 * 分页结果。{@code page} / {@code size} 是夹紧后的实际值，不一定是请求里的原值。
 */
@Data
@AllArgsConstructor
public class PageResult<T> {

    private int page;

    private int size;

    private long total;

    private List<T> items;
}
