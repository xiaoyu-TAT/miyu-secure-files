package com.miyu.backend.repository;

import com.miyu.backend.pojo.entity.Share;
import com.miyu.backend.pojo.entity.ShareTarget;
import com.miyu.backend.pojo.vo.FileInfo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 分享、邀请及短期访问凭证的持久化。事务和权限检查由业务层控制，本类仅接收已计算的凭证摘要。
 * 创建时先锁账号，随后遵循文件、分享的加锁顺序，避免与角色变更或撤销操作互相等待。
 */
@Repository
@Profile("mysql")
public class ShareRepository {
    private final JdbcClient db;

    ShareRepository(JdbcClient db) {
        this.db = db;
    }

    public record Locator(UUID id, UUID file) {}
    public record Invite(UUID invitee, LocalDateTime revokedAt) {}

    public void lockCreator(UUID creator) {
        db.sql("SELECT id FROM accounts WHERE id = ? FOR SHARE").param(creator.toString()).query(String.class).single();
    }

    public void insert(Share share, byte[] linkHash) {
        db.sql("""
                INSERT INTO file_shares (id, file_id, creator_id, link_hash, permission, password_hash,
                    watermark, created_at, expires_at, max_access_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(share.id().toString(), share.file().toString(), share.creator().toString(), linkHash,
                        share.permission(), share.passwordHash(), share.watermark(), share.created(), share.expiry(),
                        share.max()).update();
    }

    public void invite(UUID id, UUID invitee) {
        db.sql("INSERT INTO file_share_invitations (share_id, invitee_id) VALUES (?, ?)")
                .params(id.toString(), invitee.toString()).update();
    }

    public List<Share> findByCreator(UUID creator) {
        return db.sql("SELECT * FROM file_shares WHERE creator_id = ? ORDER BY created_at DESC, id")
                .param(creator.toString()).query(ShareRepository::row).list();
    }

    public void revoke(UUID id, LocalDateTime now) {
        db.sql("UPDATE file_shares SET revoked_at = ?, revocation_reason = 'MANUAL' WHERE id = ?")
                .params(now, id.toString()).update();
    }

    public void revokeInvitation(UUID id, UUID recipient, LocalDateTime now) {
        db.sql("UPDATE file_share_invitations SET revoked_at = ? WHERE share_id = ? AND invitee_id = ?")
                .params(now, id.toString(), recipient.toString()).update();
    }

    /** 清理已过期凭证、保存新摘要和递增使用次数，调用方持有同一分享行锁。 */
    public void issueTicket(UUID id, UUID recipient, UUID loginSession, byte[] ticketHash,
                            LocalDateTime checkedAt, LocalDateTime expiry) {
        db.sql("DELETE FROM file_share_sessions WHERE share_id = ? AND expires_at <= ?")
                .params(id.toString(), checkedAt).update();
        db.sql("""
                INSERT INTO file_share_sessions (ticket_hash, share_id, invitee_id, account_session_id, expires_at)
                    VALUES (?, ?, ?, ?, ?)
                """).params(ticketHash, id.toString(), recipient.toString(), loginSession.toString(), expiry).update();
        db.sql("UPDATE file_shares SET used_access_count = used_access_count + 1 WHERE id = ?")
                .param(id.toString()).update();
    }

    /** 凭证必须同时匹配分享、收件人和本次登录，过期即失效。 */
    public boolean validTicket(UUID id, UUID recipient, UUID loginSession, byte[] ticketHash, LocalDateTime now) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM file_share_sessions
                    WHERE ticket_hash = ? AND share_id = ? AND invitee_id = ? AND account_session_id = ? AND expires_at > ?)
                """).params(ticketHash, id.toString(), recipient.toString(), loginSession.toString(), now)
                .query(Boolean.class).single();
    }

