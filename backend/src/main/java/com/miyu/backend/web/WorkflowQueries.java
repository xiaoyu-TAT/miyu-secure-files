package com.miyu.backend.web;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

import com.miyu.backend.files.FileWorkflowException;
import com.miyu.backend.files.UploadPolicy;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 工作台只读投影。权限和分页在查询层应用，浏览器不接收权限范围外的文件或申请。 */
@Repository
@Profile("mysql & https")
class WorkflowQueries {

    record User(UUID id, String name) {}
    record Page<T>(List<T> items, int page, int size, long total) {}
    record FileView(UUID id, UUID parentId, String name, String kind, Long sizeBytes, String mediaType,
                    UUID departmentId, String departmentName, User owner, String securityLevel, boolean encrypted,
                    UUID currentVersionId, boolean favorite, List<String> permissions, Instant createdAt, Instant updatedAt,
                    String sha256, String integrityStatus, boolean previewAvailable, UUID requestApplicantId) {}
    record RequestView(UUID id, UUID fileId, String fileName, User applicant, List<String> permissions, String reason,
                       String status, Instant createdAt, Instant decidedAt, String decisionReason, Instant expiresAt,
                       User decidedBy, UUID aclId, String grantStatus) {}
    record AclView(UUID id, String subjectType, UUID subjectId, String subjectName, List<String> permissions,
                   String source, UUID sourceFileId, boolean inheritable, String status, UUID accessRequestId,
                   Instant createdAt, Instant revokedAt, Instant expiresAt) {}
    record AuditView(UUID id, String category, String action, String actorName, String targetName, String sourceIp,
                     Instant occurredAt, String outcome, String risk, UUID requestId, String detail, UUID actorId,
                     UUID targetId, UUID accessRequestId, UUID aclId, UUID shareId, UUID subjectId, String reasonCode,
                     List<String> permissions, Instant expiresAt, String classificationStatus,
                     String confirmedSecurityLevel, UUID classificationRequestId, String knowledgeScope,
                     List<AuditKnowledgeSource> knowledgeSources, String policyRoleId, Long policyVersion, List<String> policyMenus) {}
    record AuditKnowledgeSource(UUID fileId, UUID versionId) {}
    record AuditDay(LocalDate date, long success, long denied, long failure) {}
    record AuditSummary(long todayOperations, long activeActors, long blockedOperations,
                        String timeZone, LocalDate from, LocalDate through, List<AuditDay> days) {}
    static final ZoneId AUDIT_ZONE = ZoneId.of("Asia/Shanghai");
    private static final JsonMapper AUDIT_JSON = JsonMapper.builder().build();

    private static final String FILE_FROM = """
            FROM file_entries f JOIN accounts o ON o.id = f.owner_id JOIN departments d ON d.id = f.department_id
            LEFT JOIN file_versions v ON v.id = f.current_version_id
            LEFT JOIN (SELECT file_id,
                MAX(JSON_CONTAINS(permissions, JSON_QUOTE('VIEW'))) AS may_view,
                MAX(JSON_CONTAINS(permissions, JSON_QUOTE('DOWNLOAD'))) AS may_download,
                MAX(JSON_CONTAINS(permissions, JSON_QUOTE('SHARE'))) AS may_share,
                MAX(JSON_CONTAINS(permissions, JSON_QUOTE('MANAGE_ACL'))) AS may_manage
                FROM file_acl WHERE subject_id = :actor AND revoked_at IS NULL AND expires_at > UTC_TIMESTAMP(6)
                GROUP BY file_id) access ON access.file_id = f.id
            """;
    private static final String FILE_COLUMNS = """
            SELECT f.id, f.parent_id, f.name, f.kind, v.size_bytes, v.media_type, f.department_id, d.name AS department,
                f.owner_id, o.display_name AS owner_name, f.security_level, v.cipher_nonce IS NOT NULL AS encrypted,
                f.current_version_id, f.created_at, f.updated_at, LOWER(HEX(v.sha256)) AS sha256, v.integrity_status,
                CASE WHEN f.owner_id = :actor THEN f.request_applicant_id ELSE NULL END AS request_applicant_id,
                f.owner_id = :actor AS owned, access.may_view, access.may_download, access.may_manage, access.may_share
            """;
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

    private final JdbcClient db;

    WorkflowQueries(JdbcClient db) { this.db = db; }

