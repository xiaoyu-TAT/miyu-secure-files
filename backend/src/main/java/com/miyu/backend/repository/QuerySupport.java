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

    /** 计数与取页共享条件，防止总数透露当前账号无权查看的记录。 */
    static <T> Page<T> paged(JdbcClient db, String columns, String from, String order, Map<String, Object> args, int page, int size,
                             RowMapper<T> mapper) {
        if (page < 1 || size < 1 || size > 100) throw new FileWorkflowException(400, "INVALID_INPUT");
        long total = db.sql("SELECT COUNT(*) " + from).params(args).query(Long.class).single();
        List<T> items = db.sql(columns + from + " ORDER BY " + order + " LIMIT :limit OFFSET :offset")
                .params(args).param("limit", size).param("offset", (long) (page - 1) * size).query(mapper).list();
        return new Page<>(items, page, size, total);
    }

    static UUID id(ResultSet r, String name) throws SQLException {
        String value = r.getString(name);
        return value == null ? null : UUID.fromString(value);
    }

    static Instant instant(ResultSet r, String name) throws SQLException {
        LocalDateTime time = r.getObject(name, LocalDateTime.class);
        return time == null ? null : time.toInstant(ZoneOffset.UTC);
    }

    static String status(ResultSet r) throws SQLException {
        if (instant(r, "revoked_at") != null) return "REVOKED";
        return instant(r, "expires_at").isAfter(Instant.now()) ? "ACTIVE" : "EXPIRED";
    }

    static String text(UUID value) {
        return value == null ? null : value.toString();
    }
}
