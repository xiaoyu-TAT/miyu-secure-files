package com.miyu.backend.web;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import com.miyu.backend.files.FileWorkflow;
import com.miyu.backend.files.FileWorkflowException;
import com.miyu.backend.files.RolePermissions;
import com.miyu.backend.files.ShareWorkflow;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 管理工作台的配置入口。普通角色可减少或增加功能和菜单，平台管理权及其入口固定保留。 */
@Service
@Profile("mysql & https")
class RolePolicies {
    record Permission(String code, String name) {}
    record Menu(String code, String name, String permission) {}
    record Update(List<String> permissions, List<String> menus, Long version) {}
    record Role(String code, String name, List<String> permissions, List<String> menus, long version, boolean editable) {}
    record Catalog(List<Role> roles, List<Permission> permissions, List<Menu> menus) {}
    private record RoleRow(String code, String name, long version) {}

    static final String PLATFORM = "SUPER_ADMIN";
    private static final List<Permission> PERMISSIONS = List.of(
            new Permission("MANAGE_FILES", "文件与分享"), new Permission("UPLOAD_FILES", "上传文件"),
            new Permission("REQUEST_ACCESS", "提交访问申请"), new Permission("APPROVE_ACCESS", "审批访问申请"),
            new Permission("VIEW_AUDIT", "查阅审计"), new Permission("USE_KNOWLEDGE", "使用知识库"),
            new Permission("MANAGE_KNOWLEDGE", "管理校园资料库"), new Permission("MANAGE_ROLES", "管理角色配置"));
    private static final List<Menu> MENUS = List.of(
            new Menu("FILES", "文件工作台", "MANAGE_FILES"), new Menu("SHARES", "我的分享", "MANAGE_FILES"),
            new Menu("APPROVALS", "审批工作台", "APPROVE_ACCESS"), new Menu("AUDIT_OVERVIEW", "审计概览", "VIEW_AUDIT"),
            new Menu("AUDIT_EVENTS", "事件检索", "VIEW_AUDIT"), new Menu("AUDIT_DENIED", "拒绝事件", "VIEW_AUDIT"),
            new Menu("TEAM_KNOWLEDGE", "团队知识库", "USE_KNOWLEDGE"),
            new Menu("CAMPUS_KNOWLEDGE", "湖南工商大学知识库", "USE_KNOWLEDGE"),
            new Menu("ROLE_SETTINGS", "角色与权限", "MANAGE_ROLES"));

    private static final String ROLE_ROW = "SELECT id, name, policy_version FROM roles";
    private final JdbcClient db;
    private final ShareWorkflow shares;

    RolePolicies(JdbcClient db, ShareWorkflow shares) {
        this.db = db;
        this.shares = shares;
    }

