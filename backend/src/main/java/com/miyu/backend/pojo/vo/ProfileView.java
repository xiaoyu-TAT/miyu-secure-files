package com.miyu.backend.pojo.vo;

import java.util.List;
import java.util.UUID;

/** 当前账号的工作台视图。权限和菜单从已提交的角色配置获取，不包含登录凭证。 */
public record ProfileView(
        UUID id,                  // 当前登录账号的 ID
        String name,              // 工作台展示的账号名称
        String memberCode,         // 供同事核对的本人唯一成员号
        String email,             // 账号邮箱
        UUID departmentId,        // 所属部门编号
        String departmentName,    // 所属部门名称
        List<String> roleCodes,   // 账号拥有的角色代码，供程序识别角色
        List<String> roleNames,   // 角色的展示名称，随角色配置变化
        List<String> permissions, // 各角色赋予的功能权限代码，用于判断可执行的操作
        List<String> menus,       // 可见的工作台菜单代码，用于生成导航
        String theme              // 界面主题偏好，当前返回 SYSTEM（跟随系统）
) {}
