package com.miyu.backend.repository;

import com.miyu.backend.pojo.vo.ProfileView;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 登录账号与会话的数据库访问。调用方负责签发、认证和事务，仓库只接收凭证摘要。
 * 需要同时更新账号和会话时，按账号、会话的顺序加锁，避免刷新与修改密码相互等待。
 */
@Repository
@Profile("mysql & https")
public class SessionRepository {
    private final JdbcClient db;

    SessionRepository(JdbcClient db) {
        this.db = db;
    }

    /** 登录核验使用的最小账号信息，只在服务端流转。 */
    public record LoginAccount(
            UUID id,                    // 账号编号，用于登录后加锁复查
            String passwordHash,        // 已编码的密码，仅用来校验登录输入
            String status,              // 账号状态，区分可用、已锁定和已停用
            boolean mustChangePassword  // 登录后是否须先完成密码修改
    ) {}

    /** 通过刷新摘要和有效期检查后返回的会话记录。 */
    public record RefreshSession(
            UUID id,                 // 会话编号，轮换刷新凭证时保持不变
            UUID account,            // 会话绑定的账号编号
            LocalDateTime createdAt, // 会话创建时间，用于区分普通和持久会话
            LocalDateTime expiresAt  // 首次登录确定的绝对截止时间，刷新时不顺延
    ) {}

    /** 只接受由业务层给出的列选择标志，客户端文字始终通过参数绑定。 */
    public Optional<LoginAccount> findAccount(String identifier, boolean byEmail) {
        String column = byEmail ? "email" : "username";
        return db.sql("SELECT id, password_hash, status, must_change_password FROM accounts WHERE " + column + " = ?")
                .param(identifier).query((row, index) -> new LoginAccount(
                        UUID.fromString(row.getString("id")), row.getString("password_hash"), row.getString("status"),
                        row.getBoolean("must_change_password"))).optional();
    }

    /** 验证密码后锁定账号并复查状态，避免登录期间的改密或停用被忽略。 */
    public Optional<LoginAccount> lockAccount(UUID id) {
        return db.sql("""
                SELECT id, password_hash, status, must_change_password FROM accounts WHERE id = ? FOR UPDATE
                """).param(id.toString()).query((row, index) -> new LoginAccount(id,
                row.getString("password_hash"), row.getString("status"), row.getBoolean("must_change_password")))
                .optional();
    }

    /** 登录成功后更新账号的最近登录时间，登记独立会话及刷新凭证摘要，截止时刻由登录策略确定。 */
    public void open(UUID id, UUID session, byte[] refreshHash, LocalDateTime now, LocalDateTime expiry) {
        db.sql("UPDATE accounts SET last_login_at = ? WHERE id = ?").params(now, id.toString()).update();
        db.sql("""
                INSERT INTO account_sessions (id, account_id, refresh_token_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """).params(session.toString(), id.toString(), refreshHash, now, expiry).update();
    }

    /** 按刷新摘要先定位账号，以便按统一顺序加锁。此处尚未判断会话是否过期或被撤销。 */
    public Optional<String> accountByRefresh(byte[] hash) {
        return db.sql("SELECT account_id FROM account_sessions WHERE refresh_token_hash = ?")
                .param(hash).query(String.class).optional();
    }

    /** 空结果代表账号不可用，有结果时布尔值表明是否须修改密码。 */
    public Optional<Boolean> lockActiveAccount(String account) {
        return db.sql("SELECT must_change_password FROM accounts WHERE id = ? AND status = 'ACTIVE' FOR UPDATE")
                .param(account).query(Boolean.class).optional();
    }

    /** 刷新时再次核对会话摘要、账号与期限，避免重复使用已轮换的凭证。 */
    public Optional<RefreshSession> lockRefresh(byte[] hash, String account, LocalDateTime now) {
        return db.sql("""
                SELECT id, account_id, created_at, expires_at FROM account_sessions
                WHERE refresh_token_hash = ? AND account_id = ? AND revoked_at IS NULL AND expires_at > ?
                FOR UPDATE
                """).params(hash, account, now).query((row, index) -> new RefreshSession(
                        UUID.fromString(row.getString("id")), UUID.fromString(row.getString("account_id")),
                        row.getObject("created_at", LocalDateTime.class), row.getObject("expires_at", LocalDateTime.class))).optional();
    }

    /** 替换指定会话的刷新凭证摘要。会话编号和首次登录时确定的截止期限都保持不变。 */
    public void rotate(UUID session, byte[] nextHash) {
        db.sql("UPDATE account_sessions SET refresh_token_hash = ? WHERE id = ?")
                .params(nextHash, session.toString()).update();
    }

