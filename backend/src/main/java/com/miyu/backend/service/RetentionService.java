package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.search.SearchLifecycle;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.ArchivedFile;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.Retention;
import com.miyu.backend.repository.LifecycleRepository;
import com.miyu.backend.repository.RetentionRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.utils.BusinessTime;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 保留计划属于整份文件，换版不重置。到点即停止普通访问，归档事务补齐状态、协作终止及审计。 */
@Service
@Profile("mysql")
@Transactional(isolation=Isolation.READ_COMMITTED)
public class RetentionService {
    private final RetentionRepository plans;
    private final LifecycleRepository history;
    private final UserRepository users;
    private final FileAccessPolicy access;
    private final IntegrityService checks;
    private final CollaborationClosure closure;
    private final BusinessTime time;
    private final SearchLifecycle search;

    public RetentionService(RetentionRepository plans, LifecycleRepository history, UserRepository users,
                            FileAccessPolicy access, IntegrityService checks, CollaborationClosure closure, BusinessTime time,
                            SearchLifecycle search) {
        this.plans=plans;
        this.history=history;
        this.users=users;
        this.access=access;
        this.checks=checks;
        this.closure=closure;
        this.time=time;
        this.search=search;
    }

    public Retention current(RequestContext call, UUID file) {
        access.requirePermission(call,"MANAGE_FILES");
        return plans.read(call.actorId(),file,false,false).orElseThrow(RetentionService::missing);
    }

    public Retention set(RequestContext call, UUID file, UUID version, int revision, Instant deadline) {
        users.lockOwner(call.actorId());
        access.requirePermission(call,"MANAGE_FILES");
        var existing=plans.read(call.actorId(),file,false,true).orElseThrow(RetentionService::missing);
        var now=time.now();
        if (existing.retentionUntil()!=null && !existing.retentionUntil().isAfter(now.toInstant(ZoneOffset.UTC))) {
            throw new FileWorkflowException(409,"FILE_ARCHIVED");
        }
        if (!existing.versionId().equals(version)) throw new FileWorkflowException(409,"VERSION_CHANGED");
        if (existing.revision()!=revision) throw new FileWorkflowException(409,"RETENTION_CHANGED");
        var at=deadline==null ? null : java.time.LocalDateTime.ofInstant(deadline.truncatedTo(ChronoUnit.MICROS),ZoneOffset.UTC);
        if (at!=null && (!at.isAfter(now) || at.getYear()>9999)) throw new FileWorkflowException(422,"INVALID_INPUT");
        plans.set(file,at);
        // 不允许旧审批页批准超过新保留期的外发。修改期限、结束申请、切换索引和审计一起提交。
        search.limitProcessing(call,file,version,at);
        history.record(call,at==null?"FILE_RETENTION_CANCELLED":"FILE_RETENTION_SET",file,version,null,now);
        return plans.read(call.actorId(),file,false,false).orElseThrow();
    }

    /** 调度请求没有登录人。使用独立请求号关联同一批终止记录，绝不能把自动执行记为所有者本人的操作。 */
    public void archive(RetentionRepository.Candidate candidate) {
        users.lockOwner(candidate.owner());
        var found=plans.read(candidate.owner(),candidate.file(),true,true);
        var now=time.now();
        if (found.isEmpty() || found.get().retentionUntil()==null ||
                found.get().retentionUntil().isAfter(now.toInstant(ZoneOffset.UTC))) return;
        var plan=found.get();
        var job=new RequestContext(null,UUID.randomUUID(),null);
        checks.supersedeOnArchive(job,plan.fileId(),now);
        closure.end(job,plan.fileId(),CollaborationClosure.Cause.FILE_ARCHIVED,now);
        plans.archive(plan.fileId(),now);
        history.record(job,"FILE_ARCHIVED",plan.fileId(),plan.versionId(),null,now);
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ,readOnly=true)
    public Page<ArchivedFile> archives(RequestContext call, int page, int size) {
        access.requirePermission(call,"MANAGE_FILES");
        return plans.archives(call.actorId(),page,size);
    }

    private static FileWorkflowException missing() { return new FileWorkflowException(404,"NOT_FOUND"); }
}
