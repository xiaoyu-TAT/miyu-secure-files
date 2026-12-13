package com.miyu.backend.service.impl;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.AccessInput;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.pojo.entity.FileRow;
import com.miyu.backend.pojo.entity.RequestRow;
import com.miyu.backend.pojo.vo.AclView;
import com.miyu.backend.pojo.vo.Decision;
import com.miyu.backend.repository.AccessRequestRepository;
import com.miyu.backend.repository.ApprovalRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.security.ShareAuthority;
import com.miyu.backend.service.ApprovalService;
import com.miyu.backend.utils.BusinessTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 在同一事务中批复申请、维护直接授权和记录审计。业务拒绝保留审计，意外错误回滚。 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
public class ApprovalServiceImpl implements ApprovalService {

    private final AccessRequestRepository requests;
    private final ApprovalRepository approvals;
    private final UserRepository users;
    private final FileAccessPolicy access;
    private final ShareAuthority shareAuthority;
    private final BusinessTime time;

    public ApprovalServiceImpl(AccessRequestRepository requests, ApprovalRepository approvals,
            UserRepository users, FileAccessPolicy access, ShareAuthority shareAuthority, BusinessTime time) {
        this.requests = requests;
        this.approvals = approvals;
        this.users = users;
        this.access = access;
        this.shareAuthority = shareAuthority;
        this.time = time;
    }

    /**
     * 批复和审批产生的 ACL 在同一事务提交。传入空截止时间表示调用方省略该字段，
     * 默认 7 天；显式 JSON null 应由 HTTP DTO 在进入本服务之前拒绝。
     */
    @Override
    public Decision decide(RequestContext call, UUID requestId, boolean approve, Instant expiresAt, String reason) {
        Account admin = users.actor(call.actorId());
        if (!admin.permissions().contains("APPROVE_ACCESS")) {
            throw access.deny(call, "ACCESS_DECISION", null, admin.id(), requestId, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        RequestRow initial = findRequest(call, requestId);
        FileRow file = access.lockedFile(call, initial.file(), "ACCESS_DECISION");
        RequestRow request = findRequest(call, requestId);
        if (admin.id().equals(request.applicant())) {
            throw access.deny(call, "ACCESS_SELF_APPROVAL_DENIED", request.file(), request.applicant(), requestId,
                    null, 403, "SELF_APPROVAL_FORBIDDEN", "SELF_APPROVAL_FORBIDDEN");
        }
        if (!"PENDING".equals(request.status())) {
            throw access.deny(call, "ACCESS_DECISION_DUPLICATE", request.file(), request.applicant(), requestId,
                    null, 409, "REQUEST_DECIDED", "REQUEST_DECIDED");
        }
        LocalDateTime now = time.now();
        // REQUEST_ACCESS 约束新的提交。待审申请已经登记，只在批准时复核在职、文件功能及对应文件范围。
        boolean eligible = request.view() ? request.applicant().equals(file.applicant()) && users.canReceiveGrant(request.applicant())
                : users.canReceiveGrant(request.applicant()) && users.active(request.applicant()) && approvals.grants(request.file(), request.applicant()).stream()
                        .anyMatch(grant -> grant.view() && grant.activeAt(now));
        if (approve && !eligible) {
            throw access.deny(call, "ACCESS_DECISION", request.file(), request.applicant(), requestId,
                    null, 409, "STATE_CONFLICT", null);
        }

        AccessInput.validateReason(reason, !approve);
        Instant decidedAt = now.toInstant(ZoneOffset.UTC);
        Instant expiry = approve ? calculateExpiry(expiresAt, decidedAt) : null;
        String status = approve ? "APPROVED" : "REJECTED";
        UUID grant = approve ? UUID.randomUUID() : null;
        requests.decide(requestId, status, admin.id(), now, reason);
        if (approve) {
            shareAuthority.afterAuthorityChange(call, request.file(), file.info().owner(), request.applicant(), null, now);
            approvals.grant(grant, request, admin.id(), requestId, now, expiry);
        }
        access.audit(call, approve ? "ACCESS_REQUEST_APPROVED" : "ACCESS_REQUEST_REJECTED", "SUCCESS", request.file(),
                request.applicant(), requestId, grant, null);
        return new Decision(requestId, status, grant, expiry);
    }

    /** 撤销只改变指定的直接 ACL 和首次撤销的审计。审批历史和其他授权来源保持独立。 */
    @Override
    public void revoke(RequestContext call, UUID fileId, UUID grantId) {
        Account caller = users.actor(call.actorId());
        FileRow file = access.lockedFile(call, fileId, "ACL_REVOKED");
        LocalDateTime observedAt = time.now();
        if (!caller.mayWorkWithFiles() || !access.canManage(caller, file, observedAt)) {
            throw access.deny(call, "ACL_REVOKED", fileId, caller.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        var target = approvals.target(grantId, fileId)
                .orElseThrow(() -> access.deny(call, "ACL_REVOKED", fileId, caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND"));
        if (target.revokedAt() == null) {
            approvals.revoke(grantId, observedAt);
            access.audit(call, "ACL_REVOKED", "SUCCESS", fileId, target.subject(), target.request(), grantId, null);
            shareAuthority.afterAuthorityChange(call, fileId, file.info().owner(), target.subject(), grantId, observedAt);
        }
    }


    /** ACL 管理权不附带查看正文。查询和撤权共用所有者或显式 MANAGE_ACL 判断。 */
    @Override
    public List<AclView> acl(RequestContext call, UUID fileId) {
        Account caller = users.actor(call.actorId());
        if (!caller.mayWorkWithFiles() || !access.canManage(caller, access.lockedFile(call, fileId, "ACL_VIEW"), time.now())) {
            throw access.deny(call, "ACL_VIEW", fileId, caller.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        return approvals.acl(fileId);
    }

    private RequestRow findRequest(RequestContext call, UUID request) {
        return requests.findRequest(request)
                .orElseThrow(() -> access.deny(call, "ACCESS_DECISION", null, null, request, null, 404, "NOT_FOUND", "NOT_FOUND"));
    }

    private static Instant calculateExpiry(Instant requested, Instant now) {
        if (requested == null) return now.plus(Duration.ofDays(APPROVAL_DEFAULT_DAYS));
        Instant expiry = requested.truncatedTo(ChronoUnit.MICROS);
        if (!expiry.isAfter(now) || expiry.isAfter(now.plus(Duration.ofDays(30)))) {
            throw new FileWorkflowException(422, "ACL_EXPIRY_INVALID");
        }
        return expiry;
    }
}