    List<User> people(UUID actor, String search, boolean applicants) {
        return db.sql("""
                SELECT a.id, a.display_name FROM accounts a WHERE a.status = 'ACTIVE' AND a.id <> ?
                    AND EXISTS (SELECT 1 FROM account_roles r JOIN role_permissions p ON p.role_id = r.role_id
                        WHERE r.account_id = a.id AND p.permission_code = 'MANAGE_FILES')
                    AND (NOT ? OR EXISTS (SELECT 1 FROM account_roles r JOIN role_permissions p ON p.role_id = r.role_id
                        WHERE r.account_id = a.id AND p.permission_code = 'REQUEST_ACCESS'))
                    AND (LOCATE(?, a.display_name) > 0 OR LOCATE(?, a.email) > 0)
                ORDER BY a.display_name, a.id LIMIT 20
                """).params(actor.toString(), applicants, search, search).query((r, n) -> new User(id(r, "id"), r.getString("display_name"))).list();
    }

    FileView file(UUID actor, UUID file) {
        return db.sql(FILE_COLUMNS + FILE_FROM + " WHERE f.id = :file AND f.state = 'ACTIVE' "
                        + "AND (f.owner_id = :actor OR access.may_view = 1)")
                .param("actor", actor.toString()).param("file", file.toString()).query(WorkflowQueries::fileRow)
                .optional().orElseThrow(() -> new FileWorkflowException(404, "NOT_FOUND"));
    }

    Page<FileView> files(UUID actor, String search, String scope, UUID parent, UUID department, String kind,
                         String mediaType, String securityLevel, String sort, int page, int size) {
        String sortSql = switch (sort) {
            case "UPDATED_DESC", "ACCESSED_DESC" -> "f.updated_at DESC";
            case "NAME_ASC" -> "f.name";
            case "SIZE_DESC" -> "v.size_bytes DESC";
            default -> throw new FileWorkflowException(400, "INVALID_INPUT");
        };
        String scopeSql = switch (scope) {
            case "ALL" -> "";
            case "MINE" -> " AND f.owner_id = :actor";
            case "SHARED" -> " AND f.owner_id <> :actor";
            case "DEPARTMENT" -> " AND f.department_id = (SELECT department_id FROM accounts WHERE id = :actor)";
            case "FAVORITES", "RECENT" -> " AND 1 = 0";
            default -> throw new FileWorkflowException(400, "INVALID_INPUT");
        };
        String where = """
                WHERE f.state = 'ACTIVE' AND (f.owner_id = :actor OR access.may_view = 1)
                  AND (:search = '' OR LOCATE(:search, f.name) > 0 OR LOCATE(:search, o.display_name) > 0)
                  AND (:parent IS NULL OR f.parent_id = :parent) AND (:department IS NULL OR f.department_id = :department)
                  AND (:kind IS NULL OR f.kind = :kind) AND (:media IS NULL OR v.media_type = :media)
                  AND (:security IS NULL OR f.security_level = :security)
                """ + scopeSql;
        var args = new java.util.HashMap<String, Object>();
        args.put("actor", actor.toString());
        args.put("search", search);
        args.put("parent", parent == null ? null : parent.toString());
        args.put("department", department == null ? null : department.toString());
        args.put("kind", kind);
        args.put("media", mediaType);
        args.put("security", securityLevel);
        return paged(FILE_COLUMNS, FILE_FROM + where, sortSql + ", f.id", args, page, size, WorkflowQueries::fileRow);
    }

    RequestView request(UUID actor, UUID request, boolean review) {
        return db.sql(REQUEST_COLUMNS + REQUEST_FROM + "WHERE r.id = :id AND (:review OR r.applicant_id = :actor)")
                .params(Map.of("id", request.toString(), "actor", actor.toString(), "review", review))
                .query(WorkflowQueries::requestRow).optional().orElseThrow(() -> new FileWorkflowException(404, "NOT_FOUND"));
    }

    Page<RequestView> requests(UUID actor, boolean review, String status, UUID file, int page, int size) {
        var args = new java.util.HashMap<String, Object>();
        args.put("actor", actor.toString());
        args.put("review", review);
        args.put("status", status);
        args.put("file", file == null ? null : file.toString());
        return paged(REQUEST_COLUMNS, REQUEST_FROM + """
                WHERE (:review OR r.applicant_id = :actor) AND (:status IS NULL OR r.status = :status)
                    AND (:file IS NULL OR r.file_id = :file)
                """,
                "r.created_at DESC, r.id", args, page, size, WorkflowQueries::requestRow);
    }

    List<AclView> acl(UUID file) {
        return db.sql("""
                SELECT g.id, g.subject_id, a.display_name, g.permissions, g.source_access_request_id, g.created_at,
                    g.revoked_at, g.expires_at FROM file_acl g JOIN accounts a ON a.id = g.subject_id
                WHERE g.file_id = ? ORDER BY g.created_at DESC, g.id
                """).param(file.toString()).query((r, n) -> new AclView(id(r, "id"), "USER", id(r, "subject_id"),
                r.getString("display_name"), permissions(r.getString("permissions")), "DIRECT", file, false, status(r),
                id(r, "source_access_request_id"), instant(r, "created_at"), instant(r, "revoked_at"), instant(r, "expires_at"))).list();
    }

