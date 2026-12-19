package com.miyu.backend.repository;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 各业务域共用的功能授权查询。每次从已启用账号及当前角色取并集，令牌中不缓存角色策略。 */
public final class RolePermissions {
    private RolePermissions() {}

    private static final String GRANTS = """
            FROM accounts a JOIN account_roles ar ON ar.account_id = a.id
            JOIN role_permissions rp ON rp.role_id = ar.role_id
            WHERE a.id = ? AND a.status = 'ACTIVE'
            """;

    /** 按账号合并各角色授予的功能代码，同一权限只返回一次。账号停用或没有授权时返回空列表。 */
    public static List<String> permissions(JdbcClient db, UUID account) {
        return db.sql("SELECT DISTINCT rp.permission_code " + GRANTS + " ORDER BY rp.permission_code")
                .param(account.toString()).query(String.class).list();
    }

    /** 侧栏和提醒取同一组已配置菜单。调用方还要单独核对功能权限。 */
    public static List<String> menus(JdbcClient db, UUID account) {
        return db.sql("""
                SELECT DISTINCT rm.menu_code FROM account_roles ar JOIN role_menus rm ON rm.role_id = ar.role_id
                WHERE ar.account_id = ? ORDER BY rm.menu_code
                """).param(account.toString()).query(String.class).list();
    }

    /** 本方法只回答能否使用一项功能，调用方仍负责对象、成员、会话及期限检查。 */
    public static boolean has(JdbcClient db, UUID account, String permission) {
        return db.sql("SELECT EXISTS(SELECT 1 " + GRANTS + " AND rp.permission_code = ?)")
                .params(account.toString(), permission).query(Boolean.class).single();
    }
}
