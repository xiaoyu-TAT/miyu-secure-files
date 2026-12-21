package com.miyu.backend.repository;

import com.miyu.backend.pojo.vo.FileAccessSummary.Invitation;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 按文件、当前创建人和指定成员定位邀请。只返回业务编号、动作及时间，无须读取任何凭据。 */
@Repository
@Profile("mysql")
public class FileAccessSummaryRepository {
    private final JdbcClient db;

    public FileAccessSummaryRepository(JdbcClient db) {
        this.db = db;
    }

    /** 创建时刻仅用于在服务端复查委托权限的连续性。 */
    public record Candidate(LocalDateTime createdAt, Invitation invitation) {}

    /**
     * 仅选中本人创建且该成员仍受邀的分享。领取额度属于整条分享，已领资格属于个人。
     * 个人可能从多个登录会话领取，取各自受会话期限约束后的最晚截止时间，忽略已经退出或过期的会话。
     */
    public List<Candidate> invitations(UUID file, UUID creator, UUID subject, LocalDateTime now) {
        return db.sql("""
                SELECT s.id, s.permission, s.created_at, s.expires_at,
                       (s.max_access_count IS NULL OR s.used_access_count < s.max_access_count) AS can_redeem,
                       (SELECT MAX(LEAST(t.expires_at, a.expires_at))
                          FROM file_share_sessions t JOIN account_sessions a
                            ON a.id=t.account_session_id AND a.account_id=t.invitee_id
                         WHERE t.share_id=s.id AND t.invitee_id=i.invitee_id
                           AND a.revoked_at IS NULL AND a.expires_at>:now AND t.expires_at>:now) AS ticket_until
                FROM file_shares s JOIN file_share_invitations i ON i.share_id=s.id
                WHERE s.file_id=:file AND s.creator_id=:creator AND i.invitee_id=:subject
                  AND s.revoked_at IS NULL AND i.revoked_at IS NULL AND s.expires_at>:now
                ORDER BY s.created_at DESC, s.id
                """).param("file", file.toString()).param("creator", creator.toString())
                .param("subject", subject.toString()).param("now", now)
                .query((row, index) -> new Candidate(row.getObject("created_at", LocalDateTime.class),
                        new Invitation(QuerySupport.id(row, "id"), row.getString("permission"),
                                QuerySupport.instant(row, "expires_at"), row.getBoolean("can_redeem"),
                                QuerySupport.instant(row, "ticket_until")))).list();
    }
}
