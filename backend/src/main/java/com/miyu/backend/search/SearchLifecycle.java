package com.miyu.backend.search;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.utils.BusinessTime;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 文件已加锁后的共同出口。换版、变密、隔离、回收、归档和销毁都必须切断旧索引与外发许可。
 * 可读性由业务事务内的数据库行确定。清理内存放在提交之后，回滚不损坏仍有效的索引。
 * 撤回或到期同样淘汰整个批次，从原件重新建立本机索引，不自动申请新许可。
 */
@Component
@Profile("mysql")
@Transactional(propagation=Propagation.MANDATORY)
public class SearchLifecycle {
    private final JdbcClient db;
    private final SearchDocuments documents;
    private final BusinessTime time;

    public SearchLifecycle(JdbcClient db, SearchDocuments documents, BusinessTime time) {
        this.db=db;
        this.documents=documents;
        this.time=time;
    }

    public void clearForDestruction(UUID fileId) {
        invalidate(system(),fileId,"FILE_DESTROYED");
    }

    /** 历史版本复查失败只影响该版，不能顺手清除正在使用的另一个版本。 */
    public void quarantine(UUID file, UUID version) {
        if (db.sql("SELECT EXISTS(SELECT 1 FROM file_entries WHERE id=? AND current_version_id=?)")
                .params(file.toString(),version.toString()).query(Boolean.class).single()) {
            invalidate(system(),file,"FILE_INTEGRITY_FAILED");
        }
    }

    /**
     * 所有者已经持有文件锁，只有当新保留期早于这份未结束的云端申请或许可时才改变索引批次。
     * 不能只用新的保留期截短页面展示，否则重新延长时，已签发的云端处理权与迟到结果可能再生效。
     * 相同期限、延长和取消保留期均不改原处理权。无关的直接授权和站内邀请不因这一操作提前终止。
     */
    public void limitProcessing(RequestContext call, UUID file, UUID version, LocalDateTime until) {
        if (until==null) return;
        var level=db.sql("""
                SELECT f.security_level FROM file_entries f
                  JOIN file_ai_reviews r ON r.active_file=f.id
                 WHERE f.id=? AND f.current_version_id=? AND r.expires_at>? FOR UPDATE
                """).params(text(file),text(version),until).query(String.class).optional();
        if (level.isEmpty()) return;
        invalidate(call,file,"RETENTION_CHANGED");
        queue(file,version,level.get());
    }

    /**
     * 终止当前申请或许可。调用方先锁定文件并确认处理批次。
     * 本地索引最终读失败时仍要保留 FAILED 行，便于所有者核对原件后手动重建；
     * 此时原申请已无法再批准，须与失败结果一起结案，不能一直占据申请人的待审列表。
     */
    public void endProcessing(RequestContext call, UUID file, String cause) {
        LocalDateTime now=time.now();
        var active=db.sql("""
                SELECT id,version_id,applicant_id,expires_at FROM file_ai_reviews
                WHERE active_file=? FOR UPDATE
                """).param(file.toString()).query((r,n) -> new Active(UUID.fromString(r.getString("id")),
                        UUID.fromString(r.getString("version_id")),UUID.fromString(r.getString("applicant_id")),
                        r.getObject("expires_at",LocalDateTime.class))).optional();
        active.ifPresent(review -> {
            boolean expired=!review.expires.isAfter(now);
            String status=expired ? "EXPIRED" : "WITHDRAWN".equals(cause) ? "WITHDRAWN" : "CLOSED";
            db.sql("UPDATE file_ai_reviews SET status=?,ended_at=? WHERE id=?")
                    .params(status,expired?review.expires:now,review.id.toString()).update();
            record(expired ? system() : call,"FILE_AI_"+status,"SUCCESS",file,review.version,review.id,
                    review.owner,expired?"AI_EXPIRED":cause);
        });
    }

    public void invalidate(RequestContext call, UUID file, String cause) {
        endProcessing(call,file,cause);
        var generation=db.sql("SELECT generation FROM file_search_state WHERE file_id=? FOR UPDATE")
                .param(file.toString()).query(String.class).optional();
        if (generation.isEmpty()) return;
        db.sql("DELETE FROM file_search_state WHERE file_id=?").param(file.toString()).update();
        UUID retired=UUID.fromString(generation.get());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { documents.drop(retired); }
        });
    }

    /** 只在持锁核对到的活动版本上排队。旧文件首次补建只有本地索引，不创建云端授权。 */
    public UUID queue(UUID file, UUID version, String level) {
        var generation=UUID.randomUUID();
        db.sql("""
                INSERT INTO file_search_state(file_id,version_id,generation,security_level,policy,updated_at)
                VALUES (?,?,?,?,?,?)
                """).params(file.toString(),version.toString(),generation.toString(),level,
                        EnterpriseModels.POLICY,time.now()).update();
        return generation;
    }

    /** 固定字段只描述动作和结果。系统任务使用单独请求号，不能冒用发起人身份。 */
    public void record(RequestContext call, String action, String outcome, UUID file, UUID version, UUID review,
                       UUID subject, String reason) {
        db.sql("""
                INSERT INTO audit_events(id,request_id,category,action,outcome,actor_id,target_id,version_id,
                    ai_review_id,subject_id,reason_code,source_ip,permissions,occurred_at)
                VALUES (?,?,'FILE',?,?,?,?,?,?,?,?,?,JSON_ARRAY(),?)
                """).params(text(UUID.randomUUID()),text(call.requestId()),action,outcome,text(call.actorId()),
                        text(file),text(version),text(review),text(subject),reason,call.sourceIp(),time.now()).update();
    }

    static RequestContext system() { return new RequestContext(null,UUID.randomUUID(),null); }
    static String text(UUID id) { return id==null ? null : id.toString(); }
    private record Active(UUID id, UUID version, UUID owner, LocalDateTime expires) {}
}
