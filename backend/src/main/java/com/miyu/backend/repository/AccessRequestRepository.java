package com.miyu.backend.repository;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.entity.RequestRow;
import com.miyu.backend.pojo.entity.FileRow;
import com.miyu.backend.pojo.dto.ReviewFilter;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.RequestView;
import com.miyu.backend.pojo.vo.User;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Map;
import com.miyu.backend.storage.UploadPolicy;
import java.util.Optional;
import java.util.UUID;
import com.miyu.backend.utils.BusinessTime;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.paged;
import static com.miyu.backend.repository.QuerySupport.id;
import static com.miyu.backend.repository.QuerySupport.status;
import static com.miyu.backend.repository.QuerySupport.instant;

/** 访问申请的写入、状态变更与工作台投影。待审去重按查看和下载分别判断。 */
@Repository
@Profile("mysql")
public class AccessRequestRepository {

    private final JdbcClient db;

    private final BusinessTime time;

    public AccessRequestRepository(JdbcClient db, BusinessTime time) {
        this.time = time;
        this.db = db;
    }

    // 申请单始终保留。审批人和授权记录按需关联，不能因尚未审批或审批未通过而丢失申请行。
    private static final String REQUEST_FROM = """
            FROM access_requests r JOIN file_entries f ON f.id = r.file_id JOIN accounts a ON a.id = r.applicant_id
            LEFT JOIN file_versions v ON v.id = f.current_version_id AND v.file_id = f.id
            LEFT JOIN accounts decider ON decider.id = r.decided_by
            LEFT JOIN file_acl acl ON acl.source_access_request_id = r.id
            """;
    // 能查看申请历史不等于能看到当前文件名。文件状态或账号可见范围已变化时，查询可单独隐藏名称。
    private static final String REQUEST_COLUMNS = """
            SELECT r.id, r.file_id, r.applicant_id, a.display_name AS applicant_name, a.member_number, r.requested_view,
                v.media_type,
                CASE WHEN r.status='PENDING' THEN (SELECT MAX(g.expires_at) FROM file_acl g
                    WHERE g.file_id=r.file_id AND g.subject_id=r.applicant_id AND g.revoked_at IS NULL
                    AND g.expires_at>:observedAt AND JSON_CONTAINS(g.permissions, JSON_QUOTE('VIEW'))) END AS view_until,
                CASE WHEN r.status='PENDING' THEN (SELECT MAX(g.expires_at) FROM file_acl g
                    WHERE g.file_id=r.file_id AND g.subject_id=r.applicant_id AND g.revoked_at IS NULL
                    AND g.expires_at>:observedAt AND JSON_CONTAINS(g.permissions, JSON_QUOTE('DOWNLOAD'))) END AS download_until,
                JSON_CONTAINS(acl.permissions, JSON_QUOTE('VIEW')) AS granted_view,
                JSON_CONTAINS(acl.permissions, JSON_QUOTE('DOWNLOAD')) AS granted_download,
                r.requested_download, r.reason, r.status, r.created_at, r.decided_at, r.decision_reason,
                r.decided_by, decider.display_name AS decider_name, acl.id AS acl_id, acl.expires_at, acl.revoked_at,
                CASE WHEN f.state = 'ACTIVE' AND (f.retention_until IS NULL OR f.retention_until>:observedAt) AND (:review OR f.request_applicant_id = :actor OR f.owner_id = :actor
                    OR EXISTS (SELECT 1 FROM file_acl p WHERE p.file_id = f.id AND p.subject_id = :actor
                        AND p.revoked_at IS NULL AND p.expires_at > :observedAt
                        AND JSON_CONTAINS(p.permissions, JSON_QUOTE('VIEW')))) THEN f.name ELSE NULL END AS file_name
            """;

    /** 按文件和申请人查询仍待审批的重叠动作，返回最早冲突的申请单编号。两个动作只要有一项重叠就算冲突。 */
    public Optional<String> pending(UUID fileId, UUID caller, boolean view, boolean download) {
        return db.sql("""
                SELECT id FROM access_requests WHERE file_id = ? AND
                    ((? AND pending_applicant_id = ?) OR (? AND pending_download_applicant_id = ?))
                ORDER BY created_at, id LIMIT 1
                """).params(fileId.toString(), view, caller.toString(), download, caller.toString())
                .query(String.class).optional();
    }