    /**
     * 统计结束日及前六个上海自然日。存储是 UTC 的 DATETIME，用半开区间以便使用时间索引，
     * 再以当地日期聚合；无活动日也返回，保证图表和无障碍表格使用相同的七个点。
     */
    AuditSummary auditSummary(LocalDate through) {
        LocalDate from = through.minusDays(6);
        var start = from.atStartOfDay(AUDIT_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        var end = through.plusDays(1).atStartOfDay(AUDIT_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        record DailyCount(AuditDay events, long actors) {}
        var rows = db.sql("""
                SELECT DATE(occurred_at + INTERVAL 8 HOUR) AS day,
                    SUM(outcome = 'SUCCESS') AS success, SUM(outcome = 'DENIED') AS denied,
                    SUM(outcome = 'FAILURE') AS failure, COUNT(DISTINCT actor_id) AS actors
                FROM audit_events WHERE occurred_at >= ? AND occurred_at < ?
                GROUP BY day ORDER BY day
                """).params(start, end).query((row, n) -> new DailyCount(new AuditDay(row.getObject("day", LocalDate.class),
                        row.getLong("success"), row.getLong("denied"), row.getLong("failure")), row.getLong("actors"))).list();
        var counts = new java.util.HashMap<LocalDate, DailyCount>();
        rows.forEach(day -> counts.put(day.events().date(), day));
        var days = from.datesUntil(through.plusDays(1))
                .map(date -> counts.containsKey(date) ? counts.get(date).events() : new AuditDay(date, 0, 0, 0)).toList();
        AuditDay today = days.getLast();
        long actors = counts.containsKey(through) ? counts.get(through).actors() : 0;
        return new AuditSummary(today.success() + today.denied() + today.failure(), actors, today.denied(),
                AUDIT_ZONE.getId(), from, through, days);
    }

    Page<AuditView> audit(String query, String category, String action, String outcome, String risk, String actor,
                          Instant start, Instant end, int page, int size) {
        String from = """
                FROM audit_events e LEFT JOIN accounts a ON a.id = e.actor_id LEFT JOIN file_entries f ON f.id = e.target_id
                LEFT JOIN roles role_target ON role_target.id = e.policy_role_id
                WHERE (:q = '' OR :asciiQuery IN (e.target_id, e.request_id, e.access_request_id, e.acl_id, e.share_id,
                    e.classification_request_id, e.policy_role_id)
                    OR LOCATE(:asciiQuery, e.action) > 0 OR LOCATE(:q, a.display_name) > 0 OR LOCATE(:q, f.name) > 0
                    OR LOCATE(:q, role_target.name) > 0)
                  AND (:category IS NULL OR e.category = :category) AND (:action IS NULL OR e.action = :action)
                  AND (:outcome IS NULL OR e.outcome = :outcome) AND (:risk IS NULL OR e.risk = :risk)
                  AND (:actor IS NULL OR :asciiActor = e.actor_id OR LOCATE(:actor, a.display_name) > 0)
                  AND (:start IS NULL OR e.occurred_at >= :start) AND (:end IS NULL OR e.occurred_at < :end)
                """;
        var args = new java.util.HashMap<String, Object>();
        args.put("q", query);
        // 业务编号和动作列使用 ascii_bin。中文只可能命中姓名、文件名或角色名；让 MySQL
        // 把非 ASCII 文本与编号列做 IN 比较，会在分页计数阶段触发排序规则冲突。
        args.put("asciiQuery", asciiTerm(query));
        args.put("category", category);
        args.put("action", action);
        args.put("outcome", outcome);
        args.put("risk", risk);
        args.put("actor", actor);
        args.put("asciiActor", asciiTerm(actor));
        args.put("start", start == null ? null : LocalDateTime.ofInstant(start, ZoneOffset.UTC));
        args.put("end", end == null ? null : LocalDateTime.ofInstant(end, ZoneOffset.UTC));
        return paged("SELECT e.*, a.display_name AS actor_name, COALESCE(role_target.name, f.name) AS target_name ", from, "e.occurred_at DESC, e.id",
                args, page, size, WorkflowQueries::auditRow);
    }

    private static String asciiTerm(String term) {
        return term != null && term.chars().allMatch(ch -> ch < 128) ? term : null;
    }

    private <T> Page<T> paged(String columns, String from, String order, Map<String, Object> args, int page, int size,
                             org.springframework.jdbc.core.RowMapper<T> mapper) {
        if (page < 1 || size < 1 || size > 100) throw new FileWorkflowException(400, "INVALID_INPUT");
        long total = db.sql("SELECT COUNT(*) " + from).params(args).query(Long.class).single();
        List<T> items = db.sql(columns + from + " ORDER BY " + order + " LIMIT :limit OFFSET :offset")
                .params(args).param("limit", size).param("offset", (long) (page - 1) * size).query(mapper).list();
        return new Page<>(items, page, size, total);
    }

    private static FileView fileRow(ResultSet r, int index) throws SQLException {
        var permissions = new ArrayList<String>();
        if (r.getBoolean("owned")) permissions.addAll(List.of("VIEW", "DOWNLOAD", "EDIT", "SHARE", "DELETE", "MANAGE_ACL"));
        else {
            if (r.getBoolean("may_view")) permissions.add("VIEW");
            if (r.getBoolean("may_view") && r.getBoolean("may_download")) permissions.add("DOWNLOAD");
            if (r.getBoolean("may_view") && r.getBoolean("may_share")) permissions.add("SHARE");
            if (r.getBoolean("may_manage")) permissions.add("MANAGE_ACL");
        }
        String media = r.getString("media_type");
        return new FileView(id(r, "id"), id(r, "parent_id"), r.getString("name"), r.getString("kind"),
                r.getObject("size_bytes", Long.class), media, id(r, "department_id"), r.getString("department"),
                new User(id(r, "owner_id"), r.getString("owner_name")), r.getString("security_level"),
                r.getBoolean("encrypted"), id(r, "current_version_id"), false, permissions, instant(r, "created_at"),
                instant(r, "updated_at"), r.getString("sha256"), media == null ? "NOT_APPLICABLE" : r.getString("integrity_status"),
                UploadPolicy.canPreview(media), id(r, "request_applicant_id"));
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

    private static AuditView auditRow(ResultSet r, int index) throws SQLException {
        return new AuditView(id(r, "id"), r.getString("category"), r.getString("action"), r.getString("actor_name"),
                r.getString("target_name"), r.getString("source_ip"), instant(r, "occurred_at"), r.getString("outcome"),
                r.getString("risk"), id(r, "request_id"), "", id(r, "actor_id"), id(r, "target_id"),
                id(r, "access_request_id"), id(r, "acl_id"), id(r, "share_id"), id(r, "subject_id"), r.getString("reason_code"),
                stringArray(r.getString("permissions")), instant(r, "expires_at"), r.getString("classification_status"),
                r.getString("confirmed_security_level"), id(r, "classification_request_id"),
                r.getString("knowledge_scope"), knowledgeSources(r.getString("knowledge_sources")),
                r.getString("policy_role_id"), r.getObject("policy_version", Long.class), stringArray(r.getString("policy_menus")));
    }

    /** 审计快照是写入时的代码列表。保留当时的文件或功能代码，空值对应没有策略菜单的普通事件。 */
    private static List<String> stringArray(String json) {
        if (json == null) return List.of();
        var values = new ArrayList<String>();
        for (var item : AUDIT_JSON.readTree(json)) if (item.isString()) values.add(item.asString());
        return List.copyOf(values);
    }

    private static List<AuditKnowledgeSource> knowledgeSources(String json) {
        if (json == null) return List.of();
        var sources = new ArrayList<AuditKnowledgeSource>();
        for (var source : AUDIT_JSON.readTree(json)) {
            sources.add(new AuditKnowledgeSource(UUID.fromString(source.path("fileId").asString()),
                    UUID.fromString(source.path("versionId").asString())));
        }
        return List.copyOf(sources);
    }

    private static UUID id(ResultSet r, String name) throws SQLException {
        String value = r.getString(name);
        return value == null ? null : UUID.fromString(value);
    }

    private static Instant instant(ResultSet r, String name) throws SQLException {
        LocalDateTime time = r.getObject(name, LocalDateTime.class);
        return time == null ? null : time.toInstant(ZoneOffset.UTC);
    }

    private static String status(ResultSet r) throws SQLException {
        if (instant(r, "revoked_at") != null) return "REVOKED";
        return instant(r, "expires_at").isAfter(Instant.now()) ? "ACTIVE" : "EXPIRED";
    }

    private static List<String> permissions(String json) {
        // SQL 仅持久化受支持的结构化权限名，通过白名单提取，避免把自由文本映射为能力。
        return Arrays.stream(new String[]{"VIEW", "DOWNLOAD", "UPLOAD", "EDIT", "SHARE", "DELETE", "MANAGE_ACL"})
                .filter(action -> json.contains("\"" + action + "\"")).toList();
    }
}
