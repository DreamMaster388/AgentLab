package com.agentlab.controller;

import com.agentlab.common.ApiResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class HealthController {

    private final JdbcTemplate jdbcTemplate;

    public HealthController(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @GetMapping("/ping")
    public ApiResponse<String> ping() {
        return ApiResponse.ok("pong");
    }

    @GetMapping("/db-check")
    public ApiResponse<Map<String, Object>> dbCheck() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("database", jdbcTemplate.queryForObject("select database()", String.class));
        info.put("version", jdbcTemplate.queryForObject("select version()", String.class));
        info.put("userCount", jdbcTemplate.queryForObject("select count(*) from demo_user", Long.class));
        return ApiResponse.ok(info);
    }
}
