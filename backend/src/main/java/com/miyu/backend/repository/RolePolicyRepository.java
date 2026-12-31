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

    /**
     * 分享、待审分享和云端处理单使用相同的多角色合并规则。只统计撤掉当前角色后确实失去文件功能的账号，
     * 只关闭菜单不会改变功能。停用账号对应的记录与实际关单逻辑一致。
     */
    private static final String LOSING_FILES = """
            JOIN accounts a ON a.id=ar.account_id
            WHERE ar.role_id=? AND (a.status<>'ACTIVE' OR NOT EXISTS (
                SELECT 1 FROM account_roles other JOIN role_permissions rp ON rp.role_id=other.role_id
                WHERE other.account_id=a.id AND other.role_id<>ar.role_id AND rp.permission_code='MANAGE_FILES'))
            """;

    /** 领满后仍可能持有凭证，故按未撤销、未到期的记录计算。 */
    public Set<UUID> endingShares(String code, LocalDateTime now) {
        return Set.copyOf(db.sql("""
                SELECT s.id FROM file_shares s JOIN account_roles ar ON ar.account_id=s.creator_id
                """ + LOSING_FILES + " AND s.revoked_at IS NULL AND s.expires_at>?")
                .params(code, now).query((r,i) -> UUID.fromString(r.getString(1))).list());
    }

    /** 只计算本次要关闭的分享申请。已自然过期的单据按到期处理，不混进管理员确认的集合。 */
    public Set<UUID> endingShareReviews(String code, LocalDateTime now) {
        return Set.copyOf(db.sql("""
                SELECT s.id FROM file_reviews s JOIN account_roles ar ON ar.account_id=s.applicant_id
                """ + LOSING_FILES + " AND s.kind='SHARE' AND s.status='PENDING' AND s.expires_at>?")
                .params(code, now).query((r,i) -> UUID.fromString(r.getString(1))).list());
    }

    /** 只在事务内部使用。申请编号只属于一种状态，批准之后仍是原申请编号。 */
    public record AiReview(UUID id, UUID file, UUID applicant, String status) {}

    /** 由账号的全部角色决定是否终止。已过期但尚未由调度器收尾的单据不计入撤岗影响。 */
    public List<AiReview> endingAi(String code, LocalDateTime now) {
        return db.sql("""
                SELECT s.id,s.file_id,s.applicant_id,s.status
                FROM file_ai_reviews s JOIN account_roles ar ON ar.account_id=s.applicant_id
                """ + LOSING_FILES + " AND s.status IN ('PENDING','APPROVED') AND s.expires_at>? ORDER BY s.id")
                .params(code,now).query((r,i) -> new AiReview(UUID.fromString(r.getString(1)),
                        UUID.fromString(r.getString(2)),UUID.fromString(r.getString(3)),r.getString(4))).list();
    }

    /**
     * 已锁定角色的所有成员，新申请和新分享必须等账号解锁。不同角色仍可能涉及同一批文件，
     * 例如甲持有云端许可，乙为这些文件创建了分享。三类来源先合并去重，再按文件编号逐行锁定，
     * 避免先按人员或来源分批上锁而产生相反的持锁顺序。锁后重新读取实际影响，不能用候选列表代替。
     * 待审分享包括刚过期的单据，因为分享服务还会在同一事务内收尾并记录自然到期。
     */
    public void lockAffectedFiles(String code, LocalDateTime now) {
        var ids = db.sql("""
                SELECT s.file_id FROM file_shares s JOIN account_roles ar ON ar.account_id=s.creator_id
                """ + LOSING_FILES + """
                  AND s.revoked_at IS NULL AND s.expires_at>?
                UNION
                SELECT s.file_id FROM file_reviews s JOIN account_roles ar ON ar.account_id=s.applicant_id
                """ + LOSING_FILES + """
                  AND s.kind='SHARE' AND s.status='PENDING'
                UNION
                SELECT s.file_id FROM file_ai_reviews s JOIN account_roles ar ON ar.account_id=s.applicant_id
                """ + LOSING_FILES + """
                  AND s.status IN ('PENDING','APPROVED') AND s.expires_at>?
                ORDER BY file_id
                """).params(code,now,code,code,now).query(String.class).list();
        for (String id : ids) {
            db.sql("SELECT id FROM file_entries WHERE id=? FOR UPDATE").param(id).query(String.class).single();
        }
    }

    /** 云端许可终止后只为仍在保留期内且未隔离的活动版本重新建立本机索引。 */
    public record LocalIndex(UUID version, String level, boolean eligible) {}

    /** 如果执行到该单时已经自然过期，实际关单集合发生变化，交给角色服务撤销整笔保存。 */
    public Optional<LocalIndex> closedAiIndex(UUID review, LocalDateTime now) {
        return db.sql("""
                SELECT f.current_version_id,f.security_level,
                       f.kind='FILE' AND f.state='ACTIVE' AND (f.retention_until IS NULL OR f.retention_until>?)
                       AND v.integrity_status<>'FAILED' AS eligible
                FROM file_ai_reviews r JOIN file_entries f ON f.id=r.file_id
                JOIN file_versions v ON v.id=f.current_version_id AND v.file_id=f.id
                WHERE r.id=? AND r.status='CLOSED'
                """).params(now,review.toString()).query((r,i) -> new LocalIndex(UUID.fromString(r.getString(1)),
                        r.getString(2),r.getBoolean(3))).optional();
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
