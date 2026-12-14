package com.agentlab.common;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 管理端统一响应结构。
 *
 * <p>只用于面向人的管理端接口（{@code controller/admin} 包）；
 * 面向 worker 的接口（{@code controller/worker} 包）直接返回裸对象，
 * 错误体固定为只含 {@code detail} 的对象，两套形状互不混用。
 *
 * <p>{@code code} 为 0 表示成功，非 0 表示失败，与 HTTP 状态码并行使用。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ApiResult<T> {

    private int code;

    private String message;

    private T data;

    public static <T> ApiResult<T> ok(T data) {
        return new ApiResult<>(0, "ok", data);
    }

    public static <T> ApiResult<T> fail(int code, String message) {
        return new ApiResult<>(code, message, null);
    }
}
