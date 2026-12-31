package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.DestructionReview;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.storage.PrivateFileStorage.Backend;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.*;

/**
 * 归档所有权、审批单和冻结清单。所有修改先锁账号，再锁文件和申请。
 * 预读申请只给服务定位目标，不能代替锁内的版本、状态与逐项核对。
 */
@Repository
@Profile("mysql")
public class DestructionRepository {
    private final JdbcClient db;

    public DestructionRepository(JdbcClient db) { this.db = db; }

    public record Archive(UUID file, UUID owner, UUID version, String name, LocalDateTime archivedAt) {}
    public record Entry(UUID version, UUID key, Backend backend, long size) {}

    /** 仅锁定这个所有者处于归档状态的文件。找不到和属于他人对外完全一致。 */
    public Optional<Archive> lock(UUID file, UUID owner) {
        return db.sql("""
                SELECT id,owner_id,current_version_id,name,archived_at FROM file_entries
                WHERE id=? AND owner_id=? AND kind='FILE' AND state='ARCHIVED' FOR UPDATE
                """).params(text(file),text(owner)).query((r,n) -> new Archive(id(r,"id"),id(r,"owner_id"),
                        id(r,"current_version_id"),r.getString("name"),r.getObject("archived_at",LocalDateTime.class)))
                .optional();
    }

    public Optional<String> outstanding(UUID file) {
        return db.sql("SELECT status FROM destruction_reviews WHERE open_file_id=?")
                .param(text(file)).query(String.class).optional();
    }

    /** 文件锁内共用同一条阻断规则。批准后即使清理失败、原件仍在，也禁止下载和主动复检。 */
    public boolean blocksReading(UUID file) {
        return outstanding(file).filter(status -> !"PENDING".equals(status)).isPresent();
    }

    private static final String COLUMNS = """
            SELECT d.id,d.file_id,d.version_id,f.name,f.security_level,v.version_number,
                d.version_count,d.total_bytes,d.archived_at,d.applicant_id,a.display_name,
                d.reason,d.status,d.requested_at,d.attempt,d.decided_at,d.rejection_reason,d.completed_at,
                d.operation_id,d.decided_by,
                (SELECT COUNT(*) FROM destruction_items i WHERE i.review_id=d.id AND i.cleared_at IS NOT NULL) AS cleared_count
            """;
    private static final String FROM = """
            FROM destruction_reviews d JOIN file_entries f ON f.id=d.file_id AND f.owner_id=d.applicant_id
            JOIN file_versions v ON v.file_id=f.id AND v.id=d.version_id
            JOIN accounts a ON a.id=d.applicant_id
            """;
    private static final RowMapper<DestructionReview> REVIEW = (r,n) -> new DestructionReview(
            id(r,"id"),id(r,"file_id"),id(r,"version_id"),r.getString("name"),r.getString("security_level"),
            r.getInt("version_number"),r.getInt("version_count"),r.getLong("total_bytes"),instant(r,"archived_at"),
            id(r,"applicant_id"),r.getString("display_name"),r.getString("reason"),r.getString("status"),
            instant(r,"requested_at"),r.getInt("attempt"),r.getInt("cleared_count"),instant(r,"decided_at"),
            r.getString("rejection_reason"),instant(r,"completed_at"),id(r,"operation_id"),id(r,"decided_by"));

    /**
     * 列表和总数共用同一段身份条件。单号只用来缩小本人的可见范围，不能先按编号查单再在内存中隐藏。
     * 已经清理的文件仍可凭原单核对最终状态，因此只有待审列表要求文件仍处于归档中。
     */
    public Page<DestructionReview> list(UUID actor, String scope, UUID fileId, UUID operationId, UUID reviewId,
                                        int page, int size) {
        var args = new java.util.HashMap<String,Object>();
        args.put("actor",text(actor));
        String where = switch (scope) {
            case "MINE" -> {
                if (fileId==null) yield " WHERE d.applicant_id=:actor";
                args.put("file",text(fileId));
                yield " WHERE d.applicant_id=:actor AND d.file_id=:file";
            }
            case "PENDING" -> " WHERE d.status='PENDING' AND d.applicant_id<>:actor AND f.state='ARCHIVED'";
            case "SUBMITTED" -> {
                args.put("operation",text(operationId));
                yield " WHERE d.applicant_id=:actor AND d.operation_id=:operation";
            }
            case "DECIDED" -> {
                args.put("review",text(reviewId));
                yield " WHERE d.decided_by=:actor AND d.id=:review AND d.status<>'PENDING'";
            }
            default -> throw new IllegalArgumentException("未定义的销毁记录范围");
        };
        return paged(db,COLUMNS,FROM + where,"PENDING".equals(scope) ? "d.requested_at,d.id" : "d.requested_at DESC,d.id",
                args,page,size,REVIEW);
    }

