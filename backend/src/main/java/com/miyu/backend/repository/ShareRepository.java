package com.miyu.backend.repository;

import com.miyu.backend.pojo.entity.Share;
import com.miyu.backend.pojo.entity.ShareTarget;
import com.miyu.backend.pojo.vo.FileInfo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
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

    /** 先定位两条记录，再按统一顺序获取行锁。 */
    public record Locator(
            UUID id,   // 分享业务编号
            UUID file  // 关联文件编号，先锁定该文件
    ) {}

    /** 单个收件人的邀请记录，撤回邀请保留原有记录。 */
    public record Invite(
            UUID invitee,            // 受邀账号编号
            LocalDateTime revokedAt  // 该账号被单独撤回邀请的时刻，未撤回时为空
    ) {}

    /** 以共享锁固定创建者账号，角色撤权取得该账号排他锁后才能扫描并终止受影响的分享。 */
    public void lockCreator(UUID creator) {
        db.sql("SELECT id FROM accounts WHERE id = ? FOR SHARE").param(creator.toString()).query(String.class).single();
    }

    /** 登记文件、创建者、期限、领取限制和校验值。原始链接与口令不进入分享表。 */
    public void insert(Share share, byte[] linkHash) {
        db.sql("""
                INSERT INTO file_shares (id, file_id, creator_id, link_hash, permission, password_hash,
                    watermark, created_at, expires_at, max_access_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(share.id().toString(), share.file().toString(), share.creator().toString(), linkHash,
                        share.permission(), share.passwordHash(), share.watermark(), share.created(), share.expiry(),
                        share.max()).update();
    }

    /** 为指定分享新增一条受邀账号关系，后续可按账号独立撤回。 */
    public void invite(UUID id, UUID invitee) {
        db.sql("INSERT INTO file_share_invitations (share_id, invitee_id) VALUES (?, ?)")
                .params(id.toString(), invitee.toString()).update();
    }

    /** 只投影管理列表需要的字段，口令是否启用由数据库计算，链接与校验值均不离开数据库。 */
    public record Listing(Share share, ShareTarget file, boolean passwordRequired) {}

    /** 无状态过滤时总数可直接按创建者索引计算，避免把全部历史读入 JVM。 */
    public long countByCreator(UUID creator) {
        return db.sql("SELECT COUNT(*) FROM file_shares WHERE creator_id=?").param(creator.toString())
                .query(Long.class).single();
    }

    /** 未选状态时只取当前页。有状态过滤时需先在业务层合并委托授权的连续区间，再分页。 */
    public List<Listing> listByCreator(UUID creator, boolean filtered, long skip, int size) {
        String sql = """
                SELECT s.id,s.file_id,s.creator_id,s.permission,s.password_hash IS NOT NULL AS protected_by_password,
                       s.watermark,s.created_at,s.expires_at,s.max_access_count,s.used_access_count,s.revocation_reason,
                       f.name,f.owner_id,f.current_version_id,f.security_level,f.state
                FROM file_shares s JOIN file_entries f ON f.id=s.file_id
                WHERE s.creator_id=:creator ORDER BY s.created_at DESC,s.id
                """;
        var query = db.sql(filtered ? sql : sql + " LIMIT :size OFFSET :skip").param("creator", creator.toString());
        if (!filtered) query.param("size", size).param("skip", skip);
        return query.query((r, i) -> {
            Share entry = map(r, null);
            var file = new FileInfo(entry.file(), uuid(r,"current_version_id"), r.getString("name"),
                    uuid(r,"owner_id"), r.getString("security_level"));
            return new Listing(entry, new ShareTarget(file, r.getString("state"), null), r.getBoolean("protected_by_password"));
        }).list();
    }

    /** 最多一页的分享编号来自已鉴权的查询。绑定集合参数，不拼接标识符或用户输入。 */
    public Map<UUID,List<Invite>> pageInvitations(List<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        return db.sql("""
                SELECT share_id,invitee_id,revoked_at FROM file_share_invitations
                WHERE share_id IN (:ids) ORDER BY share_id,invitee_id
                """).param("ids", ids.stream().map(UUID::toString).toList())
                .query((r, i) -> Map.entry(uuid(r,"share_id"), new Invite(uuid(r,"invitee_id"), time(r,"revoked_at"))))
                .list().stream().collect(Collectors.groupingBy(Map.Entry::getKey,
                        Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }

    /** 登记创建人主动撤销整条分享的时间及原因，区别于因失权而自动终止。 */
    public void revoke(UUID id, LocalDateTime now) {
        db.sql("UPDATE file_shares SET revoked_at = ?, revocation_reason = 'MANUAL' WHERE id = ?")
                .params(now, id.toString()).update();
    }

    /** 只更新指定分享下该账号的撤回时间，保留其他收件人的邀请记录。 */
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

    /** 按文件和分享编号顺序查找创建者仍未撤销且未到期的分享，供角色变更后逐条复查。 */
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

    /** 用创建者账号和分享业务编号共同定位记录，其他人的分享不会出现在查询结果中。 */
    public Optional<Locator> findOwned(UUID id, UUID creator) {
        return db.sql("SELECT id, file_id FROM file_shares WHERE id = ? AND creator_id = ?")
                .params(id.toString(), creator.toString()).query(ShareRepository::locator).optional();
    }

    /** 收件人入口通过链接摘要定位分享。找到记录后仍需检查邀请、期限和凭证。 */
    public Optional<Locator> findByLink(byte[] hash) {
        return db.sql("SELECT id, file_id FROM file_shares WHERE link_hash = ?")
                .param(hash).query(ShareRepository::locator).optional();
    }

    /** 按分享编号独占分享行，串行处理领取计数、签发和撤回。调用前必须先锁文件。 */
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

    /** 按分享和账号查邀请。空结果表示从未受邀，存在记录时还需检查是否已撤回。 */
    public Optional<Invite> invitation(UUID id, UUID recipient) {
        return db.sql("SELECT revoked_at FROM file_share_invitations WHERE share_id = ? AND invitee_id = ?")
                .params(id.toString(), recipient.toString()).query((row, index) -> new Invite(recipient, time(row, "revoked_at")))
                .optional();
    }

    /** 按账号编号列出分享的全部邀请，包括已撤回的记录，供创建者管理页面展示。 */
    public List<Invite> invitations(UUID id) {
        return db.sql("SELECT invitee_id, revoked_at FROM file_share_invitations WHERE share_id = ? ORDER BY invitee_id")
                .param(id.toString()).query((row, index) -> new Invite(uuid(row, "invitee_id"),
                        time(row, "revoked_at"))).list();
    }

    /** 将查询结果中的分享编号和文件编号配对，供后续按固定顺序加锁。 */
    private static Locator locator(ResultSet row, int index) throws SQLException {
        return new Locator(uuid(row, "id"), uuid(row, "file_id"));
    }

    /** 映射分享规则和已用次数。领取上限使用可空整数，以便区分不限次数和已用完次数。 */
    private static Share row(ResultSet row, int index) throws SQLException {
        return map(row, row.getString("password_hash"));
    }

    private static Share map(ResultSet row, String passwordHash) throws SQLException {
        return new Share(uuid(row, "id"), uuid(row, "file_id"), uuid(row, "creator_id"), row.getString("permission"),
                passwordHash, row.getBoolean("watermark"), time(row, "created_at"),
                time(row, "expires_at"), row.getObject("max_access_count", Integer.class), row.getLong("used_access_count"),
                row.getString("revocation_reason"));
    }

    private static UUID uuid(ResultSet row, String field) throws SQLException {
        String value = row.getString(field);
        return value == null ? null : UUID.fromString(value);
    }
    /** 按库中约定的 UTC 读取分享时间，无撤销时间等可选值时保留 null。 */
    private static LocalDateTime time(ResultSet row, String field) throws SQLException {
        return row.getObject(field, LocalDateTime.class);
    }
}
