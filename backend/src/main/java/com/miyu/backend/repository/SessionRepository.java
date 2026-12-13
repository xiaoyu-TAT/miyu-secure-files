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

    public record LoginAccount(UUID id, String passwordHash, String status, boolean mustChangePassword) {}
    public record RefreshSession(UUID id, UUID account, LocalDateTime createdAt, LocalDateTime expiresAt) {}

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

    public void open(UUID id, UUID session, byte[] refreshHash, LocalDateTime now, LocalDateTime expiry) {
        db.sql("UPDATE accounts SET last_login_at = ? WHERE id = ?").params(now, id.toString()).update();
        db.sql("""
                INSERT INTO account_sessions (id, account_id, refresh_token_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """).params(session.toString(), id.toString(), refreshHash, now, expiry).update();
    }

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

    public boolean revokeByRefresh(byte[] hash, LocalDateTime now) {
        return db.sql("UPDATE account_sessions SET revoked_at = ? WHERE refresh_token_hash = ? AND revoked_at IS NULL")
                .params(now, hash).update() > 0;
    }

    public void revoke(UUID session, LocalDateTime now) {
        db.sql("UPDATE account_sessions SET revoked_at = ? WHERE id = ?")
                .params(now, session.toString()).update();
    }

    public String lockPasswordHash(UUID account) {
        return db.sql("SELECT password_hash FROM accounts WHERE id = ? FOR UPDATE")
                .param(account.toString()).query(String.class).single();
    }

    public void setPassword(UUID account, String hash) {
        db.sql("UPDATE accounts SET password_hash = ?, must_change_password = FALSE WHERE id = ?")
                .params(hash, account.toString()).update();
    }

    public void revokeAll(UUID account, LocalDateTime now) {
        db.sql("UPDATE account_sessions SET revoked_at = ? WHERE account_id = ? AND revoked_at IS NULL")
                .params(now, account.toString()).update();
    }

    /** 从同一查询快照读取角色、菜单及权限，角色代码和名称的顺序一一对应。 */
    public ProfileView profile(UUID account) {
        record Membership(String code, String name) {}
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
                SELECT a.display_name, a.email, d.id, d.name FROM accounts a JOIN departments d ON d.id = a.department_id
                WHERE a.id = ?
                """).param(account.toString()).query((row, index) -> new ProfileView(account,
                row.getString("display_name"), row.getString("email"), UUID.fromString(row.getString("id")),
                row.getString("name"), roles, names, permissions, menus, "SYSTEM")).single();
    }

    /** 登录审计只保留账号、追踪号与判定，不记录用户输入和凭证。 */
    public void loginAudit(UUID id, UUID trace, String ip, String outcome, String reason, LocalDateTime now) {
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, actor_id, source_ip,
                    outcome, reason_code, permissions, occurred_at)
                VALUES (?, ?, 'LOGIN', 'LOGIN', ?, ?, ?, ?, JSON_ARRAY(), ?)
                """).params(UUID.randomUUID().toString(), trace.toString(), id == null ? null : id.toString(), ip,
                outcome, reason, now).update();
    }
}