    public Optional<DestructionReview> submitted(UUID actor, UUID operation) {
        return db.sql(COLUMNS + FROM + " WHERE d.applicant_id=? AND d.operation_id=?")
                .params(text(actor),text(operation)).query(REVIEW).optional();
    }

    public Optional<DestructionReview> find(UUID review) {
        return db.sql(COLUMNS + FROM + " WHERE d.id=?").param(text(review)).query(REVIEW).optional();
    }

    /** 只对单行加锁，避免联表查询将账号共享锁升级成排他锁。文件已由调用者锁定。 */
    public DestructionReview locked(UUID review) {
        db.sql("SELECT id FROM destruction_reviews WHERE id=? FOR UPDATE")
                .param(text(review)).query(String.class).single();
        return find(review).orElseThrow();
    }

    /** 比较完整清单，不能只比当前版本号或总容量。两个等大的历史版本同样不能互换。 */
    public List<Entry> manifest(UUID file) {
        return entries(db.sql("""
                SELECT id AS version_id,storage_key,storage_backend,size_bytes FROM file_versions
                WHERE file_id=? ORDER BY id FOR UPDATE
                """).param(text(file)));
    }

    public boolean matches(DestructionReview review) {
        var actual = manifest(review.fileId());
        var expected = entries(db.sql("""
                SELECT version_id,storage_key,storage_backend,size_bytes FROM destruction_items
                WHERE review_id=? AND file_id=? ORDER BY version_id FOR UPDATE
                """).params(text(review.id()),text(review.fileId())));
        return actual.size() == review.versionCount() && actual.equals(expected)
                && actual.stream().mapToLong(Entry::size).sum() == review.totalBytes();
    }

    private static List<Entry> entries(StatementSpec query) {
        return query.query((r,n) -> new Entry(id(r,"version_id"),id(r,"storage_key"),
                Backend.valueOf(r.getString("storage_backend")),r.getLong("size_bytes"))).list();
    }

    /** 清单从加锁的版本表一次性复制，不能采信浏览器提供的单项定位符。任何短写均回滚整单。 */
    public UUID submit(Archive file, UUID operation, String reason, int count, long bytes, LocalDateTime at) {
        UUID review = UUID.randomUUID();
        requireOne(db.sql("""
                INSERT INTO destruction_reviews(id,file_id,version_id,version_count,total_bytes,archived_at,
                    applicant_id,operation_id,reason,requested_at) VALUES (?,?,?,?,?,?,?,?,?,?)
                """).params(text(review),text(file.file()),text(file.version()),count,bytes,file.archivedAt(),
                        text(file.owner()),text(operation),reason,at).update());
        int inserted = db.sql("""
                INSERT INTO destruction_items(review_id,file_id,version_id,storage_key,storage_backend,size_bytes)
                SELECT ?,file_id,id,storage_key,storage_backend,size_bytes FROM file_versions WHERE file_id=?
                """).params(text(review),text(file.file())).update();
        if (inserted != count) throw new IllegalStateException("归档销毁范围未完整登记");
        return review;
    }

    public void decide(UUID review, UUID actor, boolean approve, String rejection, LocalDateTime at) {
        requireOne(db.sql("""
                UPDATE destruction_reviews SET status=?,attempt=?,decided_at=?,decided_by=?,rejection_reason=?
                WHERE id=? AND status='PENDING' AND applicant_id<>?
                """).params(approve ? "QUEUED" : "REJECTED",approve ? 1 : 0,at,text(actor),rejection,
                        text(review),text(actor)).update());
    }

    public void retry(UUID review, int attempt) {
        requireOne(db.sql("""
                UPDATE destruction_reviews SET status='QUEUED',attempt=attempt+1
                WHERE id=? AND status='FAILED' AND attempt=?
                """).params(text(review),attempt).update());
    }

    /** 仅追加业务编号和固定原因代码。申请、驳回理由不进入审计，不把异步任务归到申请人名下。 */
    public void audit(RequestContext call, String action, String outcome, UUID file, UUID version, UUID review,
                      String code, LocalDateTime at) {
        requireOne(db.sql("""
                INSERT INTO audit_events(id,request_id,category,action,outcome,risk,actor_id,target_id,version_id,
                    destruction_review_id,reason_code,source_ip,permissions,occurred_at)
                VALUES (?,?,'FILE',?,?,'HIGH',?,?,?,?,?,?,JSON_ARRAY(),?)
                """).params(text(UUID.randomUUID()),text(call.requestId()),action,outcome,text(call.actorId()),
                        text(file),text(version),text(review),code,call.sourceIp(),at).update());
    }

    static void requireOne(int count) {
        if (count != 1) throw new IllegalStateException("归档处置进度未写入");
    }
}
