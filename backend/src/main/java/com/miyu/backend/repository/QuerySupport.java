package com.miyu.backend.repository;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.Page;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 只在仓库内部复用 JDBC 行映射与分页逻辑。动态排序只能由具体仓库选择固定 SQL 片段。 */
final class QuerySupport {
    private QuerySupport() {}

    /**
     * 计数与取页共享条件，防止总数透露当前账号无权查看的记录。
     * 页码从 1 开始，每页 1 至 100 条。查询片段由仓库提供，筛选值通过 args 绑定，mapper 负责将每一行映射成结果对象。
     */
    static <T> Page<T> paged(JdbcClient db, String columns, String from, String order, Map<String, Object> args, int page, int size,
                             RowMapper<T> mapper) {
        if (page < 1 || size < 1 || size > 100) throw new FileWorkflowException(400, "INVALID_INPUT");
        long total = db.sql("SELECT COUNT(*) " + from).params(args).query(Long.class).single();
        List<T> items = db.sql(columns + from + " ORDER BY " + order + " LIMIT :limit OFFSET :offset")
                .params(args).param("limit", size).param("offset", (long) (page - 1) * size).query(mapper).list();
        return new Page<>(items, page, size, total);
    }

    /**
     * 历史申请和分享只证明曾经参与。所有者更名后，受托人须仍有查看资格才可得知新名称。
     * 只批量核对本页范围，不改变原本有权核对的编号、状态或总数，也不逐条查询。
     */
    static java.util.Set<UUID> visibleFiles(JdbcClient db, UUID actor, List<UUID> files, LocalDateTime now) {
        if (files.isEmpty()) return java.util.Set.of();
        return java.util.Set.copyOf(db.sql("""
                SELECT f.id FROM file_entries f WHERE f.id IN (:ids)
                  AND (f.owner_id=:actor OR (f.state='ACTIVE' AND (f.retention_until IS NULL OR f.retention_until>:now)
                     AND EXISTS (SELECT 1 FROM file_acl p WHERE p.file_id=f.id AND p.subject_id=:actor
                         AND p.revoked_at IS NULL AND p.expires_at>:now
                         AND JSON_CONTAINS(p.permissions, JSON_QUOTE('VIEW')))))
                """).param("ids",files.stream().map(UUID::toString).distinct().toList())
                .param("actor",actor.toString()).param("now",now)
                .query((row,n) -> UUID.fromString(row.getString("id"))).list());
    }

    /** 读取可空的 UUID 列。左关联记录不存在时保留 null，不构造无意义的编号。 */
    static UUID id(ResultSet r, String name) throws SQLException {
        String value = r.getString(name);
        return value == null ? null : UUID.fromString(value);
    }

    /** 数据库 DATETIME 保存 UTC 时间，显式转换为时间点，避免误用运行机器的本地时区。 */
    static Instant instant(ResultSet r, String name) throws SQLException {
        LocalDateTime time = r.getObject(name, LocalDateTime.class);
        return time == null ? null : time.toInstant(ZoneOffset.UTC);
    }

    /** 根据撤销时间和截止时间计算授权状态。已撤销优先，到达截止时刻即过期。 */
    static String status(ResultSet r, LocalDateTime observedAt) throws SQLException {
        if (instant(r, "revoked_at") != null) return "REVOKED";
        return r.getObject("expires_at", LocalDateTime.class).isAfter(observedAt) ? "ACTIVE" : "EXPIRED";
    }

    /** 将业务编号绑定为数据库字符串。没有关联对象时绑定 SQL 空值。 */
    static String text(UUID value) {
        return value == null ? null : value.toString();
    }
}
