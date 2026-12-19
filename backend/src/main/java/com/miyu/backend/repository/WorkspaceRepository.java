package com.miyu.backend.repository;

import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.pojo.vo.Dashboard.Notice;
import java.util.List;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.*;

/**
 * 个人目录结构和每位成员的使用记录。修改结构前由业务层持有所有者锁。
 * 同一文件的正文交付与收藏分别更新自己的列，不能覆盖另一操作。
 */
@Repository
@Profile("mysql")
public class WorkspaceRepository {
    private final JdbcClient db;
    public WorkspaceRepository(JdbcClient db) { this.db = db; }

    /** 分组投影不含成员和文件元信息。代码限定在密级或申请状态的数据库枚举中。 */
    public record Group(String key, long count) {}

    /** 按直接查看权判断，每个有效文件仅计一次。重复授权及独立下载权均不能扩大查看统计。 */
    public java.util.List<Group> fileCounts(UUID actor, LocalDateTime observed) {
        return db.sql("""
                SELECT f.security_level, COUNT(*) FROM file_entries f
                WHERE f.state='ACTIVE' AND f.kind='FILE' AND (f.owner_id=? OR EXISTS (
                    SELECT 1 FROM file_acl g WHERE g.file_id=f.id AND g.subject_id=?
                      AND g.revoked_at IS NULL AND g.expires_at>?
                      AND JSON_CONTAINS(g.permissions,JSON_QUOTE('VIEW'))))
                GROUP BY f.security_level
                """).params(text(actor), text(actor), observed)
                .query((r, n) -> new Group(r.getString(1), r.getLong(2))).list();
    }

    /** 已在服务层核对审批权限。本人范围只取当前账号，全部状态均沿用申请本身的结果。 */
    public java.util.List<Group> requestCounts(UUID actor, boolean review) {
        return db.sql("""
                SELECT status, COUNT(*) FROM access_requests WHERE (? OR applicant_id=?) GROUP BY status
                """).params(review, text(actor)).query((r, n) -> new Group(r.getString(1), r.getLong(2))).list();
    }

    /** 待办只计算自己有资格处理的申请，跨岗位账号也不能把自己的申请当作可批事项。 */
    public long pendingReviews(UUID actor) {
        return db.sql("SELECT COUNT(*) FROM access_requests WHERE status='PENDING' AND applicant_id<>?")
                .param(text(actor)).query(Long.class).single();
    }

    public record Notices(long total, List<Notice> items) {}

    // 用有效直接授权合并每种动作的最晚截止。邀请不会写入此表，也不能延长直接授权。
    private static final String RIGHTS = """
            WITH active_acl AS (
                SELECT file_id, source_access_request_id, created_at, expires_at, permissions
                FROM file_acl WHERE subject_id=:actor AND revoked_at IS NULL AND expires_at>:observed
            ), rights_by_file AS (
                SELECT file_id,
                    MAX(CASE WHEN JSON_CONTAINS(permissions, JSON_QUOTE('VIEW')) THEN expires_at END) AS view_end,
                    MAX(CASE WHEN JSON_CONTAINS(permissions, JSON_QUOTE('DOWNLOAD')) THEN expires_at END) AS download_end
                FROM active_acl GROUP BY file_id
            )
            """;

    /** 下载还要求查看。查看先到期会使两种动作同时失效，孤立的下载授权不产生任何提醒。 */
    public Notices expiring(UUID actor, LocalDateTime now, boolean detail) {
        return notices(RIGHTS + """
                , visible AS (
                    SELECT a.file_id, NULL AS request_id,
                        CASE WHEN a.download_end IS NULL THEN 'VIEW_ENDING'
                             WHEN a.download_end<a.view_end THEN 'DOWNLOAD_ENDING'
                             ELSE 'BOTH_ENDING' END AS kind,
                        LEAST(a.view_end, COALESCE(a.download_end,a.view_end)) AS at_time
                    FROM rights_by_file a
                    WHERE a.view_end IS NOT NULL
                )
                """, " AND v.at_time<=:boundary", actor, now, now.plusHours(72), detail, true);
    }

