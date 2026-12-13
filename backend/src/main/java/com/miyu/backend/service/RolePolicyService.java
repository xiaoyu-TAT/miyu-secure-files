package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;

import java.util.List;
import java.util.UUID;

/** 管理角色的菜单和功能权限。角色标识来自路径，管理员身份由认证会话提供。 */
public interface RolePolicyService {
    record Permission(String code, String name) {}
    record Menu(String code, String name, String permission) {}
    record Update(List<String> permissions, List<String> menus, Long version) {}
    record Role(String code, String name, List<String> permissions, List<String> menus, long version, boolean editable) {}
    record Catalog(List<Role> roles, List<Permission> permissions, List<Menu> menus) {}

    /** 获取完整配置和各选项的依赖关系，只允许具有管理权限的账号读取。 */
    Catalog catalog(UUID actor);

    /** 按配置版本更新，拒绝越权选择、过期表单及对平台角色的修改。 */
    Role save(RequestContext call, String code, Update update);
}
