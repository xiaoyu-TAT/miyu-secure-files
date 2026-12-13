package com.miyu.backend.pojo.vo;

import java.util.List;
import java.util.UUID;

/** 当前账号的工作台视图。权限和菜单从已提交的角色配置获取，不包含登录凭证。 */
public record ProfileView(UUID id, String name, String email, UUID departmentId, String departmentName,
                          List<String> roleCodes, List<String> roleNames, List<String> permissions, List<String> menus, String theme) {}
