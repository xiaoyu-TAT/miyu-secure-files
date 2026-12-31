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
import com.miyu.backend.security.GrantCoverage;
import com.miyu.backend.security.ShareAuthority;
import com.miyu.backend.service.ApprovalService;
import com.miyu.backend.utils.BusinessTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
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
     * 默认 7 天；显式 JSON null 由审批控制器在进入本服务前拒绝。
     */
    @Override
    public Decision decide(RequestContext call, UUID requestId, boolean approve, Instant expiresAt, String reason,
                           Instant confirmDownloadUntil, Set<String> expectedGrantPermissions) {
        Account admin = users.lockForAuthorization(call.actorId());
        if (!admin.permissions().contains("APPROVE_ACCESS")) {
            throw access.deny(call, "ACCESS_DECISION", null, admin.id(), requestId, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        // 第一次查询用于确定要锁哪份文件。等待锁时申请可能已被另一位审批人处理，加锁后必须重新读取状态。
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
        var coverage = GrantCoverage.at(approvals.grants(request.file(), request.applicant()), now);
        boolean eligible = users.canReceiveGrant(request.applicant()) && users.active(request.applicant())
                && (request.view() ? request.applicant().equals(file.applicant()) : coverage.view() != null);
        if (approve && !eligible) {
            throw access.deny(call, "ACCESS_DECISION", request.file(), request.applicant(), requestId,
                    null, 409, "STATE_CONFLICT", null);
        }

        // 在待审期间所有者可能另外授权。批复只补缺失的动作，不能延长先前获批的权利。
        boolean addView = request.view() && coverage.view() == null;
        boolean addDownload = request.download() && coverage.download() == null;
        if (approve && !addView && !addDownload) {
            throw access.deny(call, "ACCESS_DECISION", request.file(), request.applicant(), requestId,
                    null, 409, "ALREADY_AUTHORIZED", "ALREADY_AUTHORIZED");
        }
        if (approve && addView && coverage.restoredDownload() != null
                && !coverage.restoredDownload().equals(confirmDownloadUntil)) {
            throw access.deny(call, "ACCESS_DECISION", request.file(), request.applicant(), requestId,
                    null, 409, "DOWNLOAD_CONFIRMATION_REQUIRED", "DOWNLOAD_CONFIRMATION_REQUIRED");
        }

        // 只把客户端提交的动作当作核对条件。权限必须由锁内重新计算，不能按客户端的选择直接写入。
        // 例如主管看到只补下载，期间手工查看权到期，此时新增查看必须重新请主管核对。
        if (approve) {
            Set<String> proposed = addView ? (addDownload ? Set.of("VIEW", "DOWNLOAD") : Set.of("VIEW"))
                    : Set.of("DOWNLOAD");
            if (!proposed.equals(expectedGrantPermissions)) {
                throw access.deny(call, "ACCESS_DECISION", request.file(), request.applicant(), requestId,
                        null, 409, "GRANT_SCOPE_CHANGED", "GRANT_SCOPE_CHANGED");
            }
        }
        AccessInput.validateReason(reason, !approve);
        Instant decidedAt = now.toInstant(ZoneOffset.UTC);
        Instant expiry = approve ? calculateExpiry(expiresAt, decidedAt) : null;
        String status = approve ? "APPROVED" : "REJECTED";
        UUID grant = approve ? UUID.randomUUID() : null;
        requests.decide(requestId, status, admin.id(), now, reason);
        if (approve) {
            // 先检查旧授权是否中断，再新建授权。否则补发的权限可能掩盖中断，让已失效的分享重新可用。
            shareAuthority.afterAuthorityChange(call, request.file(), file.info().owner(), request.applicant(), null, now);
            approvals.grant(grant, new RequestRow(request.file(), request.applicant(), addView, addDownload,
                    request.status()), admin.id(), requestId, now, expiry);
        }
        access.audit(call, approve ? "ACCESS_REQUEST_APPROVED" : "ACCESS_REQUEST_REJECTED", "SUCCESS", request.file(),
                request.applicant(), requestId, grant, null);
        return new Decision(requestId, status, grant, expiry);
    }

    /**
     * 手工授权不伪造申请单。文件行锁将检查、授予和待审关闭串行化，审批人只会看到剩余动作。
     * 新有效期仅用于新增的权限，不会覆盖另一份有效 ACL 的期限。
     */
    @Override
    public AclView grant(RequestContext call, UUID fileId, UUID subject, boolean download, Instant expiresAt,
                         Instant confirmDownloadUntil) {
        // 岗位调整先锁账号。读写同样遵循账号、文件的顺序，持共享锁保留本次决定所依据的岗位。
        Account actor = users.lockForAuthorization(call.actorId());
        FileRow file = access.lockedFile(call, fileId, "ACL_GRANTED");
        LocalDateTime now = time.now();
        if (!actor.mayWorkWithFiles() || !access.canManage(actor, file, now) || subject.equals(actor.id())
                || subject.equals(file.info().owner())) {
            throw access.deny(call, "ACL_GRANTED", fileId, actor.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        if (!users.active(subject) || !users.canReceiveGrant(subject)) {
            throw access.deny(call, "ACL_GRANTED", fileId, subject, null, null, 409, "STATE_CONFLICT", "RECIPIENT_INACTIVE");
        }
        var existing = GrantCoverage.at(approvals.grants(fileId, subject), now);
        boolean addView = existing.view() == null;
        boolean addDownload = download && existing.download() == null;
        if (!addView && !addDownload) {
            throw access.deny(call, "ACL_GRANTED", fileId, subject, null, null, 409, "ALREADY_AUTHORIZED", "ALREADY_AUTHORIZED");
        }
        Instant until = calculateExpiry(expiresAt, now.toInstant(ZoneOffset.UTC));
        if (!file.info().owner().equals(actor.id())) {
            // 转授需要同时拥有管理、查看和相应动作，且期限够长。补查看也不能绕过下载的转授权检查。
            var rights = approvals.grants(fileId, actor.id());
            var own = GrantCoverage.at(rights, now);
            var limit = LocalDateTime.ofInstant(until, ZoneOffset.UTC);
            if (rights.stream().noneMatch(g -> g.manage() && g.activeAt(now) && !g.expiry().isBefore(limit))
                    || own.view() == null || own.view().expiry().isBefore(limit)
                    || ((download || existing.restoredDownload() != null)
                        && (own.download() == null || own.download().expiry().isBefore(limit)))) {
                throw access.deny(call, "ACL_GRANTED", fileId, subject, null, null, 403, "DELEGATION_LIMIT", "DELEGATION_LIMIT");
            }
        }
        if (existing.restoredDownload() != null && !existing.restoredDownload().equals(confirmDownloadUntil)) {
            throw access.deny(call, "ACL_GRANTED", fileId, subject, null, null, 409,
                    "DOWNLOAD_CONFIRMATION_REQUIRED", "DOWNLOAD_CONFIRMATION_REQUIRED");
        }

        shareAuthority.afterAuthorityChange(call, fileId, file.info().owner(), subject, null, now);
        UUID grant = UUID.randomUUID();
        approvals.grant(grant, new RequestRow(fileId, subject, addView, addDownload, null),
                actor.id(), null, now, until);
        // 一旦已另行开通查看权，就不再要求对方申请。以后撤掉授权也不能把原交接重新发一遍。
        if (addView) requests.finishNotice(file, subject);
        access.audit(call, "ACL_GRANTED", "SUCCESS", fileId, subject, null, grant, null);
        // 全部满足才关闭申请。部分满足的申请仍由审批人决定是否批准其余权限。
        for (var pending : requests.pendingFor(fileId, subject)) {
            if ((!pending.download() || download || existing.download() != null)
                    && requests.finish(pending.id(), false, "已另行授权", now)) {
                access.audit(call, "ACCESS_REQUEST_CLOSED", "SUCCESS", fileId, subject, pending.id(), grant, "GRANT_COVERED");
            }
        }
        return approvals.acl(fileId).stream().filter(row -> row.id().equals(grant)).findFirst().orElseThrow();
    }

    /** 撤销只改变指定的直接 ACL 和首次撤销的审计。审批历史和其他授权来源保持独立。 */
    @Override
    public void revoke(RequestContext call, UUID fileId, UUID grantId) {
        Account caller = users.lockForAuthorization(call.actorId());
        FileRow file = access.lockedFile(call, fileId, "ACL_REVOKED");
        LocalDateTime observedAt = time.now();
        if (!caller.mayWorkWithFiles() || !access.canManage(caller, file, observedAt)) {
            throw access.deny(call, "ACL_REVOKED", fileId, caller.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        var target = approvals.target(grantId, fileId)
                .orElseThrow(() -> access.deny(call, "ACL_REVOKED", fileId, caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND"));
        if (target.revokedAt() == null) {
            // 先登记撤销时间，随后核对该账号发出的分享。若还有其他连续有效的授权，分享可继续生效。
            approvals.revoke(grantId, observedAt);
            access.audit(call, "ACL_REVOKED", "SUCCESS", fileId, target.subject(), target.request(), grantId, null);
            shareAuthority.afterAuthorityChange(call, fileId, file.info().owner(), target.subject(), grantId, observedAt);
        }
    }


    /** ACL 管理权不附带查看正文。查询和撤权共用所有者或显式 MANAGE_ACL 判断。 */
    @Override
    public List<AclView> acl(RequestContext call, UUID fileId) {
        return approvals.acl(fileId, null, access.requireAclRead(call, fileId).observedAt());
    }

    /** 读取决定所需的原申请信息。申请不存在时记录拒绝原因并返回 404。 */
    private RequestRow findRequest(RequestContext call, UUID request) {
        return requests.findRequest(request)
                .orElseThrow(() -> access.deny(call, "ACCESS_DECISION", null, null, request, null, 404, "NOT_FOUND", "NOT_FOUND"));
    }

    /** 将截止时刻截到数据库的微秒精度。省略时默认 7 天，指定时须晚于审批时刻且不超过 30 天，否则返回 422。 */
    private static Instant calculateExpiry(Instant requested, Instant now) {
        if (requested == null) return now.plus(Duration.ofDays(APPROVAL_DEFAULT_DAYS));
        Instant expiry = requested.truncatedTo(ChronoUnit.MICROS);
        if (!expiry.isAfter(now) || expiry.isAfter(now.plus(Duration.ofDays(30)))) {
            throw new FileWorkflowException(422, "ACL_EXPIRY_INVALID");
        }
        return expiry;
    }
}
