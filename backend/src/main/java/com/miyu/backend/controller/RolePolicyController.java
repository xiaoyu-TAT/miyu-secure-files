package com.miyu.backend.controller;

import com.miyu.backend.config.LocalWebConfiguration;
import com.miyu.backend.service.RolePolicyService;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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

    /** 以会话账号查询角色、权限和菜单的完整配置目录，服务端拒绝无管理权的请求。 */
    @GetMapping
    RolePolicyService.Catalog list(HttpServletRequest request) {
        return policies.catalog(LocalWebConfiguration.identity(request).account());
    }

    /** 预览使用请求体承载整份草稿，不向地址栏写入权限集合。 */
    @PostMapping("/{code}/preview")
    RolePolicyService.Impact preview(@PathVariable String code, @RequestBody RolePolicyService.Update input,
                                     HttpServletRequest request) {
        return policies.preview(LocalWebConfiguration.identity(request).account(), code, input);
    }

    /** 以路径中的角色代码为目标提交整份选项。版本冲突时返回 409，成功则返回生效配置。 */
    @PutMapping("/{code}")
    RolePolicyService.Role save(@PathVariable String code, @RequestBody RolePolicyService.Update input, HttpServletRequest request) {
        return policies.save(LocalWebConfiguration.call(request), code, input);
    }
}