    /** 写入申请人、文件、所需动作、理由和创建时间。初始状态由表默认值设为待审。 */
    public void insert(UUID request, UUID fileId, UUID caller, boolean view, boolean download, String reason, LocalDateTime observedAt) {
        db.sql("""
                INSERT INTO access_requests (id, file_id, applicant_id, requested_view, requested_download, reason, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).params(request.toString(), fileId.toString(), caller.toString(), view, download, reason, observedAt).update();
    }

    /**
     * 首次提交或管理员直接开通查看权时，使用原文件锁结束指定给本人的交接。
     * 同文件的其他成员、独立邀请或后续的重新申请不能消费它，也不改排序依赖的更新时间。
     * 持锁快照与实际更新不一致是内部错误，必须连同申请或授权整笔回滚。
     */
    public void finishNotice(FileRow file, UUID applicant) {
        if (!file.noticePending() || !applicant.equals(file.applicant())) return;
        int affected = db.sql("""
                UPDATE file_entries SET request_notice_pending=FALSE
                WHERE id=? AND current_version_id=? AND request_applicant_id=? AND request_notice_pending=TRUE
                """).params(file.info().id().toString(), file.info().versionId().toString(), applicant.toString()).update();
        if (affected != 1) throw new IllegalStateException("交接状态与文件锁内记录不一致");
    }

    /** 按申请单编号读取审批需要的文件、申请人、动作及当前状态，找不到时返回空结果。 */
    public Optional<RequestRow> findRequest(UUID request) {
        return db.sql("SELECT file_id, applicant_id, requested_view, requested_download, status FROM access_requests WHERE id = ?")
                .param(request.toString()).query((row, index) -> new RequestRow(id(row, "file_id"),
                        id(row, "applicant_id"), row.getBoolean("requested_view"), row.getBoolean("requested_download"),
                        row.getString("status"))).optional();
    }

    /** 持有文件锁时查仍受影响的待审单。手工授权只处理目标人，换版和回收则处理该文件全部待审。 */
    public record Pending(UUID id, UUID applicant, boolean view, boolean download) {}
    public java.util.List<Pending> pendingFor(UUID file, UUID subject) {
        return db.sql("""
                SELECT id, applicant_id, requested_view, requested_download FROM access_requests
                WHERE file_id = ? AND status = 'PENDING' AND (? IS NULL OR applicant_id = ?)
                """).params(file.toString(), QuerySupport.text(subject), QuerySupport.text(subject))
                .query((row, n) -> new Pending(id(row, "id"), id(row, "applicant_id"),
                        row.getBoolean("requested_view"), row.getBoolean("requested_download"))).list();
    }

    /** 只处理尚未批复的行，避免审批决定、撤回和业务关闭相互覆盖。 */
    public boolean finish(UUID id, boolean withdrawn, String reason, LocalDateTime now) {
        return db.sql("""
                UPDATE access_requests SET status = ?, decided_at = ?, decision_reason = ?
                WHERE id = ? AND status = 'PENDING'
                """).params(withdrawn ? "WITHDRAWN" : "CLOSED", now, reason, id.toString()).update() == 1;
    }

    /** 在审批服务持有文件锁且已确认待审状态后，写入决定、审批人、时间和意见。 */
    public void decide(UUID requestId, String status, UUID admin, LocalDateTime now, String reason) {
        db.sql("""
                UPDATE access_requests SET status = ?, decided_by = ?, decided_at = ?, decision_reason = ? WHERE id = ?
                """).params(status, admin.toString(), now, reason, requestId.toString()).update();
    }

    /** 按申请单编号回读详情。未进入审批视角时只允许读取本人记录，范围外和不存在统一返回 404。 */
    public RequestView request(UUID actor, UUID request, boolean review) {
        var now = time.now();
        return db.sql(REQUEST_COLUMNS + REQUEST_FROM + "WHERE r.id = :id AND (:review OR r.applicant_id = :actor)")
                .params(Map.of("observedAt", now, "id", request.toString(), "actor", actor.toString(), "review", review))
                .query((r, n) -> requestRow(r, now)).optional().orElseThrow(() -> new FileWorkflowException(404, "NOT_FOUND"));
    }

    /** 按相同快照和同一时刻计算匹配数、分页明细与当前授权状态。排序仅使用固定片段。 */
    public Page<RequestView> requests(UUID actor, boolean review, String status, UUID file,
            ReviewFilter filter, int page, int size) {
        var args = new java.util.HashMap<String, Object>();
        var now = time.now();
        args.put("observedAt", now);
        args.put("actor", actor.toString());
        args.put("review", review);
        args.put("status", status);
        args.put("file", file == null ? null : file.toString());
        var where = new StringBuilder(REQUEST_FROM).append("""
                WHERE (:review OR r.applicant_id = :actor) AND (:status IS NULL OR r.status = :status)
                    AND (:file IS NULL OR r.file_id = :file)
                    AND (r.status<>'PENDING' OR f.retention_until IS NULL OR f.retention_until>:observedAt)
                """);
        if (review && !filter.query().isEmpty()) {
            // 搜索使用字面包含匹配。回收后明细不显示的旧文件名，也不能用来推测搜索结果。
            // 成员号最少六位。长度超过六位时 LPAD 不可截断，必须与 User.code 的结果一致。
            where.append("""
                    AND (LOCATE(:term, a.display_name)>0
                      OR LOCATE(:term, CONCAT('M', LPAD(a.member_number, GREATEST(6, CHAR_LENGTH(a.member_number)), '0')))>0
                      OR (f.state='ACTIVE' AND (f.retention_until IS NULL OR f.retention_until>:observedAt) AND LOCATE(:term, f.name)>0)
                      OR CAST(r.id AS CHAR CHARACTER SET utf8mb4) = :term)
                    """);
            args.put("term", filter.query());
        }
        if (review && filter.action() != null) {
            where.append(" AND r.requested_view=:view AND r.requested_download=:download");
            args.put("view", !"DOWNLOAD".equals(filter.action()));
            args.put("download", !"VIEW".equals(filter.action()));
        }
        if (review && filter.waitingHours() != null) {
            where.append(" AND r.created_at<=:waitingSince");
            args.put("waitingSince", now.minusHours(filter.waitingHours()));
        }
        if (review && filter.expiresWithinDays() != null) {
            where.append(" AND acl.revoked_at IS NULL AND acl.expires_at>:observedAt AND acl.expires_at<=:through");
            args.put("through", now.plusDays(filter.expiresWithinDays()));
        }
        String order = review && "OLDEST".equals(filter.sort()) ? "r.created_at, r.id" : "r.created_at DESC, r.id";
        return paged(db, REQUEST_COLUMNS, where.toString(), order, args, page, size, (r, n) -> requestRow(r, now));
    }

    /** 将两个动作标志还原为权限列表。待审时没有审批人，驳回时没有授权，相关字段保留为空。 */
    private static RequestView requestRow(ResultSet r, LocalDateTime now) throws SQLException {
        var actions = new ArrayList<String>();
        if (r.getBoolean("requested_view")) actions.add("VIEW");
        if (r.getBoolean("requested_download")) actions.add("DOWNLOAD");
        UUID decider = id(r, "decided_by");
        UUID acl = id(r, "acl_id");
        var covered = new ArrayList<String>();
        var view = instant(r, "view_until");
        var download = instant(r, "download_until");
        if (view != null) covered.add("VIEW");
        if (download != null) covered.add("DOWNLOAD");
        // 审批历史保留当时实际新增的动作。即使该授权已撤销，也不能用当前覆盖情况反推。
        var granted = new ArrayList<String>();
        if (r.getBoolean("granted_view")) granted.add("VIEW");
        if (r.getBoolean("granted_download")) granted.add("DOWNLOAD");
        var proposed = "PENDING".equals(r.getString("status"))
                ? actions.stream().filter(action -> !covered.contains(action)).toList()
                : java.util.List.<String>of();
        return new RequestView(id(r, "id"), id(r, "file_id"), r.getString("file_name"),
                new User(id(r, "applicant_id"), r.getString("applicant_name"), User.code(r.getLong("member_number"))), actions, r.getString("reason"),
                r.getString("status"), instant(r, "created_at"), instant(r, "decided_at"), r.getString("decision_reason"),
                instant(r, "expires_at"), decider == null ? null : new User(decider, r.getString("decider_name")),
                acl, r.getString("file_name") == null ? null : UploadPolicy.canPreview(r.getString("media_type")),
                view == null && actions.contains("VIEW") ? download : null, covered, proposed, granted, acl == null ? null : status(r, now));
    }
}