    /**
     * 先选每个文件最新的结果，再检查该来源。若先过滤失效的授权，撤权就可能把上一次驳回重新显示为最新进展。
     * 驳回本身没有授权，只有仍为指定申请人或另有查看权才能接收带名称的提示。
     */
    public Notices updates(UUID actor, LocalDateTime now, boolean detail) {
        return notices(RIGHTS + """
                , outcomes AS (
                    SELECT a.file_id, a.source_access_request_id AS request_id,
                           CASE WHEN a.source_access_request_id IS NULL THEN 'GRANTED' ELSE 'APPROVED' END AS kind,
                           a.created_at AS at_time,
                           (a.revoked_at IS NULL AND a.expires_at>:observed AND g.view_end IS NOT NULL) AS can_show
                    FROM file_acl a LEFT JOIN rights_by_file g ON g.file_id=a.file_id
                    WHERE a.subject_id=:actor AND a.created_at BETWEEN :boundary AND :observed
                    UNION ALL
                    SELECT r.file_id, r.id, 'REJECTED', r.decided_at,
                           (f.request_applicant_id=:actor OR g.view_end IS NOT NULL)
                    FROM access_requests r JOIN file_entries f ON f.id=r.file_id
                    LEFT JOIN rights_by_file g ON g.file_id=r.file_id
                    WHERE r.applicant_id=:actor AND r.status='REJECTED'
                      AND r.decided_at BETWEEN :boundary AND :observed
                ), visible AS (
                    SELECT o.*, ROW_NUMBER() OVER (
                        PARTITION BY file_id ORDER BY at_time DESC, request_id DESC
                    ) AS position_no FROM outcomes o
                )
                """, " AND v.position_no=1 AND v.can_show", actor, now, now.minusDays(7), detail, false);
    }

    /** 摘要查询不取文件名。明细用窗口总数后再限制行数，避免先分页再计算导致漏报。 */
    private Notices notices(String query, String condition, UUID actor, LocalDateTime now, LocalDateTime boundary,
                            boolean detail, boolean ascending) {
        String from = """
                 FROM visible v JOIN file_entries f ON f.id=v.file_id
                 WHERE f.state='ACTIVE' AND f.kind='FILE' AND f.owner_id<>:actor
                """ + condition;
        var args = java.util.Map.<String,Object>of("actor", text(actor), "observed", now, "boundary", boundary);
        if (!detail) {
            long count = db.sql(query + " SELECT COUNT(*) " + from).params(args).query(Long.class).single();
            return new Notices(count, List.of());
        }
        record Row(long total, Notice item) {}
        var rows = db.sql(query + """
                 SELECT COUNT(*) OVER () AS total, v.file_id, f.name, v.kind, v.request_id, v.at_time
                """ + from + " ORDER BY v.at_time " + (ascending ? "ASC" : "DESC") + ", v.file_id LIMIT 5")
                .params(args).query((r, n) -> new Row(r.getLong("total"), new Notice(r.getString("kind"), id(r,"file_id"),
                        r.getString("name"), id(r,"request_id"), instant(r,"at_time")))).list();
        return new Notices(rows.isEmpty() ? 0L : rows.getFirst().total(), rows.stream().map(Row::item).toList());
    }

    /** 条目结构快照，无原文和文件存储位置。 */
    public record Entry(UUID id, UUID parent, String name, String kind, String level, UUID version, Instant updated) {
        public boolean folder() { return "FOLDER".equals(kind); }
    }

    /** 只在本人空间内查找。根目录由空编号表示，不能作为普通条目修改。 */
    public Optional<Entry> owned(UUID owner, UUID id, boolean trash, boolean lock) {
        return db.sql("""
                SELECT id,parent_id,name,kind,security_level,current_version_id,updated_at FROM file_entries
                WHERE id=? AND owner_id=? AND state=?
                """ + (lock ? " FOR UPDATE" : "")).params(text(id), text(owner), trash ? "TRASHED" : "ACTIVE")
                .query((r, n) -> new Entry(id(r, "id"), id(r, "parent_id"), r.getString("name"), r.getString("kind"),
                        r.getString("security_level"), id(r, "current_version_id"), instant(r, "updated_at"))).optional();
    }

    /** 新建目录不产生内容版本，也绝不复制相邻或上级对象的 ACL。 */
    public void folder(UUID id, Account owner, UUID parent, String name, String level, LocalDateTime now) {
        db.sql("""
                INSERT INTO file_entries(id,owner_id,department_id,parent_id,name,kind,security_level,created_at,updated_at)
                VALUES (?,?,?,?,?,'FOLDER',?,?,?)
                """).params(text(id), text(owner.id()), text(owner.department()), text(parent), name, level, now, now).update();
    }

    public void update(UUID id, UUID parent, String name, LocalDateTime now) {
        db.sql("UPDATE file_entries SET parent_id=?, name=?, updated_at=? WHERE id=?")
                .params(text(parent), name, now, text(id)).update();
    }

    /** 文件和目录均可收藏。重复设置同一值不会产生额外记录。 */
    public void favorite(UUID actor, UUID file, boolean value) {
        db.sql("""
                INSERT INTO personal_file_activity(account_id,file_id,favorite) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE favorite=?
                """).params(text(actor), text(file), value, value).update();
    }

    /** 只在实际交付成功后写入。详情、邀请、知识库和失败尝试不构成直接访问记录。 */
    public void visited(UUID actor, UUID file, LocalDateTime now) {
        db.sql("""
                INSERT INTO personal_file_activity(account_id,file_id,accessed_at) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE accessed_at=?
                """).params(text(actor), text(file), now, now).update();
    }
}
