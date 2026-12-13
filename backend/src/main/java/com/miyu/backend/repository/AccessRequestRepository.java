package com.miyu.backend.repository;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.entity.RequestRow;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.RequestView;
import com.miyu.backend.pojo.vo.User;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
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

    public AccessRequestRepository(JdbcClient db) {
        this.db = db;
    }

    private static final String REQUEST_FROM = """
            FROM access_requests r JOIN file_entries f ON f.id = r.file_id JOIN accounts a ON a.id = r.applicant_id
            LEFT JOIN accounts decider ON decider.id = r.decided_by
            LEFT JOIN file_acl acl ON acl.source_access_request_id = r.id
            """;
    private static final String REQUEST_COLUMNS = """
            SELECT r.id, r.file_id, r.applicant_id, a.display_name AS applicant_name, r.requested_view,
                r.requested_download, r.reason, r.status, r.created_at, r.decided_at, r.decision_reason,
                r.decided_by, decider.display_name AS decider_name, acl.id AS acl_id, acl.expires_at, acl.revoked_at,
                CASE WHEN f.state = 'ACTIVE' AND (:review OR f.request_applicant_id = :actor OR f.owner_id = :actor
                    OR EXISTS (SELECT 1 FROM file_acl p WHERE p.file_id = f.id AND p.subject_id = :actor
                        AND p.revoked_at IS NULL AND p.expires_at > UTC_TIMESTAMP(6)
                        AND JSON_CONTAINS(p.permissions, JSON_QUOTE('VIEW')))) THEN f.name ELSE NULL END AS file_name
            """;

    public Optional<String> pending(UUID fileId, UUID caller, boolean view, boolean download) {
        return db.sql("""
                SELECT id FROM access_requests WHERE file_id = ? AND
                    ((? AND pending_applicant_id = ?) OR (? AND pending_download_applicant_id = ?))
                ORDER BY created_at, id LIMIT 1
                """).params(fileId.toString(), view, caller.toString(), download, caller.toString())
                .query(String.class).optional();
    }

    public void insert(UUID request, UUID fileId, UUID caller, boolean view, boolean download, String reason, LocalDateTime observedAt) {
        db.sql("""
                INSERT INTO access_requests (id, file_id, applicant_id, requested_view, requested_download, reason, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).params(request.toString(), fileId.toString(), caller.toString(), view, download, reason, observedAt).update();
    }

    public Optional<RequestRow> findRequest(UUID request) {
        return db.sql("SELECT file_id, applicant_id, requested_view, requested_download, status FROM access_requests WHERE id = ?")
                .param(request.toString()).query((row, index) -> new RequestRow(id(row, "file_id"),
                        id(row, "applicant_id"), row.getBoolean("requested_view"), row.getBoolean("requested_download"),
                        row.getString("status"))).optional();
    }

    public void decide(UUID requestId, String status, UUID admin, LocalDateTime now, String reason) {
        db.sql("""
                UPDATE access_requests SET status = ?, decided_by = ?, decided_at = ?, decision_reason = ? WHERE id = ?
                """).params(status, admin.toString(), now, reason, requestId.toString()).update();
    }

    public RequestView request(UUID actor, UUID request, boolean review) {
        return db.sql(REQUEST_COLUMNS + REQUEST_FROM + "WHERE r.id = :id AND (:review OR r.applicant_id = :actor)")
                .params(Map.of("id", request.toString(), "actor", actor.toString(), "review", review))
                .query(AccessRequestRepository::requestRow).optional().orElseThrow(() -> new FileWorkflowException(404, "NOT_FOUND"));
    }

    public Page<RequestView> requests(UUID actor, boolean review, String status, UUID file, int page, int size) {
        var args = new java.util.HashMap<String, Object>();
        args.put("actor", actor.toString());
        args.put("review", review);
        args.put("status", status);
        args.put("file", file == null ? null : file.toString());
        return paged(db, REQUEST_COLUMNS, REQUEST_FROM + """
                WHERE (:review OR r.applicant_id = :actor) AND (:status IS NULL OR r.status = :status)
                    AND (:file IS NULL OR r.file_id = :file)
                """,
                "r.created_at DESC, r.id", args, page, size, AccessRequestRepository::requestRow);
    }

    private static RequestView requestRow(ResultSet r, int index) throws SQLException {
        var actions = new ArrayList<String>();
        if (r.getBoolean("requested_view")) actions.add("VIEW");
        if (r.getBoolean("requested_download")) actions.add("DOWNLOAD");
        UUID decider = id(r, "decided_by");
        UUID acl = id(r, "acl_id");
        return new RequestView(id(r, "id"), id(r, "file_id"), r.getString("file_name"),
                new User(id(r, "applicant_id"), r.getString("applicant_name")), actions, r.getString("reason"),
                r.getString("status"), instant(r, "created_at"), instant(r, "decided_at"), r.getString("decision_reason"),
                instant(r, "expires_at"), decider == null ? null : new User(decider, r.getString("decider_name")),
                acl, acl == null ? null : status(r));
    }
}
