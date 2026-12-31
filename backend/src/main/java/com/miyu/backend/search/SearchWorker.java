package com.miyu.backend.search;

import com.miyu.backend.ai.classification.ContentClassifier;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.search.SearchCatalog.Row;
import com.miyu.backend.search.engine.*;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.storage.PrivateFileStorage.Backend;
import com.miyu.backend.utils.BusinessTime;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.miyu.backend.search.EnterpriseModels.POLICY;
import static com.miyu.backend.search.SearchLifecycle.*;

/**
 * 本机检索的恢复与后台工作。文件表是可重放的任务来源，旧版本没有任何外发许可。
 * 每次只在文件锁内取件或发布，耗时的解析和提供商等待不占用业务锁。
 * 两个出口分别处理本地和网络工作，云端超时不妨碍下一份本地文件入库。
 */
@Service
@Profile("mysql")
public class SearchWorker {
    /** 只适用于已建好索引的本地重载。首次建库、确认缺失或损坏、对外发送均不使用这个重试计划。 */
    private static final List<Integer> RELOAD_DELAYS=List.of(5,30,120);
    private final JdbcClient db;
    private final SearchCatalog catalog;
    private final SearchDocuments docs;
    private final FileRepository files;
    private final SearchLifecycle life;
    private final IntegrityService integrity;
    private final PrivateFileStorage storage;
    private final ModelTransport transport;
    private final VectorArchive archive;
    private final BusinessTime time;
    private final TransactionTemplate tx;
    private String cursor="";

