package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 管理角色的菜单和功能权限。角色标识来自路径，管理员身份由认证会话提供。 */
public interface RolePolicyService {

    /** 角色表单中的一项功能权限，由后端按代码校验。 */
    record Permission(
            String code, // 权限代码，决定服务端可执行的操作
            String name  // 管理页显示的功能名称
    ) {}

    /** 工作台导航选项。多个菜单可以依赖同一项功能权限。 */
    record Menu(
            String code,       // 菜单代码，用于识别导航入口
            String name,       // 管理页展示的菜单名称
            String permission  // 勾选该入口前必须已选中的功能权限代码
    ) {}

    /** 一次保存提交全部选项。空列表表示清空该组配置，遗漏字段会导致校验失败。 */
    record Update(
            List<String> permissions, // 希望角色保留的全部功能权限代码
            List<String> menus,       // 希望在工作台显示的菜单代码
            Long version,             // 打开表单时读到的版本号，防止覆盖其他人的修改
            String impactKey          // 只在确认时提交，预览时为空
    ) {}

    /** 只向管理者提供去重人数和影响汇总。云端待审申请、已生效许可与站内分享分别计数，不披露成员或文件清单。 */
    record Impact(int accounts, int changedAccounts, int menuChanges, Map<String,Integer> gained,
                  Map<String,Integer> lost, int endingShares, int endingShareReviews,
                  int endingAiRequests, int endingAiApprovals, String impactKey) {}

    /** 一个角色当前生效的配置，用于表单回显和保存后刷新。 */
    record Role(
            String code,              // 角色代码，保存时用作路径参数
            String name,              // 角色显示名称
            List<String> permissions, // 角色已获授的功能权限代码
            List<String> menus,       // 角色已配置的工作台入口代码
            long version,             // 当前配置版本，选项集合发生变化时递增
            boolean editable          // 是否允许编辑，平台管理角色固定为只读
    ) {}

    /** 管理员打开角色配置页时读取的整份目录。 */
    record Catalog(
            List<Role> roles,             // 各角色及其当前选中项
            List<Permission> permissions, // 全部功能选项，包括受保护的管理权限
            List<Menu> menus              // 所有菜单选项和对应的前置权限
    ) {}

    /** 获取完整配置和各选项的依赖关系，只允许具有管理权限的账号读取。 */
    Catalog catalog(UUID actor);

    /** 在同一只读快照中预估变更的净影响，不修改角色、权限或分享。 */
    Impact preview(UUID actor, String code, Update update);

    /** 按配置版本更新，拒绝越权选择、过期表单及对平台角色的修改。 */
    Role save(RequestContext call, String code, Update update);
}