    /** 在同一读取快照内取配置版本和选项，以免管理员打开混合了前后两个版本的表单。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Catalog catalog(UUID actor) {
        requireManager(actor);
        var rows = db.sql(ROLE_ROW + " ORDER BY FIELD(id, 'EMPLOYEE', 'COLLABORATOR', 'ADMIN', 'AUDITOR', 'SUPER_ADMIN')")
                .query((r,i) -> new RoleRow(r.getString(1), r.getString(2), r.getLong(3))).list();
        return new Catalog(rows.stream().map(this::view).toList(), PERMISSIONS, MENUS);
    }

    /**
     * 在角色行锁内核对版本。整组替换和变更审计共享事务，旧版本不能覆盖已提交的设置。
     * 允许隐藏某个有权使用的菜单，也允许角色仅登录而没有任何工作台。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Role save(FileWorkflow.Call call, String code, Update update) {
        requireManager(call.actorId());
        var row = db.sql(ROLE_ROW + " WHERE id = ? FOR UPDATE").param(code)
                .query((r,i) -> new RoleRow(r.getString(1), r.getString(2), r.getLong(3))).optional()
                .orElseThrow(() -> new FileWorkflowException(404, "NOT_FOUND"));
        code = row.code();
        if (PLATFORM.equals(code)) throw new FileWorkflowException(403, "FORBIDDEN");
        validate(update);
        if (row.version() != update.version()) throw new FileWorkflowException(409, "ROLE_POLICY_CHANGED");
        Role previous = view(row);
        if (new HashSet<>(previous.permissions()).equals(new HashSet<>(update.permissions()))
                && new HashSet<>(previous.menus()).equals(new HashSet<>(update.menus()))) return previous;

        db.sql("DELETE FROM role_permissions WHERE role_id = ?").param(code).update();
        for (String permission : update.permissions()) {
            db.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)").params(code, permission).update();
        }
        db.sql("DELETE FROM role_menus WHERE role_id = ?").param(code).update();
        for (String menu : update.menus()) {
            db.sql("INSERT INTO role_menus (role_id, menu_code) VALUES (?, ?)").params(code, menu).update();
        }

        long version = row.version() + 1;
        db.sql("UPDATE roles SET policy_version = ? WHERE id = ?").params(version, code).update();
        if (previous.permissions().contains("MANAGE_FILES") && !update.permissions().contains("MANAGE_FILES")) {
            shares.terminateAfterRoleChange(call, code);
        }
        // 审计保留当时已生效的完整选择，即使后续多次改动，仍能查明该版本授予了哪些能力。
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, source_ip, policy_role_id,
                    policy_version, permissions, policy_menus, occurred_at)
                VALUES (?, ?, 'PERMISSION', 'ROLE_POLICY_UPDATED', 'SUCCESS', ?, ?, ?, ?,
                    COALESCE((SELECT JSON_ARRAYAGG(permission_code) FROM role_permissions WHERE role_id = ?), JSON_ARRAY()),
                    COALESCE((SELECT JSON_ARRAYAGG(menu_code) FROM role_menus WHERE role_id = ?), JSON_ARRAY()), UTC_TIMESTAMP(6))
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), call.actorId().toString(),
                        call.sourceIp(), code, version, code, code).update();
        return view(new RoleRow(code, row.name(), version));
    }

    /** 对路径以外的全部选项执行允许列表及依赖校验；勾选菜单永远不会自动增加权限。 */
    static void validate(Update update) {
        if (update == null || update.version() == null || update.version() < 1
                || !distinctValues(update.permissions(), PERMISSIONS.size()) || !distinctValues(update.menus(), MENUS.size())) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        var permissions = new HashSet<>(update.permissions());
        if (!PERMISSIONS.stream().map(Permission::code).toList().containsAll(permissions) || permissions.contains("MANAGE_ROLES")
                || (permissions.contains("MANAGE_KNOWLEDGE") && !permissions.contains("USE_KNOWLEDGE"))
                || (!permissions.contains("MANAGE_FILES")
                    && (permissions.contains("UPLOAD_FILES") || permissions.contains("REQUEST_ACCESS")))) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        var eligible = MENUS.stream().filter(m -> permissions.contains(m.permission())).map(Menu::code).toList();
        if (!eligible.containsAll(update.menus())) throw new FileWorkflowException(400, "INVALID_INPUT");
    }

    private static boolean distinctValues(List<String> values, int maximum) {
        return values != null && values.size() <= maximum && new HashSet<>(values).size() == values.size()
                && values.stream().noneMatch(value -> value == null || value.isBlank());
    }

    private void requireManager(UUID account) {
        if (!RolePermissions.has(db, account, "MANAGE_ROLES")) throw new FileWorkflowException(403, "FORBIDDEN");
    }

    private Role view(RoleRow role) {
        var permissions = db.sql("SELECT permission_code FROM role_permissions WHERE role_id = ? ORDER BY permission_code")
                .param(role.code()).query(String.class).list();
        var menus = db.sql("SELECT menu_code FROM role_menus WHERE role_id = ? ORDER BY menu_code")
                .param(role.code()).query(String.class).list();
        return new Role(role.code(), role.name(), permissions, menus, role.version(), !PLATFORM.equals(role.code()));
    }
}
