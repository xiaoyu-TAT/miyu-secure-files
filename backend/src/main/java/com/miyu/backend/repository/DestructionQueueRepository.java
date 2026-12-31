package com.miyu.backend.repository;

import com.miyu.backend.repository.DestructionRepository.Entry;
import com.miyu.backend.storage.PrivateFileStorage.Backend;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.DestructionRepository.requireOne;
import static com.miyu.backend.repository.QuerySupport.*;

/**
 * 只消费已提交的审批决定。申请编号和清理轮次组成工作标识，延迟返回的上一轮不能覆盖新轮次。
 * 所有版本仍保留在业务表，进度只写入本次申请，避免重启时从对象是否存在倒推审批结果。
 */
@Repository
@Profile("mysql")
public class DestructionQueueRepository {
    private final JdbcClient db;
    public DestructionQueueRepository(JdbcClient db) { this.db = db; }

    public record Job(UUID id, UUID file, UUID owner, UUID version, int attempt) {}
    public record Pending(Entry entry, boolean started) {}

    public List<Job> queued() {
        return db.sql("""
                SELECT id,file_id,applicant_id,version_id,attempt FROM destruction_reviews
                WHERE status='QUEUED' ORDER BY requested_at,id LIMIT 8
                """).query((r,n) -> new Job(id(r,"id"),id(r,"file_id"),id(r,"applicant_id"),
                        id(r,"version_id"),r.getInt("attempt"))).list();
    }

    /** 每次只取一项。必须与原版本重新匹配，不能使用改写后的定位符，亦不能遍历目录猜测对象。 */
    public Optional<Pending> next(Job job) {
        return db.sql("""
                SELECT i.version_id,i.storage_key,i.storage_backend,i.size_bytes,i.started_at
                FROM destruction_items i JOIN file_versions v ON v.file_id=i.file_id AND v.id=i.version_id
                    AND v.storage_key=i.storage_key AND v.storage_backend=i.storage_backend AND v.size_bytes=i.size_bytes
                WHERE i.review_id=? AND i.file_id=? AND i.cleared_at IS NULL
                ORDER BY v.version_number LIMIT 1 FOR UPDATE
                """).params(text(job.id()),text(job.file())).query((r,n) -> new Pending(
                        new Entry(id(r,"version_id"),id(r,"storage_key"),Backend.valueOf(r.getString("storage_backend")),
                                r.getLong("size_bytes")),r.getObject("started_at") != null)).optional();
    }

    /** 开始标记必须早于第一次物理清理提交。此后若服务中断，可以安全核对同一对象并继续确认。 */
    public void start(Job job, Entry entry, LocalDateTime now) {
        requireOne(db.sql("""
                UPDATE destruction_items SET started_at=? WHERE review_id=? AND file_id=? AND version_id=?
                    AND started_at IS NULL AND cleared_at IS NULL
                """).params(now,text(job.id()),text(job.file()),text(entry.version())).update());
    }

    public void clear(Job job, Entry entry, LocalDateTime now) {
        requireOne(db.sql("""
                UPDATE destruction_items SET cleared_at=? WHERE review_id=? AND file_id=? AND version_id=?
                    AND started_at IS NOT NULL AND cleared_at IS NULL
                """).params(now,text(job.id()),text(job.file()),text(entry.version())).update());
    }

    /** 如果最后核对时又见到了相同对象，只取消该项的完成标记，其他项保留已确认进度。 */
    public void reopen(Job job, Entry entry) {
        requireOne(db.sql("""
                UPDATE destruction_items SET cleared_at=NULL WHERE review_id=? AND file_id=? AND version_id=?
                    AND cleared_at IS NOT NULL
                """).params(text(job.id()),text(job.file()),text(entry.version())).update());
    }

    /** 应用异常后用一笔新事务写失败。另一执行者已完成或申请人已重试时，不再改变其状态。 */
    public boolean fail(Job job) {
        return db.sql("""
                UPDATE destruction_reviews SET status='FAILED'
                WHERE id=? AND file_id=? AND status='QUEUED' AND attempt=?
                """).params(text(job.id()),text(job.file()),job.attempt()).update() == 1;
    }

    /** 最后一次核对完成才同事务改变文件状态、释放配额。两次更新任意一次失败都回滚。 */
    public void complete(Job job, LocalDateTime now) {
        requireOne(db.sql("""
                UPDATE destruction_reviews d SET status='COMPLETED',completed_at=?
                WHERE id=? AND status='QUEUED' AND attempt=? AND version_count=(
                    SELECT COUNT(*) FROM destruction_items i WHERE i.review_id=d.id AND i.cleared_at IS NOT NULL)
                """).params(now,text(job.id()),job.attempt()).update());
        requireOne(db.sql("""
                UPDATE file_entries SET state='PURGED',archived_at=NULL,updated_at=?
                WHERE id=? AND owner_id=? AND state='ARCHIVED' AND current_version_id=?
                """).params(now,text(job.file()),text(job.owner()),text(job.version())).update());
    }
}
