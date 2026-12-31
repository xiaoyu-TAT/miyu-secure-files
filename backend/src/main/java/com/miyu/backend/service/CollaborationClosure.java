package com.miyu.backend.service;

import com.miyu.backend.search.SearchLifecycle;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.AccessRequestRepository;
import com.miyu.backend.repository.ApprovalRepository;
import com.miyu.backend.repository.FileReviewRepository;
import com.miyu.backend.repository.LifecycleRepository;
import com.miyu.backend.security.FileAccessPolicy;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 换版、回收、归档都必须终止旧的协作入口。只在调用者持有文件行锁的写入事务中执行。
 * 如果任何一笔授权或审计写入失败，整个状态变更都要回滚，不能留下部分终止的文件。
 */
@Component
@Profile("mysql")
public class CollaborationClosure {
    public enum Cause {
        VERSION_CHANGED("文件已换版",false),
        LEVEL_RAISED("文件密级已提高，请按新版本重新申请",true),
        FILE_TRASHED("文件已移入回收站",true),
        FILE_ARCHIVED("文件已到保留期限",true);

        final String message;
        final boolean revoke;
        Cause(String message,boolean revoke) { this.message=message; this.revoke=revoke; }
    }

    private final SearchLifecycle search;
    private final LifecycleRepository history;
    private final FileReviewRepository reviews;
    private final ApprovalRepository grants;
    private final AccessRequestRepository requests;
    private final FileAccessPolicy access;

    public CollaborationClosure(LifecycleRepository history, FileReviewRepository reviews,
                                ApprovalRepository grants, AccessRequestRepository requests, FileAccessPolicy access, SearchLifecycle search) {
        this.search=search;
        this.history=history;
        this.reviews=reviews;
        this.grants=grants;
        this.requests=requests;
        this.access=access;
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public void end(RequestContext call, UUID file, Cause cause, LocalDateTime now) {
        search.invalidate(call,file,cause.name());
        history.retireShares(call,file,cause.name(),now);
        reviews.closePending(call,file,null,cause.name(),now);
        for (var pending:requests.pendingFor(file,null)) {
            if (requests.finish(pending.id(),false,cause.message,now)) {
                access.audit(call,"ACCESS_REQUEST_CLOSED","SUCCESS",file,pending.applicant(),pending.id(),null,cause.name());
            }
        }
        if (!cause.revoke) return;
        // 所有授权以同一观察时刻判断。某个授权在批量记账期间自然到期也不能漏掉本次撤销依据。
        for (var grant:grants.acl(file,null,now)) {
            if (!"ACTIVE".equals(grant.status())) continue;
            grants.revoke(grant.id(),now);
            access.audit(call,"ACL_REVOKED","SUCCESS",file,grant.subjectId(),grant.accessRequestId(),grant.id(),cause.name());
        }
    }
}
