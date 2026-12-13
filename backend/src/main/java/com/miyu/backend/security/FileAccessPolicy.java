package com.miyu.backend.security;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.ClassificationAudit;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.pojo.entity.FileRow;
import com.miyu.backend.pojo.entity.Grant;
import com.miyu.backend.repository.ApprovalRepository;
import com.miyu.backend.repository.AuditEventRepository;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.utils.BusinessTime;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 共用的文件授权判断与拒绝审计。由服务在同一事务中调用，查询只读取直接授权，不接受分享凭据。 */
@Component
@Profile("mysql")
public class FileAccessPolicy {

    private final UserRepository users;
    private final FileRepository files;
    private final ApprovalRepository approvals;
    private final AuditEventRepository events;
    private final BusinessTime time;

    public FileAccessPolicy(UserRepository users, FileRepository files, ApprovalRepository approvals,
            AuditEventRepository events, BusinessTime time) {
        this.users = users;
        this.files = files;
        this.approvals = approvals;
        this.events = events;
        this.time = time;
    }

    /** 工作台菜单不会取代服务端校验。只按当前在职账号的最新角色权限判断。 */
    public void requirePermission(RequestContext call, String... required) {
        if (!users.permissions(call.actorId()).containsAll(List.of(required))) {
            throw new FileWorkflowException(403, "FORBIDDEN");
        }
    }

    public Account requireUploadActor(RequestContext call, String action) {
        Account owner = users.actor(call.actorId());
        if (!owner.mayWorkWithFiles() || !owner.permissions().contains("UPLOAD_FILES")) {
            throw deny(call, action, null, owner.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        return owner;
    }

    /** 锁住当前文件。不可见和不存在对外返回一致，内部保留拒绝事件。 */
    public FileRow lockedFile(RequestContext call, UUID file, String action) {
        return files.findLockedFile(file)
                .orElseThrow(() -> deny(call, action, file, call.actorId(), null, null, 404, "NOT_FOUND", "NOT_FOUND"));
    }

    /** 分别检查查看与下载。返回本次使用的授权记录，所有者通过时返回空值。 */
    public Grant checkRead(RequestContext call, Account caller, FileRow file, boolean download) {
        // 角色失去文件功能后，旧所有权与 ACL 继续保存，但本次访问与原先无可见范围时同样返回 404。
        if (!caller.mayWorkWithFiles()) throw deny(call, download ? "FILE_DOWNLOAD" : "FILE_VIEW",
                file.info().id(), caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
        if (file.info().owner().equals(caller.id())) return null;
        LocalDateTime now = time.now();
        UUID fileId = file.info().id();
        String action = download ? "FILE_DOWNLOAD" : "FILE_VIEW";
        List<Grant> grants = approvals.grants(fileId, caller.id());
        Optional<Grant> view = activeView(grants, now);
        Optional<Grant> downloadGrant = grants.stream().filter(grant -> grant.download() && grant.activeAt(now)).findFirst();
        if (view.isPresent() && (!download || downloadGrant.isPresent())) {
            return download ? downloadGrant.orElseThrow() : view.get();
        }
        // 可发现范围来自已获查看权或单人申请资格，审计员和管理员身份本身不扩大该范围。
        if (view.isEmpty() && !isDesignated(caller, file)) {
            throw deny(call, action, fileId, caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
        }
        boolean missingDownload = view.isPresent();
        Optional<Grant> historical = grants.stream().filter(grant -> !grant.activeAt(now)
                && (missingDownload ? grant.download() : grant.view())).findFirst();
        if (historical.isPresent()) {
            Grant grant = historical.get();
            String reason = grant.deniedReason();
            audit(call, action, "DENIED", fileId, caller.id(), grant.request(), grant.id(), reason);
            if (!caller.permissions().contains("REQUEST_ACCESS")) {
                throw new FileWorkflowException(403, reason, Map.of("reasonCode", reason));
            }
            throw new FileWorkflowException(403, reason, Map.of("reasonCode", reason, "requestablePermissions",
                    missingDownload ? List.of("DOWNLOAD") : List.of("VIEW", "DOWNLOAD")));
        }
        if (missingDownload && caller.permissions().contains("REQUEST_ACCESS")) {
            audit(call, action, "DENIED", fileId, caller.id(), null, null, "DOWNLOAD_NOT_GRANTED");
            throw new FileWorkflowException(403, "DOWNLOAD_NOT_GRANTED",
                    Map.of("reasonCode", "DOWNLOAD_NOT_GRANTED", "requestablePermissions", List.of("DOWNLOAD")));
        }
        throw deny(call, action, fileId, caller.id(), null, null, 403,
                missingDownload ? "DOWNLOAD_NOT_GRANTED" : "ACCESS_REQUESTABLE",
                missingDownload ? "DOWNLOAD_NOT_GRANTED" : "NO_GRANT");
    }

    public boolean canManage(Account caller, FileRow file, LocalDateTime observedAt) {
        return file.info().owner().equals(caller.id()) || approvals.grants(file.info().id(), caller.id()).stream()
                .anyMatch(grant -> grant.manage() && grant.activeAt(observedAt));
    }

    public static Optional<Grant> activeView(List<Grant> grants, LocalDateTime observedAt) {
        return grants.stream().filter(grant -> grant.view() && grant.activeAt(observedAt)).findFirst();
    }

    public static boolean isDesignated(Account caller, FileRow file) {
        return caller.mayWorkWithFiles() && caller.permissions().contains("REQUEST_ACCESS") && caller.id().equals(file.applicant());
    }

    public void auditRead(RequestContext call, UUID file, Grant grant, String action) {
        audit(call, action, "SUCCESS", file, call.actorId(), grant == null ? null : grant.request(),
                grant == null ? null : grant.id(), grant == null ? "BASE_ACCESS" : "ACL_ACTIVE");
    }

    /** 已知业务拒绝在抛出前写审计。外层事务保留这条记录，404 响应不附加内部原因。 */
    public FileWorkflowException deny(RequestContext call, String action, UUID file, UUID subject, UUID request, UUID grant,
                                       int status, String code, String reason) {
        audit(call, action, "DENIED", file, subject, request, grant, reason);
        if ("REQUEST_PENDING".equals(code)) return new FileWorkflowException(status, code,
                Map.of("accessRequestId", request, "requestStatus", "PENDING"));
        if ("ACCESS_REQUESTABLE".equals(code)) return new FileWorkflowException(status, code,
                Map.of("reasonCode", reason, "requestablePermissions", List.of("VIEW", "DOWNLOAD")));
        return new FileWorkflowException(status, code, reason == null || status == 404 ? Map.of() : Map.of("reasonCode", reason));
    }

    public void audit(RequestContext call, String action, String outcome, UUID file, UUID subject, UUID request, UUID grant, String reason) {
        audit(call, action, outcome, file, subject, request, grant, reason, null);
    }

    public void audit(RequestContext call, String action, String outcome, UUID file, UUID subject, UUID request, UUID grant, String reason,
                       ClassificationAudit classification) {
        events.append(call, action, outcome, file, subject, request, grant, reason, classification, time.now());
    }
}