    /** 只查询仍有效的会话，返回账号此刻的强制改密标志。 */
    public Optional<Boolean> changeRequired(UUID session, UUID account, LocalDateTime now) {
        return db.sql("""
                SELECT a.must_change_password FROM account_sessions s JOIN accounts a ON a.id = s.account_id
                WHERE s.id = ? AND a.id = ? AND s.revoked_at IS NULL AND s.expires_at > ? AND a.status = 'ACTIVE'
                """).params(session.toString(), account.toString(), now).query(Boolean.class).optional();
    }

    /** 退出时按刷新凭证摘要标记撤销。仅实际更新到未撤销记录才返回 true。 */
    public boolean revokeByRefresh(byte[] hash, LocalDateTime now) {
        return db.sql("UPDATE account_sessions SET revoked_at = ? WHERE refresh_token_hash = ? AND revoked_at IS NULL")
                .params(now, hash).update() > 0;
    }

    /** 通过已核验的访问令牌定位会话后，按会话编号记录退出时间。 */
    public void revoke(UUID session, LocalDateTime now) {
        db.sql("UPDATE account_sessions SET revoked_at = ? WHERE id = ?")
                .params(now, session.toString()).update();
    }

    /** 改密前独占账号行并读取当前密码校验值，防止两个改密请求同时通过旧密码验证。 */
    public String lockPasswordHash(UUID account) {
        return db.sql("SELECT password_hash FROM accounts WHERE id = ? FOR UPDATE")
                .param(account.toString()).query(String.class).single();
    }

    /** 保存新密码的校验值并清除强制改密标记，与撤销旧会话使用同一事务。 */
    public void setPassword(UUID account, String hash) {
        db.sql("UPDATE accounts SET password_hash = ?, must_change_password = FALSE WHERE id = ?")
                .params(hash, account.toString()).update();
    }

    /** 改密后撤销该账号尚未撤销的全部会话，其他设备也需重新认证。 */
    public void revokeAll(UUID account, LocalDateTime now) {
        db.sql("UPDATE account_sessions SET revoked_at = ? WHERE account_id = ? AND revoked_at IS NULL")
                .params(now, account.toString()).update();
    }

    /** 从同一查询快照读取角色、菜单及权限，角色代码和名称的顺序一一对应。 */
    public ProfileView profile(UUID account) {

        /** 一次读取一对角色代码和名称，避免分两次查询导致顺序不一致。 */
        record Membership(
                String code, // 账号所属角色的代码
                String name  // 与该角色代码对应的名称
        ) {}
        var memberships = db.sql("""
                SELECT r.id, r.name FROM account_roles ar JOIN roles r ON r.id = ar.role_id
                WHERE ar.account_id = ? ORDER BY r.id
                """).param(account.toString()).query((r, i) -> new Membership(r.getString(1), r.getString(2))).list();
        var roles = memberships.stream().map(Membership::code).toList();
        var names = memberships.stream().map(Membership::name).toList();
        var permissions = RolePermissions.permissions(db, account);
        var menus = db.sql("""
                SELECT DISTINCT rm.menu_code FROM account_roles ar JOIN role_menus rm ON rm.role_id = ar.role_id
                WHERE ar.account_id = ? ORDER BY rm.menu_code
                """).param(account.toString()).query(String.class).list();
        return db.sql("""
                SELECT a.display_name, a.member_number, a.email, d.id, d.name FROM accounts a JOIN departments d ON d.id = a.department_id
                WHERE a.id = ?
                """).param(account.toString()).query((row, index) -> new ProfileView(account,
                row.getString("display_name"), com.miyu.backend.pojo.vo.User.code(row.getLong("member_number")), row.getString("email"), UUID.fromString(row.getString("id")),
                row.getString("name"), roles, names, permissions, menus, "SYSTEM")).single();
    }

    /** 记录登录结果、来源地址及追踪号，能确认身份时关联账号。用户输入和凭证不得进入审计。 */
    public void loginAudit(UUID id, UUID trace, String ip, String outcome, String reason, LocalDateTime now) {
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, actor_id, source_ip,
                    outcome, reason_code, permissions, occurred_at)
                VALUES (?, ?, 'LOGIN', 'LOGIN', ?, ?, ?, ?, JSON_ARRAY(), ?)
                """).params(UUID.randomUUID().toString(), trace.toString(), id == null ? null : id.toString(), ip,
                outcome, reason, now).update();
    }
}
