package com.miyu.backend.repository;

import com.miyu.backend.pojo.entity.Grant;
import com.miyu.backend.pojo.entity.RequestRow;
import com.miyu.backend.pojo.vo.AclView;
import com.miyu.backend.pojo.vo.User;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import com.miyu.backend.utils.BusinessTime;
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

    private final BusinessTime time;

    public ApprovalRepository(JdbcClient db, BusinessTime time) {
        this.time = time;
        this.db = db;
    }

    /** 以原申请的文件、申请人和动作生成直接 ACL。关联审批人和申请单编号，按 UTC 保存截止时间。 */
    public void grant(UUID grant, RequestRow request, UUID admin, UUID requestId, LocalDateTime now, Instant expiry) {
        db.sql("""
                INSERT INTO file_acl (id, file_id, subject_id, granted_by, source_access_request_id, permissions,
                    created_at, expires_at) VALUES (?, ?, ?, ?, ?, CAST(? AS JSON), ?, ?)
                """).params(grant.toString(), request.file().toString(), request.applicant().toString(),
                        admin.toString(), QuerySupport.text(requestId), permissions(request.view(), request.download()), now,
                        LocalDateTime.ofInstant(expiry, ZoneOffset.UTC)).update();
    }

    /** 撤权只读取目标主体、来源及撤销时间，供幂等判断和审计使用。 */
    public record Target(
            UUID subject,            // 这条授权所授予的账号编号
            UUID request,            // 产生该授权的申请单编号，可能为空
            LocalDateTime revokedAt  // 首次撤权的时间，空值表示尚未撤销
    ) {}

    /** 同时匹配授权编号和文件编号，防止把某个文件的管理权用于撤销另一份文件的授权。 */
    public Optional<Target> target(UUID grantId, UUID fileId) {
        return db.sql("""
                SELECT subject_id, source_access_request_id, revoked_at FROM file_acl WHERE id = ? AND file_id = ?
                """).params(grantId.toString(), fileId.toString()).query((row, index) ->
                        new Target(id(row, "subject_id"), id(row, "source_access_request_id"),
                                row.getObject("revoked_at", LocalDateTime.class))).optional();
    }

    /** 在业务层已确认尚未撤销后记录撤权时刻，保留授权行以便后续追溯。 */
    public void revoke(UUID grantId, LocalDateTime observedAt) {
        db.sql("UPDATE file_acl SET revoked_at = ? WHERE id = ?").params(observedAt, grantId.toString()).update();
    }

    /** 按创建时间倒序返回该账号在文件上的全部直接授权，包含失效记录，以便区分撤销、到期和从未授权。 */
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

    /** 管理页按文件查看授权历史，联表取得被授权人姓名，并计算每条授权的当前状态。 */
    public List<AclView> acl(UUID file) {
        return acl(file, null, time.now());
    }

    /** 省略成员时列出整份授权历史。指定成员时在数据库中只取这一人仍有效的记录。 */
    public List<AclView> acl(UUID file, UUID activeSubject, LocalDateTime observedAt) {
        String sql = """
                SELECT g.id, g.subject_id, a.display_name, a.member_number, g.granted_by,
                    b.display_name AS grantor, b.member_number AS grantor_number, g.permissions, g.source_access_request_id, g.created_at,
                    g.revoked_at, g.expires_at FROM file_acl g JOIN accounts a ON a.id = g.subject_id
                JOIN accounts b ON b.id = g.granted_by
                WHERE g.file_id = :file
                """;
        if (activeSubject != null) sql += " AND g.subject_id=:subject AND g.revoked_at IS NULL AND g.expires_at>:now";
        var query = db.sql(sql + " ORDER BY g.created_at DESC, g.id").param("file", file.toString());
        if (activeSubject != null) query.param("subject", activeSubject.toString()).param("now", observedAt);
        return query.query((r, n) -> new AclView(id(r, "id"), "USER", id(r, "subject_id"),
                User.code(r.getLong("member_number")), new User(id(r, "granted_by"), r.getString("grantor"),
                        User.code(r.getLong("grantor_number"))), r.getString("display_name"), permissions(r.getString("permissions")), "DIRECT", file, false, status(r, observedAt),
                id(r, "source_access_request_id"), instant(r, "created_at"), instant(r, "revoked_at"), instant(r, "expires_at"))).list();
    }

    private static List<String> permissions(String json) {
        // SQL 仅持久化受支持的结构化权限名，通过白名单提取，避免把自由文本映射为能力。
        return Arrays.stream(new String[]{"VIEW", "DOWNLOAD", "UPLOAD", "EDIT", "SHARE", "DELETE", "MANAGE_ACL"})
                .filter(action -> json.contains("\"" + action + "\"")).toList();
    }

    /** 将审批通过的动作编码为数据库中的权限数组。仅申请下载时不额外补授查看权。 */
    private static String permissions(boolean view, boolean download) {
        if (!view) return "[\"DOWNLOAD\"]";
        return download ? "[\"VIEW\",\"DOWNLOAD\"]" : "[\"VIEW\"]";
    }
}
