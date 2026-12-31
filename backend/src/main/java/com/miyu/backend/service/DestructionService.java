package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.DestructionReview;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.repository.DestructionRepository;
import com.miyu.backend.repository.DestructionRepository.Archive;
import com.miyu.backend.repository.DestructionRepository.Entry;
import com.miyu.backend.repository.ShareRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.utils.BusinessTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 归档销毁的申请、批准、驳回与重试。只在所有业务前提通过后写状态，业务拒绝单独保留审计。
 * 批准事务最多写到 QUEUED，不能在提交前删除密文，不能因重试更改原审批人和审批时刻。
 */
@Service
@Profile("mysql")
@Transactional(isolation=Isolation.READ_COMMITTED, noRollbackFor=FileWorkflowException.class)
public class DestructionService {
    private final DestructionRepository reviews;
    private final UserRepository users;
    private final ShareRepository people;
    private final FileAccessPolicy access;
    private final BusinessTime time;
    private final IntegrityService integrity;

    public DestructionService(DestructionRepository reviews, UserRepository users, ShareRepository people,
                              FileAccessPolicy access, BusinessTime time, IntegrityService integrity) {
        this.integrity = integrity;
        this.reviews = reviews;
        this.users = users;
        this.people = people;
        this.access = access;
        this.time = time;
    }

    /** 用户确认的范围。逐项对象定位符由服务端另外冻结，不从请求反序列化。 */
    public record Scope(UUID version, int count, long bytes) {
        private void require(UUID current, int versions, long total) {
            if (!current.equals(version)) throw new FileWorkflowException(409,"VERSION_CHANGED");
            if (versions != count || total != bytes) throw changed();
        }
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ, readOnly=true)
    public Page<DestructionReview> list(RequestContext call, String scope, UUID fileId, int page, int size) {
        return list(call,scope,fileId,null,null,page,size);
    }

    /**
     * 结果不明时只核对原操作，不重放申请、决定或重试，也不追加成功审计。
     * 业务编号不能代替当前资格。申请人和审批人即使知道对方的编号也只能查询本人范围。
     */
    @Transactional(isolation=Isolation.REPEATABLE_READ, readOnly=true)
    public Page<DestructionReview> list(RequestContext call, String scope, UUID fileId, UUID operationId,
                                        UUID reviewId, int page, int size) {
        boolean mine="MINE".equals(scope);
        boolean submitted="SUBMITTED".equals(scope);
        boolean decided="DECIDED".equals(scope);
        if ((!mine && !submitted && !decided && !"PENDING".equals(scope)) || (!mine && fileId!=null)
                || submitted!=(operationId!=null) || decided!=(reviewId!=null)) throw invalid();
        access.requirePermission(call,mine || submitted ? "MANAGE_FILES" : "APPROVE_ACCESS");
        var found=reviews.list(call.actorId(),scope,fileId,operationId,reviewId,page,size);
        var items=found.items().stream().map(row -> row.forViewer(call.actorId())).toList();
        return new Page<>(items,found.page(),found.size(),found.total());
    }

    /** 同一人的申请按账号串行，两个不同文件也不能同时消费同一个操作编号。重放不重复写成功审计。 */
    public DestructionReview submit(RequestContext call, UUID file, UUID operation, Scope scope, String reason) {
        String action = "FILE_DESTRUCTION_REQUEST";
        try {
            users.lockOwner(call.actorId());
            access.requirePermission(call,"MANAGE_FILES");
            String explanation = text(reason);
            var prior = reviews.submitted(call.actorId(),operation);
            if (prior.isPresent()) {
                var old = prior.get();
                if (!old.fileId().equals(file) || !old.versionId().equals(scope.version())
                        || old.versionCount() != scope.count() || old.totalBytes() != scope.bytes()
                        || !old.reason().equals(explanation)) throw new FileWorkflowException(409,"OPERATION_CONFLICT");
                return old.forViewer(call.actorId());
            }
            var archive = reviews.lock(file,call.actorId()).orElseThrow(DestructionService::missing);
            if (reviews.outstanding(file).isPresent()) throw changed();
            var versions = reviews.manifest(file);
            scope.require(archive.version(),versions.size(),versions.stream().mapToLong(Entry::size).sum());
            UUID review = reviews.submit(archive,operation,explanation,scope.count(),scope.bytes(),time.now());
            return receipt(call,action,archive,review);
        } catch (FileWorkflowException problem) {
            reviews.audit(call,action,"DENIED",file,null,null,problem.code(),time.now());
            throw problem;
        }
    }

