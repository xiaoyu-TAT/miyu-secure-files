package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ShareInterval;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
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
    private final DownloadMonitor downloads;

    private final FileReviewRepository reviews;

    private final ShareRepository shares;

    ShareAuthorityRepository(JdbcClient db, DownloadMonitor downloads, FileReviewRepository reviews, ShareRepository shares) {
        this.shares = shares;
        this.reviews=reviews;
        this.db = db;
        this.downloads = downloads;
    }

    /** 查询当前角色是否仍授予文件功能，停用账号和失去该功能的账号均返回 false。 */
    public boolean canWorkWithFiles(UUID account) {
        return RolePermissions.has(db, account, "MANAGE_FILES");
    }

    /** 授权发生变化时需要复查的分享，不含已过期或已撤销的记录。 */
    public record ActiveShare(
            UUID id,               // 分享业务编号
            boolean download,      // 是否还需复核创建者的下载权
            LocalDateTime created  // 分享创建时间，也是授权连续性检查的起点
    ) {}

    /** 提前撤销时截止时间取较早者。两种查询复用相同投影，按起点排序后交给授权策略。 */
    private static final String INTERVALS = """
            SELECT file_id,created_at,LEAST(expires_at,COALESCE(revoked_at,expires_at)) AS until_at,
                JSON_CONTAINS(permissions, JSON_QUOTE('VIEW')) AS may_view,
                JSON_CONTAINS(permissions, JSON_QUOTE('SHARE')) AS may_share,
                JSON_CONTAINS(permissions, JSON_QUOTE('DOWNLOAD')) AS may_download
            FROM file_acl WHERE subject_id=:creator
            """;

    public List<ShareInterval> history(UUID file, UUID creator) {
        return histories(Set.of(file), creator).getOrDefault(file, List.of());
    }

    /** 仅对非所有者的分享取授权历史。大范围筛选用关联查询，避免生成数万个占位符。 */
    public Map<UUID,List<ShareInterval>> histories(Set<UUID> files, UUID creator) {
        if (files.isEmpty()) return Map.of();
        boolean bounded = files.size() <= 100;
        String where = bounded ? " AND file_id IN (:files)" : """
                 AND EXISTS (SELECT 1 FROM file_shares s WHERE s.creator_id=:creator AND s.file_id=file_acl.file_id)
                """;
        var query = db.sql(INTERVALS + where + " ORDER BY file_id,created_at,id").param("creator", creator.toString());
        if (bounded) query.param("files", files.stream().map(UUID::toString).toList());
        return query.query((row, index) -> Map.entry(UUID.fromString(row.getString("file_id")), new ShareInterval(
                        row.getObject("created_at", LocalDateTime.class), row.getObject("until_at", LocalDateTime.class),
                        row.getBoolean("may_view"), row.getBoolean("may_share"), row.getBoolean("may_download"))))
                .list().stream().collect(Collectors.groupingBy(Map.Entry::getKey,
                        Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }

    /** 按文件和创建人列出尚未撤销、尚未到期的分享。已用完领取额度的分享也可能仍有可用凭证。 */
    public List<ActiveShare> activeShares(UUID file, UUID subject, LocalDateTime now) {
        return db.sql("""
                SELECT id, permission, created_at FROM file_shares
                WHERE file_id = ? AND creator_id = ? AND revoked_at IS NULL AND expires_at > ?
                """).params(file.toString(), subject.toString(), now).query((row, index) ->
                        new ActiveShare(UUID.fromString(row.getString("id")), "DOWNLOAD".equals(row.getString("permission")),
                                row.getObject("created_at", LocalDateTime.class))).list();
    }

    /** 撤权时按申请提交时刻复核，保证同一时刻撤销又补授权时也无法继续办理旧单。 */
    public List<ActiveShare> proposals(UUID file, UUID creator, LocalDateTime now) {
        return db.sql("""
                SELECT id,permission,created_at FROM file_reviews
                WHERE file_id=? AND applicant_id=? AND status='PENDING' AND kind='SHARE' AND expires_at>?
                ORDER BY id FOR UPDATE
                """).params(text(file),text(creator),now).query((r,n) -> new ActiveShare(UUID.fromString(r.getString("id")),
                        "DOWNLOAD".equals(r.getString("permission")),r.getObject("created_at",LocalDateTime.class))).list();
    }

    public void closeProposal(RequestContext call, UUID review, LocalDateTime now) {
        var row=reviews.read(review,true,now).orElseThrow().view();
        reviews.finish(review,"CLOSED",null,"CREATOR_PERMISSION_LOST",null,now);
        reviews.audit(call,"FILE_REVIEW_CLOSED","SUCCESS",row.fileId(),row.versionId(),review,row.applicant().id(),
                null,"CREATOR_PERMISSION_LOST",now);
    }

    /**
     * 手工撤权、岗位失权和使用时识别出的权限中断都在这里终止分享。
     * 只在首次终止时清掉全部领取凭证，和撤销、审计共用事务，回滚后原有资格仍可用。
     */
    public boolean terminate(UUID share, LocalDateTime now) {
        boolean first = db.sql("""
                UPDATE file_shares SET revoked_at = ?, revocation_reason = 'CREATOR_PERMISSION_LOST'
                WHERE id = ? AND revoked_at IS NULL
                """).params(now, share.toString()).update() > 0;
        if (first) shares.invalidateTickets(share, null);
        return first;
    }

    /** 写审计只传业务编号与结构化判定。URL、口令、摘要和访问凭证都不进入此入口。 */
    public void audit(RequestContext call, String action, String outcome, UUID file, UUID share, UUID subject,
                      UUID acl, String reason, Boolean download, LocalDateTime expiry, LocalDateTime now) {
        audit(call, action, outcome, file, share, subject, acl, reason, download, expiry, now, null, null);
    }

    /** 仅在权限通过、已确定处理版本的交付中使用后两列。其他事件及旧记录保留空值。 */
    public void audit(RequestContext call, String action, String outcome, UUID file, UUID share, UUID subject,
                      UUID acl, String reason, Boolean download, LocalDateTime expiry, LocalDateTime now,
                      UUID version, Integer deliveredPage) {
        var sample = DownloadMonitor.tracks(action,outcome) ? downloads.observe(call,file,version) : null;
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, target_id, subject_id,
                    acl_id, share_id, reason_code, source_ip, permissions, expires_at, occurred_at, version_id, preview_page, download_level)
                VALUES (?, ?, 'SHARE', ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSON), ?, ?, ?, ?, ?)
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), action, outcome, text(call.actorId()),
                        text(file), text(subject), text(acl), text(share), reason, call.sourceIp(),
                        download == null ? "[]" : download ? "[\"VIEW\",\"DOWNLOAD\"]" : "[\"VIEW\"]",
                        expiry, sample == null ? now : sample.at(), text(version), deliveredPage,
                        sample == null ? null : sample.level()).update();
    }

    private static String text(UUID id) { return id == null ? null : id.toString(); }
}
