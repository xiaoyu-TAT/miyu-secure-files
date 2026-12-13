package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.RequestContext;

import java.util.List;
import java.util.UUID;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 角色配置持久化。所有写入都由业务层在锁定角色行后、同一个事务内发起。 */
@Repository
@Profile("mysql & https")
public class RolePolicyRepository {
    public record RoleRow(String code, String name, long version) {}
    private static final String ROLE_ROW = "SELECT id, name, policy_version FROM roles";
    private final JdbcClient db;

    RolePolicyRepository(JdbcClient db) {
        this.db = db;
    }

    public boolean canManage(UUID account) {
        return RolePermissions.has(db, account, "MANAGE_ROLES");
    }

    public List<RoleRow> roles() {
        return db.sql(ROLE_ROW + " ORDER BY FIELD(id, 'EMPLOYEE', 'COLLABORATOR', 'ADMIN', 'AUDITOR', 'SUPER_ADMIN')")
                .query((r,i) -> new RoleRow(r.getString(1), r.getString(2), r.getLong(3))).list();
    }

    /** 返回加锁后的名称和版本，空结果交给业务层处理为不存在。 */
    public Optional<RoleRow> lockRole(String code) {
        return db.sql(ROLE_ROW + " WHERE id = ? FOR UPDATE").param(code)
                .query((r,i) -> new RoleRow(r.getString(1), r.getString(2), r.getLong(3))).optional();
    }

    public List<String> permissions(String code) {
        return db.sql("SELECT permission_code FROM role_permissions WHERE role_id = ? ORDER BY permission_code")
                .param(code).query(String.class).list();
    }

    public List<String> menus(String code) {
        return db.sql("SELECT menu_code FROM role_menus WHERE role_id = ? ORDER BY menu_code")
                .param(code).query(String.class).list();
    }

    /** 替换整个选项集并递增版本。不要单独提交某一张关联表。 */
    public void replace(String code, List<String> permissions, List<String> menus, long version) {
        db.sql("DELETE FROM role_permissions WHERE role_id = ?").param(code).update();
        for (String permission : permissions) {
            db.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)").params(code, permission).update();
        }
        db.sql("DELETE FROM role_menus WHERE role_id = ?").param(code).update();
        for (String menu : menus) {
            db.sql("INSERT INTO role_menus (role_id, menu_code) VALUES (?, ?)").params(code, menu).update();
        }
        db.sql("UPDATE roles SET policy_version = ? WHERE id = ?").params(version, code).update();
    }

    /** 读取本事务写入的记录，保存该版本实际生效的权限和菜单。 */
    public void audit(RequestContext call, String code, long version) {
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, source_ip, policy_role_id,
                    policy_version, permissions, policy_menus, occurred_at)
                VALUES (?, ?, 'PERMISSION', 'ROLE_POLICY_UPDATED', 'SUCCESS', ?, ?, ?, ?,
                    COALESCE((SELECT JSON_ARRAYAGG(permission_code) FROM role_permissions WHERE role_id = ?), JSON_ARRAY()),
                    COALESCE((SELECT JSON_ARRAYAGG(menu_code) FROM role_menus WHERE role_id = ?), JSON_ARRAY()), UTC_TIMESTAMP(6))
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), call.actorId().toString(),
                        call.sourceIp(), code, version, code, code).update();
    }
}