    public SearchWorker(JdbcClient db, SearchCatalog catalog, SearchDocuments docs, FileRepository files,
                        SearchLifecycle life, IntegrityService integrity, PrivateFileStorage storage, ModelTransport transport,
                        VectorArchive archive, BusinessTime time, PlatformTransactionManager manager) {
        this.db=db;
        this.catalog=catalog;
        this.docs=docs;
        this.files=files;
        this.life=life;
        this.integrity=integrity;
        this.storage=storage;
        this.transport=transport;
        this.archive=archive;
        this.time=time;
        tx=new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** 增量查缺失或过时的批次。另用有界游标把重启后尚未载入的有效索引逐页补回。 */
    public List<UUID> pendingLocal() {
        // 未配置原桶是本轮启动方式的选择。必须在三个读取队列各自的 LIMIT 前过滤，
        // 否则离线版本会长期占满本应留给可读文件的名额。许可到期、失权和已发出请求的收尾
        // 不需要读原件，必须继续执行，不能因未接入存储而延长许可。
        boolean minio=storage.configured(Backend.MINIO);
        var ids=new LinkedHashSet<>(db.sql("""
                SELECT f.id FROM file_entries f JOIN file_versions v ON v.id=f.current_version_id
                LEFT JOIN file_search_state s ON s.file_id=f.id
                WHERE f.state='ACTIVE' AND f.kind='FILE' AND v.integrity_status<>'FAILED'
                  AND (v.storage_backend='LOCAL' OR (v.storage_backend='MINIO' AND ?))
                  AND (f.retention_until IS NULL OR f.retention_until>?)
                  AND (s.file_id IS NULL OR s.version_id<>v.id OR s.security_level<>f.security_level
                       OR s.policy<>? OR s.state='QUEUED' OR s.reload_after<=?)
                ORDER BY f.updated_at,f.id LIMIT 12
                """).params(minio,time.now(),POLICY,time.now()).query(String.class).list());
        // 结束和审批任务即使用户未打开页面也会执行。实时读取已在 SQL 里排除到期许可。
        ids.addAll(db.sql("""
                SELECT r.file_id FROM file_ai_reviews r WHERE r.status IN ('PENDING','APPROVED') AND
                  (r.expires_at<=? OR NOT EXISTS(SELECT 1 FROM accounts a JOIN account_roles ar ON ar.account_id=a.id
                    JOIN role_permissions p ON p.role_id=ar.role_id WHERE a.id=r.applicant_id AND a.status='ACTIVE'
                      AND NOT a.must_change_password AND p.permission_code='MANAGE_FILES'))
                ORDER BY r.expires_at LIMIT 12
                """).param(time.now()).query(String.class).list());
        // 外发中突然停机时，不知道对方是否已收到。最多 4 批、单批网络时限 12 秒。
        // 超过两分钟才标记结果不明。即使期间禁用了云端服务，也要收尾且不可自动重发。
        for (String stale:db.sql("""
                SELECT file_id FROM file_search_state WHERE embedding='RUNNING' AND updated_at<=?
                ORDER BY updated_at,file_id LIMIT 12
                """).param(time.now().minusMinutes(2)).query(String.class).list()) {
            var file=UUID.fromString(stale);
            tx.executeWithoutResult(status -> {
                if (files.findLockedFile(file).isEmpty()) return;
                var row=catalog.current(file).orElse(null);
                if (row!=null && "RUNNING".equals(row.embedding()) && db.sql("""
                        SELECT EXISTS(SELECT 1 FROM file_search_state
                            WHERE generation=? AND embedding='RUNNING' AND updated_at<=?)
                        """).params(text(row.generation()),time.now().minusMinutes(2)).query(Boolean.class).single()) {
                    failure(row,true,"VECTOR_INTERRUPTED");
                }
            });
        }
        record Loaded(String file, UUID generation) {}
        var window=db.sql("""
                SELECT s.file_id,s.generation FROM file_search_state s JOIN file_entries f ON f.id=s.file_id
                JOIN file_versions v ON v.id=f.current_version_id
                WHERE s.file_id>? AND s.state='READY' AND s.reload_after IS NULL
                AND f.state='ACTIVE' AND v.integrity_status<>'FAILED'
                AND (v.storage_backend='LOCAL' OR (v.storage_backend='MINIO' AND ?))
                AND (f.retention_until IS NULL OR f.retention_until>?) ORDER BY s.file_id LIMIT 48
                """).params(cursor,minio,time.now()).query((r,n)->new Loaded(r.getString(1),UUID.fromString(r.getString(2)))).list();
        for (var row:window) {
            if (ids.size()>=24) break;
            if (!docs.contains(row.generation)) ids.add(row.file);
            cursor=row.file;
        }
        if (window.isEmpty()) cursor="";
        return ids.stream().map(UUID::fromString).toList();
    }

    public List<UUID> pendingVectors() {
        if (!transport.enabled()) return List.of();
        return db.sql("""
                SELECT s.file_id FROM file_search_state s JOIN file_ai_reviews r ON r.active_file=s.file_id
                JOIN file_versions v ON v.id=s.version_id AND v.file_id=s.file_id
                WHERE s.embedding='WAITING' AND s.state='READY' AND s.reload_after IS NULL
                    AND (v.storage_backend='LOCAL' OR (v.storage_backend='MINIO' AND ?))
                    AND r.generation=s.generation AND r.status='APPROVED' AND r.expires_at>?
                ORDER BY s.updated_at,s.file_id LIMIT 4
                """).params(storage.configured(Backend.MINIO),time.now()).query(String.class).list()
                .stream().map(UUID::fromString).toList();
    }

    private record Input(Row row,byte[] data,byte[] cached,int reloadFailures) {}
    private record Reload(int failures,LocalDateTime after) {}

    /**
     * 文件已加锁，此处读取的是当前版本、当前策略的单一批次。直接调用、重复调度或进程再次重启都要
     * 重查最早重读时间。退避不占工作线程，不改变向量状态，也不推迟已有 RUNNING 任务的超时收尾。
     */
    private Reload reload(Row row) {
        return db.sql("SELECT reload_failures,reload_after FROM file_search_state WHERE generation=?")
                .param(text(row.generation())).query((rs,n) -> new Reload(rs.getInt(1),
                        rs.getObject(2,LocalDateTime.class))).single();
    }

    private void defer(Row row,int failures) {
        if (failures>=RELOAD_DELAYS.size()) {
            failure(row,false,"INDEX_RELOAD_EXHAUSTED");
            return;
        }
        var after=time.now().plusSeconds(RELOAD_DELAYS.get(failures));
        int updated=db.sql("""
                UPDATE file_search_state SET reload_failures=?,reload_after=?
                WHERE generation=? AND state='READY' AND reload_failures=?
                """).params(failures+1,after,text(row.generation()),failures).update();
        if (updated!=1) throw new IllegalStateException("本机重载批次已变化");
        life.record(system(),"FILE_INDEX_LOCAL","FAILURE",row.id(),row.version(),row.review(),row.owner(),
                "INDEX_RELOAD_DEFERRED");
    }

    /** 取已通过完整性保护的原件。不使用文件名定位对象。读取损坏由完整性服务落隔离与告警。 */
    private Input load(UUID file, boolean vector) {
        if (files.findLockedFile(file).isEmpty()) return null;
        var row=catalog.current(file).orElse(null);
        if (row==null) return null;
        // 排队与执行之间可能已经换版。按锁内的登记来源判断，既不改读同名本地文件，
        // 也不把缺少桶配置记成读取故障。失效许可仍需先结束并移除旧索引和向量。
        boolean configured=storage.configured(row.backend());
        if (!vector) {
            boolean retired=(!row.ownerActive() || row.review()==null) && db.sql(
                    "SELECT EXISTS(SELECT 1 FROM file_ai_reviews WHERE active_file=?)")
                    .param(text(file)).query(Boolean.class).single();
            if (retired || (configured && row.generation()==null)) {
                life.invalidate(system(),file,retired?"AI_CONDITIONS_ENDED":"INDEX_CHANGED");
                life.queue(file,row.version(),row.level());
                row=catalog.current(file).orElseThrow();
            }
        }
        if (!configured) return null;
        int failures=0;
        if (vector) {
            // 两个执行器独立调度。重启时未发送过的任务也必须先等本机索引恢复，
            // 否则它可能提前读取仍处于退避期的原件，绕过本机队列或把有效的许可误标为失败。
            if (!row.approved() || !"WAITING".equals(row.embedding()) || !docs.contains(row.generation())
                    || reload(row).after()!=null) return null;
        } else {
            if (!"QUEUED".equals(row.state()) && (!"READY".equals(row.state()) || docs.contains(row.generation()))) return null;
            if ("READY".equals(row.state())) {
                var attempt=reload(row);
                if (attempt.after()!=null && time.now().isBefore(attempt.after())) return null;
                failures=attempt.failures();
            }
        }
        try {
            byte[] bytes=integrity.read(file,row.version(),files.contentVersion(file,row.version()));
            byte[] cached=null;
            if (row.approved() && "READY".equals(row.embedding())) {
                cached=db.sql("SELECT vector_blob FROM file_search_state WHERE generation=?")
                        .param(text(row.generation())).query((r,n) -> r.getBytes(1)).single();
            }
            return new Input(row,bytes,cached,failures);
        } catch (PrivateFileStorage.ReadFailure problem) {
            // 仅区分存储层已确认的故障。不能把缺失、确证损坏或首次建库失败当作重启瞬时故障，
            // 更不能重发模型请求。正常结束事务，保留完整性服务已经记下的隔离与告警。
            if (!vector && "READY".equals(row.state()) && "FILE_CONTENT_UNREADABLE".equals(problem.code())) {
                defer(row,failures);
            } else failure(row,vector,"FILE_UNAVAILABLE");
            return null;
        }
    }

    /** 只有写入时和本次检查均支持的整份普通文本，才开放独立审批。原文跨段也要先查。 */
    static String eligible(Row row, byte[] bytes, List<Part> parts) {
        if (parts.isEmpty()) return "NO_TEXT";
        if (!SearchCatalog.ordinary(row.level()) || !SearchCatalog.ordinary(row.saved())) return "LOCAL_LEVEL";
        if (!SearchCatalog.ordinary(row.suggested()) || !"text/plain".equals(row.media())
                || parts.size()>64 || bytes.length>ContentClassifier.MAX_BYTES) return "UNCONFIRMED";
        var assessment=ContentClassifier.assess(row.media(),bytes);
        if (!"AVAILABLE".equals(assessment.status()) || !SearchCatalog.ordinary(assessment.suggestedSecurityLevel()))
            return "UNCONFIRMED";
        if (Redaction.sensitive(new String(bytes,StandardCharsets.UTF_8))
                || Redaction.sensitive(parts.stream().map(Part::text).collect(Collectors.joining("\n")))
                || parts.stream().anyMatch(p -> Redaction.sensitive(p.text()))) return "SENSITIVE_CONTENT";
        return "ELIGIBLE";
    }

    /** 处理一份原件。任务即使在文件换版或回收前取到正文，也必须在发布前再次通过版本检查。 */
    public void local(UUID file) {
        var input=tx.execute(status -> load(file,false));
        if (input==null) return;
        Row row=input.row;
        try {
            var parts=DocumentParser.extract(row.media(),input.data);
            String reason=eligible(row,input.data,parts);
            List<float[]> vectors=List.of();
            boolean corrupt=false;
            if (input.cached!=null && "ELIGIBLE".equals(reason)) {
                try { vectors=archive.open(row.version(),row.generation(),parts.size(),input.cached); }
                catch (ModelTransport.Unavailable bad) { corrupt=true; }
            }
            final List<float[]> restored=vectors;
            final boolean damaged=corrupt;
            tx.executeWithoutResult(status -> {
                var current=locked(row);
                if (current==null) return;
                if (current.review()!=null && !"ELIGIBLE".equals(reason)) {
                    life.invalidate(system(),file,"AI_POLICY_CHANGED");
                    return;
                }
                // 云端任务可能在解析期间已完成。不能用没有向量的旧副本覆盖新的向量。
                if (!Objects.equals(row.state(),current.state()) || !Objects.equals(row.embedding(),current.embedding())
                        || !Objects.equals(row.review(),current.review()) || input.cached!=null && !current.approved()) return;
                boolean reloading="READY".equals(row.state());
                if (!parts.isEmpty()) install(row,parts,restored);
                db.sql("""
                        UPDATE file_search_state SET state=?,part_count=?,eligibility=?,reload_failures=0,reload_after=NULL,
                            updated_at=CASE WHEN embedding='RUNNING' THEN updated_at ELSE ? END
                        WHERE generation=?
                        """).params(parts.isEmpty()?"NO_TEXT":"READY",parts.size(),reason,time.now(),text(row.generation())).update();
                if (damaged) failure(row,true,"VECTOR_UNREADABLE");
                if (!reloading) life.record(system(),"FILE_INDEX_LOCAL","SUCCESS",file,row.version(),null,row.owner(),reason);
                else if (input.reloadFailures>0 && !parts.isEmpty()) {
                    life.record(system(),"FILE_INDEX_LOCAL","SUCCESS",file,row.version(),row.review(),row.owner(),
                            "INDEX_RELOAD_RECOVERED");
                }
            });
        } catch (RuntimeException failure) {
            // 重建期间可能正好完成审批或生成向量。只有仍是同一次本机处理，才允许将其标为失败。
            tx.executeWithoutResult(status -> {
                var current=locked(row);
                if (current!=null && Objects.equals(row.state(),current.state())
                        && Objects.equals(row.review(),current.review()) && Objects.equals(row.embedding(),current.embedding()))
                    failure(row,false,"INDEX_FAILED");
            });
        } finally { Arrays.fill(input.data,(byte)0); }
    }

    /** 一次批准仅有一轮自动外发。先提交领取状态，再在事务外等待。若重启，旧任务不能重发。 */
    public void vectorize(UUID file) {
        if (!transport.enabled()) return;
        var input=tx.execute(status -> {
            var value=load(file,true);
            if (value==null) return null;
            int updated=db.sql("""
                    UPDATE file_search_state SET embedding='RUNNING',updated_at=?
                    WHERE generation=? AND embedding='WAITING'
                    """).params(time.now(),text(value.row.generation())).update();
            if (updated!=1) return null;
            life.record(system(),"FILE_VECTOR_STARTED","SUCCESS",file,value.row.version(),value.row.review(),value.row.owner(),null);
            return value;
        });
        if (input==null) return;
        var row=input.row;
        try {
            var parts=DocumentParser.extract(row.media(),input.data);
            if (!"ELIGIBLE".equals(eligible(row,input.data,parts)) || parts.size()!=row.count())
                throw new ModelTransport.Unavailable();
            var chunks=Redaction.maskParts(parts).stream().map(Part::text).toList();
            var vectors=new ArrayList<float[]>();
            for (int n=0;n<chunks.size();n+=16) {
                var batch=chunks.subList(n,Math.min(n+16,chunks.size()));
                if (!stillApproved(row)) return;
                var output=transport.embed(batch,() -> stillApproved(row));
                if (output.size()!=batch.size()) throw new ModelTransport.Unavailable();
                vectors.addAll(output);
            }
            var encrypted=archive.seal(row.version(),row.generation(),vectors);
            tx.executeWithoutResult(status -> {
                var current=locked(row);
                if (!permitted(row,current)) return;
                install(row,parts,vectors);
                db.sql("""
                        UPDATE file_search_state SET embedding='READY',vector_blob=?,updated_at=? WHERE generation=?
                        """).params(encrypted,time.now(),text(row.generation())).update();
                life.record(system(),"FILE_VECTOR_READY","SUCCESS",file,row.version(),row.review(),row.owner(),null);
            });
        } catch (RuntimeException problem) {
            tx.executeWithoutResult(status -> { if (permitted(row,locked(row))) failure(row,true,"VECTOR_FAILED"); });
        } finally { Arrays.fill(input.data,(byte)0); }
    }

    private boolean stillApproved(Row row) {
        return Boolean.TRUE.equals(tx.execute(status -> permitted(row,locked(row))));
    }

    private static boolean permitted(Row before, Row now) {
        return now!=null && "RUNNING".equals(now.embedding()) && now.approved() && now.review().equals(before.review());
    }

    private Row locked(Row before) {
        if (files.findLockedFile(before.id()).isEmpty()) return null;
        return catalog.current(before.id()).filter(row -> before.generation().equals(row.generation())
                && before.version().equals(row.version()) && before.level().equals(row.level())).orElse(null);
    }

    private void install(Row row, List<Part> parts, List<float[]> vectors) {
        UUID generation=row.generation();
        docs.put(generation,parts,vectors);
        // 业务状态未成功提交时即使内存发布成功也不能继续使用，下一轮可以从原件补建。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status!=STATUS_COMMITTED) docs.drop(generation);
            }
        });
    }

    private void failure(Row row, boolean vector, String reason) {
        String set=vector ? "embedding='FAILED',vector_blob=NULL" :
                "state='FAILED',part_count=0,eligibility='INDEX_FAILED',embedding='NONE',vector_blob=NULL,"
                +"reload_failures=0,reload_after=NULL";
        int changed=db.sql("UPDATE file_search_state SET "+set+",updated_at=? WHERE generation=?")
                .params(time.now(),text(row.generation())).update();
        // 仅本地索引最终失败时关闭对应许可。临时退避和单独向量失败不影响申请状态。
        // 原件损坏隔离可能已经清理了该批次，这里不能重复结案或处理其他批次。
        if (!vector && changed==1 && row.review()!=null) life.endProcessing(system(),row.id(),reason);
        life.record(system(),vector?"FILE_VECTOR_FAILED":"FILE_INDEX_LOCAL","FAILURE",row.id(),row.version(),row.review(),
                row.owner(),reason);
    }
}
