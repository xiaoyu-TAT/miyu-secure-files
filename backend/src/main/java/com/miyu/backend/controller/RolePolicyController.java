package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.service.RolePolicyService;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 平台管理员读取角色目录、按版本保存指定角色。操作者来自会话，客户端只能选择配置内容。 */
@RestController
@Profile("mysql & https")
@RequestMapping("/api/v1/role-policies")
class RolePolicyController {
    private final RolePolicyService policies;
    RolePolicyController(RolePolicyService policies) { this.policies = policies; }

    @GetMapping
    RolePolicyService.Catalog list(HttpServletRequest request) {
        return policies.catalog(LocalWebConfiguration.identity(request).account());
    }

    @PutMapping("/{code}")
    RolePolicyService.Role save(@PathVariable String code, @RequestBody RolePolicyService.Update input, HttpServletRequest request) {
        return policies.save(LocalWebConfiguration.call(request), code, input);
    }
}