    /** 审批人只决定屏幕上确认的申请。驳回不依赖删除范围，单据是否仍待审和能否自审始终核对。 */
    public DestructionReview decide(RequestContext call, UUID id, boolean approve, Scope confirmation, String reason) {
        String action = approve ? "FILE_DESTRUCTION_APPROVE" : "FILE_DESTRUCTION_REJECT";
        try {
            var target = lock(call,id,false);
            var row = target.review();
            if (!"PENDING".equals(row.status())) throw changed();
            if (approve) {
                if (confirmation == null) throw invalid();
                confirmation.require(row.versionId(),row.versionCount(),row.totalBytes());
                if (!users.active(row.applicantId()) || !users.canReceiveGrant(row.applicantId())) throw changed();
                requireUnchanged(target);
            }
            var now = time.now();
            reviews.decide(id,call.actorId(),approve,approve ? null : text(reason),now);
            // 批准与新复检、正在执行的复检都共用账号锁和文件锁。已批准的归档不能再由旧任务读取。
            // 这里只终止队列并审计，不访问存储，不提前清理清单或释放配额。驳回不改变已有复检。
            if (approve) integrity.supersedeOnDestruction(call,row.fileId(),now);
            return receipt(call,action,target.archive(),id);
        } catch (FileWorkflowException problem) {
            reviews.audit(call,action,"DENIED",null,null,id,problem.code(),time.now());
            throw problem;
        }
    }

    /** 只有原申请人能从失败状态重试。轮次与故障时所见不符就中止，防止旧页面重放已处理的请求。 */
    public DestructionReview retry(RequestContext call, UUID id, int attempt) {
        String action = "FILE_DESTRUCTION_RETRY";
        try {
            var target = lock(call,id,true);
            if (!"FAILED".equals(target.review().status()) || attempt != target.review().attempt()) throw changed();
            requireUnchanged(target);
            reviews.retry(id,attempt);
            return receipt(call,action,target.archive(),id);
        } catch (FileWorkflowException problem) {
            reviews.audit(call,action,"DENIED",null,null,id,problem.code(),time.now());
            throw problem;
        }
    }

    private record Target(Archive archive, DestructionReview review) {}

    /** 预读只定位原申请人。与其他审批按相同顺序锁账号，随后重读归档和申请，不能沿用等锁前的权限。 */
    private Target lock(RequestContext call, UUID id, boolean retry) {
        String permission = retry ? "MANAGE_FILES" : "APPROVE_ACCESS";
        access.requirePermission(call,permission);
        var draft = reviews.find(id).orElseThrow(DestructionService::missing);
        boolean owner = draft.applicantId().equals(call.actorId());
        if (retry && !owner) throw missing();
        if (!retry && owner) throw new FileWorkflowException(403,"SELF_APPROVAL_FORBIDDEN");
        var ids = new HashSet<UUID>();
        ids.add(call.actorId());
        ids.add(draft.applicantId());
        people.lockPeople(ids,draft.applicantId());
        access.requirePermission(call,permission);
        var archive = reviews.lock(draft.fileId(),draft.applicantId()).orElseThrow(DestructionService::missing);
        var row = reviews.locked(id);
        if (!row.fileId().equals(archive.file()) || !row.applicantId().equals(archive.owner())) throw changed();
        return new Target(archive,row);
    }

    private void requireUnchanged(Target target) {
        var row = target.review();
        if (!target.archive().version().equals(row.versionId())) throw new FileWorkflowException(409,"VERSION_CHANGED");
        if (!target.archive().archivedAt().toInstant(ZoneOffset.UTC).equals(row.archivedAt()) || !reviews.matches(row)) {
            throw changed();
        }
    }

    private DestructionReview receipt(RequestContext call, String action, Archive archive, UUID id) {
        reviews.audit(call,action,"SUCCESS",archive.file(),archive.version(),id,null,time.now());
        return reviews.find(id).orElseThrow().forViewer(call.actorId());
    }

    private static String text(String raw) {
        if (raw == null || raw.isBlank()) throw invalid();
        String value = raw.strip();
        if (value.codePointCount(0,value.length()) > 300) throw invalid();
        return value;
    }

    private static FileWorkflowException missing() { return new FileWorkflowException(404,"NOT_FOUND"); }
    private static FileWorkflowException changed() { return new FileWorkflowException(409,"DESTRUCTION_CHANGED"); }
    private static FileWorkflowException invalid() { return new FileWorkflowException(400,"INVALID_INPUT"); }
}
