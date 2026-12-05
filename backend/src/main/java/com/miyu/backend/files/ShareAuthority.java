package com.miyu.backend.files;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 分享资格由文件主权与直接 ACL 决定，邀请产生的访问能力不参与二次分享。 */
@Component
@Profile("mysql")
final class ShareAuthority {
    private final JdbcClient db;

    ShareAuthority(JdbcClient db) { this.db = db; }

    boolean employee(UUID account) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM accounts a JOIN account_roles r ON r.account_id = a.id
                    WHERE a.id = ? AND a.status = 'ACTIVE' AND r.role_id IN ('EMPLOYEE', 'ADMIN'))
                """).param(account.toString()).query(Boolean.class).single();
    }

    private record Interval(LocalDateTime from, LocalDateTime until, boolean view, boolean share, boolean download) {
        boolean grants(String permission) {
            return switch (permission) {
                case "VIEW" -> view;
                case "SHARE" -> share;
                case "DOWNLOAD" -> download;
                default -> false;
            };
        }
    }

    /**
     * 每个必需动作分别合并授权区间。创建后曾有间断，即使此刻存在新 ACL，也不能恢复旧分享。
     * 只检查到分享期限或当前时刻，在到期的同一瞬间授权已失效。
     */
    boolean continuous(UUID file, UUID owner, UUID creator, boolean download, LocalDateTime since, LocalDateTime now) {
        if (!employee(creator)) return false;
        if (creator.equals(owner)) return true;
        List<Interval> history = db.sql("""
                SELECT created_at, LEAST(expires_at, COALESCE(revoked_at, expires_at)) AS until_at,
                    JSON_CONTAINS(permissions, JSON_QUOTE('VIEW')) AS may_view,
                    JSON_CONTAINS(permissions, JSON_QUOTE('SHARE')) AS may_share,
                    JSON_CONTAINS(permissions, JSON_QUOTE('DOWNLOAD')) AS may_download
                FROM file_acl WHERE file_id = ? AND subject_id = ?
                ORDER BY created_at, id
                """).params(file.toString(), creator.toString()).query((row, index) -> new Interval(
                        row.getObject("created_at", LocalDateTime.class), row.getObject("until_at", LocalDateTime.class),
                        row.getBoolean("may_view"), row.getBoolean("may_share"), row.getBoolean("may_download"))).list();
        return covers(history, "VIEW", since, now) && covers(history, "SHARE", since, now)
                && (!download || covers(history, "DOWNLOAD", since, now));
    }

    private static boolean covers(List<Interval> history, String permission, LocalDateTime since, LocalDateTime now) {
        var cursor = since;
        for (var grant : history) {
            if (!grant.grants(permission) || !grant.until().isAfter(cursor)) continue;
            if (grant.from().isAfter(cursor)) return false;
            cursor = grant.until();
            if (cursor.isAfter(now)) return true;
        }
        return false;
    }

    /**
     * ACL 写入方持有文件锁。撤销之后及补发之前同步判断同一主体创建的分享，
     * 让旧分享在权限重新增加前保存终止状态。受邀人的独立 ACL 变化不会影响收到的分享。
     */
    void afterAuthorityChange(FileWorkflow.Call call, UUID file, UUID owner, UUID subject,
                              UUID changedAcl, LocalDateTime now) {
        record ActiveShare(UUID id, boolean download, LocalDateTime created) {}
        var shares = db.sql("""
                SELECT id, permission, created_at FROM file_shares
                WHERE file_id = ? AND creator_id = ? AND revoked_at IS NULL AND expires_at > ?
                """).params(file.toString(), subject.toString(), now).query((row, index) ->
                        new ActiveShare(UUID.fromString(row.getString("id")), "DOWNLOAD".equals(row.getString("permission")),
                                row.getObject("created_at", LocalDateTime.class))).list();
        for (var share : shares) {
            if (!continuous(file, owner, subject, share.download(), share.created(), now)) {
                terminate(call, file, share.id(), subject, changedAcl, share.download(), now);
            }
        }
    }

    void terminate(FileWorkflow.Call call, UUID file, UUID share, UUID creator, UUID acl,
                   boolean download, LocalDateTime now) {
        int changed = db.sql("""
                UPDATE file_shares SET revoked_at = ?, revocation_reason = 'CREATOR_PERMISSION_LOST'
                WHERE id = ? AND revoked_at IS NULL
                """).params(now, share.toString()).update();
        if (changed > 0) {
            audit(call, "SHARE_AUTHORITY_LOST", "SUCCESS", file, share, creator, acl,
                    "CREATOR_PERMISSION_LOST", download, null, now);
        }
    }

    /** 写审计只传业务编号与结构化判定。URL、口令、摘要和访问凭证都不进入此入口。 */
    void audit(FileWorkflow.Call call, String action, String outcome, UUID file, UUID share, UUID subject,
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
