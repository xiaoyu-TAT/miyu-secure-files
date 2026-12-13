package com.miyu.backend.repository;

import com.miyu.backend.pojo.vo.Audit;
import com.miyu.backend.pojo.vo.AuditDay;
import com.miyu.backend.pojo.vo.AuditKnowledgeSource;
import com.miyu.backend.pojo.vo.AuditSummary;
import com.miyu.backend.pojo.vo.AuditView;
import com.miyu.backend.pojo.vo.Page;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;
import static com.miyu.backend.repository.QuerySupport.paged;
import static com.miyu.backend.repository.QuerySupport.id;
import static com.miyu.backend.repository.QuerySupport.instant;

/** 按可见范围读取文件轨迹、审计明细和统计，审计写入由 AuditEventRepository 独立负责。 */
@Repository
@Profile("mysql")
public class AuditRepository {

    private final JdbcClient db;

    public AuditRepository(JdbcClient db) {
        this.db = db;
    }

    public static final ZoneId AUDIT_ZONE = ZoneId.of("Asia/Shanghai");
    private static final JsonMapper AUDIT_JSON = JsonMapper.builder().build();

    public List<Audit> auditTrail(UUID fileId) {
        return db.sql("""
                SELECT request_id, action, outcome, reason_code, access_request_id, acl_id FROM audit_events
                WHERE target_id = ? ORDER BY occurred_at, id LIMIT 100
                """).param(fileId.toString()).query((row, index) -> new Audit(id(row, "request_id"),
                        row.getString("action"), row.getString("outcome"), row.getString("reason_code"),
                        id(row, "access_request_id"), id(row, "acl_id"))).list();
    }

    /**
     * 统计结束日及前六个上海自然日。存储是 UTC 的 DATETIME，用半开区间以便使用时间索引，
     * 再以当地日期聚合；无活动日也返回，保证图表和无障碍表格使用相同的七个点。
     */
    public AuditSummary auditSummary(LocalDate through) {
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

    public Page<AuditView> audit(String query, String category, String action, String outcome, String risk, String actor,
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
        return paged(db, "SELECT e.*, a.display_name AS actor_name, COALESCE(role_target.name, f.name) AS target_name ", from, "e.occurred_at DESC, e.id",
                args, page, size, AuditRepository::auditRow);
    }


    private static String asciiTerm(String term) {
        return term != null && term.chars().allMatch(ch -> ch < 128) ? term : null;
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
}
