package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ShareInterval;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 分享创建者的授权历史与终止记录。权限变更方已锁定文件，所有读取和写入参与同一事务。
 * 授权历史按起点排序，保留已经撤销的区间，供业务层检查是否曾经中断。
 */
@Repository
@Profile("mysql")
public class ShareAuthorityRepository {
    private final JdbcClient db;

    ShareAuthorityRepository(JdbcClient db) {
        this.db = db;
    }

    public boolean canWorkWithFiles(UUID account) {
        return RolePermissions.has(db, account, "MANAGE_FILES");
    }

    public record ActiveShare(UUID id, boolean download, LocalDateTime created) {}

    public List<ShareInterval> history(UUID file, UUID creator) {
        return db.sql("""
                SELECT created_at, LEAST(expires_at, COALESCE(revoked_at, expires_at)) AS until_at,
                    JSON_CONTAINS(permissions, JSON_QUOTE('VIEW')) AS may_view,
                    JSON_CONTAINS(permissions, JSON_QUOTE('SHARE')) AS may_share,
                    JSON_CONTAINS(permissions, JSON_QUOTE('DOWNLOAD')) AS may_download
                FROM file_acl WHERE file_id = ? AND subject_id = ?
                ORDER BY created_at, id
                """).params(file.toString(), creator.toString()).query((row, index) -> new ShareInterval(
                        row.getObject("created_at", LocalDateTime.class), row.getObject("until_at", LocalDateTime.class),
                        row.getBoolean("may_view"), row.getBoolean("may_share"), row.getBoolean("may_download"))).list();
    }

    public List<ActiveShare> activeShares(UUID file, UUID subject, LocalDateTime now) {
        return db.sql("""
                SELECT id, permission, created_at FROM file_shares
                WHERE file_id = ? AND creator_id = ? AND revoked_at IS NULL AND expires_at > ?
                """).params(file.toString(), subject.toString(), now).query((row, index) ->
                        new ActiveShare(UUID.fromString(row.getString("id")), "DOWNLOAD".equals(row.getString("permission")),
                                row.getObject("created_at", LocalDateTime.class))).list();
    }

    /** 只有首次终止返回成功，调用方据此避免重复追加撤权审计。 */
    public boolean terminate(UUID share, LocalDateTime now) {
        return db.sql("""
                UPDATE file_shares SET revoked_at = ?, revocation_reason = 'CREATOR_PERMISSION_LOST'
                WHERE id = ? AND revoked_at IS NULL
                """).params(now, share.toString()).update() > 0;
    }

    /** 写审计只传业务编号与结构化判定。URL、口令、摘要和访问凭证都不进入此入口。 */
    public void audit(RequestContext call, String action, String outcome, UUID file, UUID share, UUID subject,
                      UUID acl, String reason, Boolean download, LocalDateTime expiry, LocalDateTime now) {
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, target_id, subject_id,
                    acl_id, share_id, reason_code, source_ip, permissions, expires_at, occurred_at)
                VALUES (?, ?, 'SHARE', ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSON), ?, ?)
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), action, outcome, text(call.actorId()),
                        text(file), text(subject), text(acl), text(share), reason, call.sourceIp(),
                        download == null ? "[]" : download ? "[\"VIEW\",\"DOWNLOAD\"]" : "[\"VIEW\"]",
                        expiry, now).update();
    }

    private static String text(UUID id) { return id == null ? null : id.toString(); }
}
