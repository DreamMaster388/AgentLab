package com.agentlab.controller;

import com.agentlab.common.ApiResponse;
import com.agentlab.entity.DemoUser;
import com.agentlab.mapper.DemoUserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/users")
@RequiredArgsConstructor
public class DemoUserController {

    private final DemoUserMapper demoUserMapper;

    @GetMapping
    public ApiResponse<List<DemoUser>> list() {
        return ApiResponse.ok(demoUserMapper.selectList(null));
    }

    @GetMapping("/{id}")
    public ApiResponse<DemoUser> get(@PathVariable Long id) {
        return ApiResponse.ok(demoUserMapper.selectById(id));
    }
}
