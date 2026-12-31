package com.miyu.backend.repository;

import com.miyu.backend.pojo.vo.ArchivedFile;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.Retention;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.*;

/** 归档调度只读取定位编号。真正执行前服务按所有者、文件的顺序持锁核对，防止误用旧计划。 */
@Repository
@Profile("mysql")
public class RetentionRepository {
    private final JdbcClient db;
    public RetentionRepository(JdbcClient db) { this.db=db; }

    public record Candidate(UUID owner, UUID file) {}

    public List<Candidate> due(LocalDateTime at) {
        return db.sql("""
                SELECT owner_id,id FROM file_entries WHERE state IN ('ACTIVE','TRASHED') AND kind='FILE'
                    AND retention_until<=? ORDER BY retention_until,id LIMIT 100
                """).param(at).query((r,n) -> new Candidate(id(r,"owner_id"),id(r,"id"))).list();
    }

    /** 调度也处理回收中的到期文件。普通用户只能读取自己仍在使用的文件计划。 */
    public Optional<Retention> read(UUID owner, UUID file, boolean scheduling, boolean lock) {
        String status=scheduling ? " AND state IN ('ACTIVE','TRASHED')" : " AND state='ACTIVE'";
        return db.sql("""
                SELECT id,current_version_id,retention_revision,retention_until FROM file_entries
                WHERE owner_id=? AND id=? AND kind='FILE'
                """+status+(lock?" FOR UPDATE":"")).params(text(owner),text(file))
                .query((r,n) -> new Retention(id(r,"id"),id(r,"current_version_id"),r.getInt("retention_revision"),
                        instant(r,"retention_until"))).optional();
    }

    public void set(UUID file, LocalDateTime until) {
        int rows=db.sql("UPDATE file_entries SET retention_until=?,retention_revision=retention_revision+1 WHERE id=? AND state='ACTIVE'")
                .params(until,text(file)).update();
        if (rows!=1) throw new IllegalStateException("保留设置未写入");
    }

    /** 到期不会删除数据库行或正文，配额仍计算原件。归档后回收站也不再提供还原入口。 */
    public void archive(UUID file, LocalDateTime now) {
        int rows=db.sql("""
                UPDATE file_entries SET state='ARCHIVED',archived_at=?,updated_at=?,request_applicant_id=NULL,
                    request_notice_pending=FALSE WHERE id=? AND state IN ('ACTIVE','TRASHED') AND retention_until<=?
                """).params(now,now,text(file),now).update();
        if (rows!=1) throw new IllegalStateException("文件归档条件已变化");
        db.sql("UPDATE personal_file_activity SET favorite=FALSE,accessed_at=NULL WHERE file_id=?").param(text(file)).update();
    }

    /**
     * 归档页只在取当前页时统计每份文件的全部版本，计数与分页不联结多行清单。
     * 高风险操作还会在文件锁内核对这些数字。已驳回和已完成记录只保留在申请历史中。
     */
    public Page<ArchivedFile> archives(UUID owner, int page, int size) {
        return paged(db,"""
                SELECT f.id,f.name,f.security_level,f.retention_until,f.archived_at,v.id AS version_id,v.version_number,
                    (SELECT COUNT(*) FROM file_versions h WHERE h.file_id=f.id) AS version_count,
                    (SELECT SUM(h.size_bytes) FROM file_versions h WHERE h.file_id=f.id) AS total_bytes,
                    (SELECT d.status FROM destruction_reviews d WHERE d.open_file_id=f.id) AS destruction_status
                ""","""
                FROM file_entries f JOIN file_versions v ON v.file_id=f.id AND v.id=f.current_version_id
                WHERE f.owner_id=:owner AND f.state='ARCHIVED'
                ""","f.archived_at DESC, f.id",Map.of("owner",text(owner)),page,size,(r,n) ->
                new ArchivedFile(id(r,"id"),r.getString("name"),r.getString("security_level"),r.getInt("version_number"),
                        instant(r,"retention_until"),instant(r,"archived_at"),id(r,"version_id"),
                        r.getInt("version_count"),r.getLong("total_bytes"),r.getString("destruction_status")));
    }
}
