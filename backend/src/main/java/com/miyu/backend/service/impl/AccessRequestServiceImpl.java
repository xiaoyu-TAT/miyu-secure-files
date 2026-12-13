package com.miyu.backend.service.impl;

import com.miyu.backend.enums.AccessScope;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.AccessInput;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.pojo.entity.FileRow;
import com.miyu.backend.pojo.entity.Grant;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.RequestView;
import com.miyu.backend.repository.AccessRequestRepository;
import com.miyu.backend.repository.ApprovalRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.service.AccessRequestService;
import com.miyu.backend.utils.BusinessTime;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 处理申请资格、并发去重及本人和审批队列的可见范围。业务拒绝保留审计，意外错误回滚。 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
public class AccessRequestServiceImpl implements AccessRequestService {

    private final AccessRequestRepository requests;
    private final ApprovalRepository approvals;
    private final UserRepository users;
    private final FileAccessPolicy access;
    private final BusinessTime time;

    public AccessRequestServiceImpl(AccessRequestRepository requests, ApprovalRepository approvals,
            UserRepository users, FileAccessPolicy access, BusinessTime time) {
        this.requests = requests;
        this.approvals = approvals;
        this.users = users;
        this.access = access;
        this.time = time;
    }

    /** 首次查看来自指定员工。已有查看权可另申请下载；唯一索引按单项权限处理并发待审。 */
    @Override
    public UUID request(RequestContext call, UUID fileId, boolean view, boolean download, String reason) {
        if (!view && !download) throw new FileWorkflowException(400, "INVALID_INPUT");
        Account caller = users.actor(call.actorId());
        if (!caller.mayWorkWithFiles()) throw access.deny(call, "ACCESS_REQUEST_SUBMITTED", fileId, caller.id(),
                null, null, 404, "NOT_FOUND", "NOT_FOUND");
        if (!caller.permissions().contains("REQUEST_ACCESS")) throw access.deny(call, "ACCESS_REQUEST_SUBMITTED", fileId, caller.id(),
                null, null, 403, "FORBIDDEN", "NO_GRANT");
        FileRow file = access.lockedFile(call, fileId, "ACCESS_REQUEST_SUBMITTED");
        LocalDateTime observedAt = time.now();
        List<Grant> current = approvals.grants(fileId, caller.id()).stream().filter(grant -> grant.activeAt(observedAt)).toList();
        boolean owns = file.info().owner().equals(caller.id());
        boolean hasView = owns || current.stream().anyMatch(Grant::view);
        boolean hasDownload = owns || current.stream().anyMatch(Grant::download);
        // 尚无查看权时，只有文件指定的申请人可以发现该文件。对其他账号隐藏文件是否存在。
        if (!hasView && !FileAccessPolicy.isDesignated(caller, file)) {
            throw access.deny(call, "ACCESS_REQUEST_SUBMITTED", fileId, caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
        }
        // 申请人可一次申请查看和下载。只申请下载时，则必须已经能查看该文件。
        if (!view && !hasView) {
            throw access.deny(call, "ACCESS_REQUEST_SUBMITTED", fileId, caller.id(), null, null, 403, "ACCESS_REQUESTABLE", "NO_GRANT");
        }
        if ((view && hasView) || (download && hasDownload)) {
            throw access.deny(call, "ACCESS_REQUEST_SUBMITTED", fileId, caller.id(), null, null, 409, "ALREADY_AUTHORIZED", "ALREADY_AUTHORIZED");
        }
        // 例如已有查看申请待审，再提交“查看和下载”也会冲突。返回原申请编号，方便前端定位进度。
        Optional<String> pending = requests.pending(fileId, caller.id(), view, download);
        if (pending.isPresent()) {
            throw access.deny(call, "ACCESS_REQUEST_DUPLICATE", fileId, caller.id(), UUID.fromString(pending.get()),
                    null, 409, "REQUEST_PENDING", "REQUEST_PENDING");
        }
        AccessInput.validateReason(reason, true);
        UUID request = UUID.randomUUID();
        requests.insert(request, fileId, caller.id(), view, download, reason, observedAt);
        access.audit(call, "ACCESS_REQUEST_SUBMITTED", "SUCCESS", fileId, caller.id(), request, null, null);
        return request;
    }

    /** 按申请状态和范围读取分页数据。本人记录需要文件功能，审批队列需要审批权限，未知状态返回 400。 */
    @Override
    public Page<RequestView> requests(RequestContext call, AccessScope scope, String status, UUID file, int page, int size) {
        if (status != null && !List.of("PENDING", "APPROVED", "REJECTED").contains(status)) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        boolean review = scope == AccessScope.REVIEW;
        access.requirePermission(call, review ? "APPROVE_ACCESS" : "MANAGE_FILES");
        // 先校验队列权限。文件条件只用于查看本人申请，避免参数错误掩盖拒绝结果。
        if (review && file != null) throw new FileWorkflowException(400, "INVALID_INPUT");
        return requests.requests(call.actorId(), review, status, file, page, size);
    }

    /** 从当前权限推断审批视角。普通用户还须具备文件功能，仓库只返回其本人的申请。 */
    @Override
    public RequestView detail(RequestContext call, UUID id) {
        var permissions = users.permissions(call.actorId());
        boolean review = permissions.contains("APPROVE_ACCESS");
        if (!review && !permissions.contains("MANAGE_FILES")) throw new FileWorkflowException(403, "FORBIDDEN");
        return requests.request(call.actorId(), id, review);
    }

    /** 提交成功后固定按本人身份回读新申请。即使申请人兼具审批权，也不能用此入口读取他人信息。 */
    @Override
    public RequestView submitted(RequestContext call, UUID id) {
        return requests.request(call.actorId(), id, false);
    }
}
