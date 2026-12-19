package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.RequestContext;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 角色配置持久化。所有写入都由业务层在锁定角色行后、同一个事务内发起。 */
@Repository
@Profile("mysql & https")
public class RolePolicyRepository {

    /** 角色主表记录，权限和菜单需按角色代码另查。 */
    public record RoleRow(
            String code,  // 角色代码，作为两张配置关联表的查询条件
            String name,  // 角色的当前显示名称
            long version  // 保存时用于检测并发编辑的配置版本
    ) {}
    private static final String ROLE_ROW = "SELECT id, name, policy_version FROM roles";
    private final JdbcClient db;

    RolePolicyRepository(JdbcClient db) {
        this.db = db;
    }

    /** 判断当前账号是否拥有 MANAGE_ROLES 功能，角色名称和菜单可见性不参与判定。 */
    public boolean canManage(UUID account) {
        return RolePermissions.has(db, account, "MANAGE_ROLES");
    }

    /** 按工作台显示顺序读取角色编号、名称及配置版本，供管理页逐个装配权限和菜单。 */
    public List<RoleRow> roles() {
        return db.sql(ROLE_ROW + " ORDER BY FIELD(id, 'EMPLOYEE', 'COLLABORATOR', 'ADMIN', 'AUDITOR', 'SUPER_ADMIN')")
                .query((r,i) -> new RoleRow(r.getString(1), r.getString(2), r.getLong(3))).list();
    }

    /** 只读预览不加写锁。保存时仍由 lockRole 重新核对同一配置版本。 */
    public Optional<RoleRow> get(String code) {
        return db.sql(ROLE_ROW + " WHERE id = ?").param(code)
                .query((r,i) -> new RoleRow(r.getString(1), r.getString(2), r.getLong(3))).optional();
    }

    /** 单行仅包含一个成员的其他角色所提供的某项能力。无其他角色时 kind 和 value 允许为空。 */
    public record Contribution(String account, String kind, String value) {}

    /** 固定查询次数取回其他角色的并集，不在成员循环内查询数据库或拼接易截断的字段。 */
    public List<Contribution> otherRoles(String code) {
        return db.sql("""
                SELECT DISTINCT a.id, options.kind, options.option_code
                FROM account_roles current_role_link JOIN accounts a ON a.id=current_role_link.account_id
                LEFT JOIN account_roles other ON other.account_id=a.id AND other.role_id<>current_role_link.role_id
                LEFT JOIN (
                    SELECT role_id,'P' kind,permission_code option_code FROM role_permissions
                    UNION ALL
                    SELECT role_id,'M' kind,menu_code option_code FROM role_menus
                ) options ON options.role_id=other.role_id
                WHERE current_role_link.role_id=? AND a.status='ACTIVE'
                ORDER BY a.id,options.kind,options.option_code
                """).param(code).query((r,i) -> new Contribution(r.getString(1),r.getString(2),r.getString(3))).list();
    }

    /** 终止条件与分享服务一致。领满后仍可能持有凭证，故按未撤销、未到期的记录计算。 */
    public Set<UUID> endingShares(String code, LocalDateTime now) {
        return Set.copyOf(db.sql("""
                SELECT s.id FROM file_shares s JOIN account_roles ar ON ar.account_id=s.creator_id
                JOIN accounts a ON a.id=ar.account_id
                WHERE ar.role_id=? AND s.revoked_at IS NULL AND s.expires_at>?
                  AND (a.status<>'ACTIVE' OR NOT EXISTS (
                    SELECT 1 FROM account_roles other JOIN role_permissions rp ON rp.role_id=other.role_id
                    WHERE other.account_id=a.id AND other.role_id<>ar.role_id AND rp.permission_code='MANAGE_FILES'))
                """).params(code, now).query((r,i) -> UUID.fromString(r.getString(1))).list());
    }

    /** 返回加锁后的名称和版本，空结果交给业务层处理为不存在。 */
    public Optional<RoleRow> lockRole(String code) {
        return db.sql(ROLE_ROW + " WHERE id = ? FOR UPDATE").param(code)
                .query((r,i) -> new RoleRow(r.getString(1), r.getString(2), r.getLong(3))).optional();
    }

    /** 取单个角色关联的功能权限代码，按代码排序，供表单回显及保存前比较。 */
    public List<String> permissions(String code) {
        return db.sql("SELECT permission_code FROM role_permissions WHERE role_id = ? ORDER BY permission_code")
                .param(code).query(String.class).list();
    }

    /** 取单个角色启用的菜单代码。功能权限和导航入口分别存储，允许有权限但隐藏入口。 */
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
