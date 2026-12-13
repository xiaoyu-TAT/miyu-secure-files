package com.miyu.backend.repository;

import com.miyu.backend.pojo.entity.Grant;
import com.miyu.backend.pojo.entity.RequestRow;
import com.miyu.backend.pojo.vo.AclView;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.id;
import static com.miyu.backend.repository.QuerySupport.status;
import static com.miyu.backend.repository.QuerySupport.instant;

/** 负责审批产生的直接授权、授权历史与撤销记录。分享资格另行判断。 */
@Repository
@Profile("mysql")
public class ApprovalRepository {

    private final JdbcClient db;

    public ApprovalRepository(JdbcClient db) {
        this.db = db;
    }

    public void grant(UUID grant, RequestRow request, UUID admin, UUID requestId, LocalDateTime now, Instant expiry) {
        db.sql("""
                INSERT INTO file_acl (id, file_id, subject_id, granted_by, source_access_request_id, permissions,
                    created_at, expires_at) VALUES (?, ?, ?, ?, ?, CAST(? AS JSON), ?, ?)
                """).params(grant.toString(), request.file().toString(), request.applicant().toString(),
                        admin.toString(), requestId.toString(), permissions(request.view(), request.download()), now,
                        LocalDateTime.ofInstant(expiry, ZoneOffset.UTC)).update();
    }

    /** 撤权只读取目标主体、来源及撤销时间，供幂等判断和审计使用。 */
    public record Target(UUID subject, UUID request, LocalDateTime revokedAt) {}

    public Optional<Target> target(UUID grantId, UUID fileId) {
        return db.sql("""
                SELECT subject_id, source_access_request_id, revoked_at FROM file_acl WHERE id = ? AND file_id = ?
                """).params(grantId.toString(), fileId.toString()).query((row, index) ->
                        new Target(id(row, "subject_id"), id(row, "source_access_request_id"),
                                row.getObject("revoked_at", LocalDateTime.class))).optional();
    }

    public void revoke(UUID grantId, LocalDateTime observedAt) {
        db.sql("UPDATE file_acl SET revoked_at = ? WHERE id = ?").params(observedAt, grantId.toString()).update();
    }

    public List<Grant> grants(UUID file, UUID subject) {
        return db.sql("""
                SELECT id, source_access_request_id, expires_at, revoked_at,
                    JSON_CONTAINS(permissions, JSON_QUOTE('VIEW')) AS may_view,
                    JSON_CONTAINS(permissions, JSON_QUOTE('DOWNLOAD')) AS may_download,
                    JSON_CONTAINS(permissions, JSON_QUOTE('MANAGE_ACL')) AS may_manage
                FROM file_acl WHERE file_id = ? AND subject_id = ? ORDER BY created_at DESC, id ASC
                """).params(file.toString(), subject.toString()).query((row, index) -> new Grant(id(row, "id"),
                        id(row, "source_access_request_id"), row.getBoolean("may_view"), row.getBoolean("may_download"),
                        row.getBoolean("may_manage"), row.getObject("expires_at", LocalDateTime.class),
                        row.getObject("revoked_at", LocalDateTime.class))).list();
    }

    public List<AclView> acl(UUID file) {
        return db.sql("""
                SELECT g.id, g.subject_id, a.display_name, g.permissions, g.source_access_request_id, g.created_at,
                    g.revoked_at, g.expires_at FROM file_acl g JOIN accounts a ON a.id = g.subject_id
                WHERE g.file_id = ? ORDER BY g.created_at DESC, g.id
                """).param(file.toString()).query((r, n) -> new AclView(id(r, "id"), "USER", id(r, "subject_id"),
                r.getString("display_name"), permissions(r.getString("permissions")), "DIRECT", file, false, status(r),
                id(r, "source_access_request_id"), instant(r, "created_at"), instant(r, "revoked_at"), instant(r, "expires_at"))).list();
    }

    private static List<String> permissions(String json) {
        // SQL 仅持久化受支持的结构化权限名，通过白名单提取，避免把自由文本映射为能力。
        return Arrays.stream(new String[]{"VIEW", "DOWNLOAD", "UPLOAD", "EDIT", "SHARE", "DELETE", "MANAGE_ACL"})
                .filter(action -> json.contains("\"" + action + "\"")).toList();
    }

    private static String permissions(boolean view, boolean download) {
        if (!view) return "[\"DOWNLOAD\"]";
        return download ? "[\"VIEW\",\"DOWNLOAD\"]" : "[\"VIEW\"]";
    }
}