    /** 按账号编号固定顺序加锁，与创建新分享互斥。 */
    public List<String> lockMembers(String roleId) {
        return db.sql("""
                SELECT a.id FROM accounts a JOIN account_roles r ON r.account_id = a.id
                WHERE r.role_id = ? ORDER BY a.id FOR UPDATE OF a
                """).param(roleId).query(String.class).list();
    }

    public List<Locator> activeByCreator(String account, LocalDateTime at) {
        return db.sql("""
                SELECT id, file_id FROM file_shares
                WHERE creator_id = ? AND revoked_at IS NULL AND expires_at > ? ORDER BY file_id, id
                """).params(account, at).query(ShareRepository::locator).list();
    }

    /** 收件人为空时使整条分享的凭证失效，单人撤销只清理该账号的凭证。 */
    public void invalidateTickets(UUID id, UUID recipient) {
        if (recipient == null) db.sql("DELETE FROM file_share_sessions WHERE share_id = ?").param(id.toString()).update();
        else db.sql("DELETE FROM file_share_sessions WHERE share_id = ? AND invitee_id = ?")
                .params(id.toString(), recipient.toString()).update();
    }

    public Optional<Locator> findOwned(UUID id, UUID creator) {
        return db.sql("SELECT id, file_id FROM file_shares WHERE id = ? AND creator_id = ?")
                .params(id.toString(), creator.toString()).query(ShareRepository::locator).optional();
    }

    public Optional<Locator> findByLink(byte[] hash) {
        return db.sql("SELECT id, file_id FROM file_shares WHERE link_hash = ?")
                .param(hash).query(ShareRepository::locator).optional();
    }

    public Share lockShare(UUID id) {
        return db.sql("SELECT * FROM file_shares WHERE id = ? FOR UPDATE").param(id.toString())
                .query(ShareRepository::row).single();
    }

    /** 列表查询只读。详情、兑换和撤销需先锁文件，再锁分享。 */
    public Optional<ShareTarget> findFile(UUID id, boolean lock) {
        return db.sql("""
                SELECT f.*, v.media_type FROM file_entries f LEFT JOIN file_versions v ON v.id = f.current_version_id
                WHERE f.id = ? AND f.kind = 'FILE'
                """ + (lock ? " FOR UPDATE OF f" : "")).param(id.toString()).query((row, index) ->
                        new ShareTarget(new FileInfo(id, uuid(row, "current_version_id"), row.getString("name"),
                                uuid(row, "owner_id"), row.getString("security_level")),
                                row.getString("state"), row.getString("media_type")))
                .optional();
    }

    public Optional<Invite> invitation(UUID id, UUID recipient) {
        return db.sql("SELECT revoked_at FROM file_share_invitations WHERE share_id = ? AND invitee_id = ?")
                .params(id.toString(), recipient.toString()).query((row, index) -> new Invite(recipient, time(row, "revoked_at")))
                .optional();
    }

    public List<Invite> invitations(UUID id) {
        return db.sql("SELECT invitee_id, revoked_at FROM file_share_invitations WHERE share_id = ? ORDER BY invitee_id")
                .param(id.toString()).query((row, index) -> new Invite(uuid(row, "invitee_id"),
                        time(row, "revoked_at"))).list();
    }

    private static Locator locator(ResultSet row, int index) throws SQLException {
        return new Locator(uuid(row, "id"), uuid(row, "file_id"));
    }
    private static Share row(ResultSet row, int index) throws SQLException {
        return new Share(uuid(row, "id"), uuid(row, "file_id"), uuid(row, "creator_id"), row.getString("permission"),
                row.getString("password_hash"), row.getBoolean("watermark"), time(row, "created_at"),
                time(row, "expires_at"), row.getObject("max_access_count", Integer.class), row.getLong("used_access_count"),
                row.getString("revocation_reason"));
    }

    private static UUID uuid(ResultSet row, String field) throws SQLException {
        String value = row.getString(field);
        return value == null ? null : UUID.fromString(value);
    }
    private static LocalDateTime time(ResultSet row, String field) throws SQLException {
        return row.getObject(field, LocalDateTime.class);
    }
}
