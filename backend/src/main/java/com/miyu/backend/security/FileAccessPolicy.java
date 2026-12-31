package com.miyu.backend.security;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.ClassificationAudit;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.pojo.entity.FileRow;
import com.miyu.backend.pojo.entity.Grant;
import com.miyu.backend.repository.ApprovalRepository;
import com.miyu.backend.repository.AccessRequestRepository;
import com.miyu.backend.storage.UploadPolicy;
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
    private final AccessRequestRepository requests;

    public FileAccessPolicy(UserRepository users, FileRepository files, ApprovalRepository approvals,
            AuditEventRepository events, BusinessTime time, AccessRequestRepository requests) {
        this.requests = requests;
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

    /** 读取当前操作者。只有同时具备文件和上传功能才返回账号，否则记录对应动作的拒绝事件并返回 403。 */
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

    /** 主动作使用的授权与同时需要的查看授权。所有者凭所有关系访问，两项均为空。 */
    public record ReadAccess(Grant source, Grant view) {}

    /** 所有读取入口先判断可发现性，只有当前可申请的用户才会取得申请提示。 */
    public ReadAccess checkRead(RequestContext call, Account caller, FileRow file, String action,
                                boolean download, LocalDateTime now) {
        return checkRead(call, caller, file, action, download, now, file.info().versionId());
    }

    /** 请求历史版本时仍按文件级当前授权决定，拒绝事件记录请求的版本，不能记成当前正文。 */
    public ReadAccess checkRead(RequestContext call, Account caller, FileRow file, String action,
                                boolean download, LocalDateTime now, UUID requestedVersion) {
        UUID fileId = file.info().id();
        if (!caller.mayWorkWithFiles()) throw deny(call, action, fileId, caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
        if (file.info().owner().equals(caller.id())) return new ReadAccess(null, null);
        List<Grant> grants = approvals.grants(fileId, caller.id());
        var coverage = GrantCoverage.at(grants, now);
        if (coverage.view() != null && (!download || coverage.download() != null)) {
            return new ReadAccess(download ? coverage.download() : coverage.view(), coverage.view());
        }
        if (coverage.view() == null && !isDesignated(caller, file)) {
            throw deny(call, action, fileId, caller.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
        }

        boolean missingDownload = coverage.view() != null;
        // 保留真实拒绝原因，即使另一项权限仍在生效，这次没有通过的权限也不能从事件中消失。
        Grant old = grants.stream().filter(g -> !g.activeAt(now) && (missingDownload ? g.download() : g.view()))
                .findFirst().orElse(null);
        String code = old != null ? old.deniedReason() : missingDownload ? "DOWNLOAD_NOT_GRANTED" : "ACCESS_REQUESTABLE";
        String reason = "ACCESS_REQUESTABLE".equals(code) ? "NO_GRANT" : code;
        events.append(call, action, "DENIED", fileId, caller.id(), old == null ? null : old.request(),
                old == null ? null : old.id(), reason, null, now, requestedVersion, null, coverage.view());
        if (!caller.permissions().contains("REQUEST_ACCESS")) {
            throw new FileWorkflowException(403, code, Map.of("reasonCode", reason));
        }
        throw requestable(caller, file, coverage, code, reason);
    }

    /** 供详情、失效正文入口和错误申请共用。无资格及 404 路径禁止调用，防止披露额外元信息。 */
    public FileWorkflowException requestable(Account caller, FileRow file, GrantCoverage current, String code, String reason) {
        UUID id = file.info().id();
        var options = current.options(requests.pending(id, caller.id(), true, false).isPresent(),
                requests.pending(id, caller.id(), false, true).isPresent());
        var details = new java.util.HashMap<String, Object>();
        details.put("reasonCode", reason);
        details.put("requestOptions", options);
        details.put("requestablePermissions", options.stream().flatMap(List::stream).distinct().toList());
        if (current.restoredDownload() != null) details.put("downloadRestoresUntil", current.restoredDownload());
        if (file.info().versionId() != null) {
            details.put("previewAvailable", UploadPolicy.canPreview(files.contentVersion(id, file.info().versionId()).mediaType()));
        }
        return new FileWorkflowException(403, code, details);
    }

    /** 判断是否为文件所有者或持有生效中的 MANAGE_ACL 授权。调用方仍需先检查文件工作台资格。 */
    public boolean canManage(Account caller, FileRow file, LocalDateTime observedAt) {
        return file.info().owner().equals(caller.id()) || approvals.grants(file.info().id(), caller.id()).stream()
                .anyMatch(grant -> grant.manage() && grant.activeAt(observedAt));
    }

    /** 文件锁内确定的授权查阅范围。列表和成员汇总均以该时刻为准，不授予正文读取能力。 */
    public record AclRead(FileRow file, LocalDateTime observedAt) {}

    /** 先核对文件功能，再锁住有效文件。无管理权时沿用授权列表的拒绝审计，不查询目标成员。 */
    public AclRead requireAclRead(RequestContext call, UUID fileId) {
        var caller = users.lockForAuthorization(call.actorId());
        if (caller.mayWorkWithFiles()) {
            var file = lockedFile(call, fileId, "ACL_VIEW");
            var observed = time.now();
            if (canManage(caller, file, observed)) return new AclRead(file, observed);
        }
        throw deny(call, "ACL_VIEW", fileId, caller.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
    }

    /** 筛出在指定时刻仍有效的第一份查看授权。下载或管理授权本身不能代替查看权。 */
    public static Optional<Grant> activeView(List<Grant> grants, LocalDateTime observedAt) {
        return grants.stream().filter(grant -> grant.view() && grant.activeAt(observedAt)).findFirst();
    }

    /** 核对当前用户是否能发起首次申请。除被所有者指定外，还必须保有文件与权限申请功能。 */
    public static boolean isDesignated(Account caller, FileRow file) {
        return caller.mayWorkWithFiles() && caller.permissions().contains("REQUEST_ACCESS") && caller.id().equals(file.applicant());
    }

    /** 直接读取成功后，单条事件保留当前版本和两种动作的来源。不能将详情读取视为正文预览。 */
    public void auditRead(RequestContext call, UUID file, UUID version, Integer page, ReadAccess rights, String action) {
        Grant grant = rights.source();
        events.append(call, action, "SUCCESS", file, call.actorId(), grant == null ? null : grant.request(),
                grant == null ? null : grant.id(), grant == null ? "BASE_ACCESS" : "ACL_ACTIVE",
                null, time.now(), version, page, rights.view());
    }

    /** 访问已获准，后续格式、页码或生成失败时仍能从事件追到当时的版本与授权。 */
    public void auditReadProblem(RequestContext call, UUID file, UUID version, ReadAccess rights,
                                 String action, FileWorkflowException problem) {
        Grant grant = rights.source();
        events.append(call, action, problem.status() >= 500 ? "FAILURE" : "DENIED", file, call.actorId(),
                grant == null ? null : grant.request(), grant == null ? null : grant.id(), problem.code(),
                null, time.now(), version, null, rights.view());
    }

    /** 已知业务拒绝在抛出前写审计。外层事务保留这条记录，404 响应不附加内部原因。 */
    public FileWorkflowException deny(RequestContext call, String action, UUID file, UUID subject, UUID request, UUID grant,
                                       int status, String code, String reason) {
        audit(call, action, "DENIED", file, subject, request, grant, reason);
        if ("REQUEST_PENDING".equals(code)) return new FileWorkflowException(status, code,
                Map.of("accessRequestId", request, "requestStatus", "PENDING"));
        return new FileWorkflowException(status, code, reason == null || status == 404 ? Map.of() : Map.of("reasonCode", reason));
    }

    /** 记录普通文件和权限事件。request 指业务申请单，当前请求追踪号由 call 另行提供。 */
    public void audit(RequestContext call, String action, String outcome, UUID file, UUID subject, UUID request, UUID grant, String reason) {
        audit(call, action, outcome, file, subject, request, grant, reason, null);
    }

    /** 在业务事务中附上服务端事件时间。上传与分级事件可同时写入建议状态和最终密级。 */
    public void audit(RequestContext call, String action, String outcome, UUID file, UUID subject, UUID request, UUID grant, String reason,
                       ClassificationAudit classification) {
        events.append(call, action, outcome, file, subject, request, grant, reason, classification, time.now());
    }
}
