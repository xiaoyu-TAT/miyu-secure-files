package com.miyu.backend.service.impl;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.Dashboard;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.RequestNotice;
import com.miyu.backend.pojo.vo.InvitationNotice;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.FolderSegment;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.repository.WorkspaceRepository;
import com.miyu.backend.search.AiProcessing;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.security.WorkspacePolicy;
import com.miyu.backend.service.WorkspaceService;
import com.miyu.backend.utils.BusinessTime;
import java.time.Instant;
import java.time.LocalDateTime;
import com.miyu.backend.repository.FileReviewRepository;
import com.miyu.backend.repository.InvitationRepository;
import com.miyu.backend.security.ShareAuthority;
import java.util.stream.Collectors;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 本人的目录与快捷入口。结构写入统一先锁所有者，防止同层重名和并发交叉移动形成环。
 * 文件授权、版本及邀请使用稳定的文件编号，改名或移动均不复制它们。
 */
@Service
@Profile("mysql")
@Transactional(isolation=Isolation.READ_COMMITTED, noRollbackFor=FileWorkflowException.class)
public class WorkspaceServiceImpl implements WorkspaceService {
    private final WorkspaceRepository workspace;
    private final WorkspacePolicy policy;
    private final FileRepository files;
    private final UserRepository users;
    private final FileAccessPolicy access;
    private final BusinessTime time;
    private final FileReviewRepository reviews;
    private final InvitationRepository inbox;
    private final ShareAuthority authority;
    private final AiProcessing processing;

    public WorkspaceServiceImpl(WorkspaceRepository workspace, WorkspacePolicy policy, FileRepository files,
                                UserRepository users, FileAccessPolicy access, BusinessTime time,
                                FileReviewRepository reviews, InvitationRepository inbox, ShareAuthority authority, AiProcessing processing) {
        this.processing=processing;
        this.reviews=reviews;
        this.inbox=inbox;
        this.authority=authority;
        this.workspace = workspace;
        this.policy = policy;
        this.files = files;
        this.users = users;
        this.access = access;
        this.time = time;
    }

    /**
     * 提醒的权限、菜单、数量和文件名须来自同一快照。审批不代表文件可读，个人提醒也不能泄露审批队列规模。
     * 隐藏某个菜单后跳过该组查询，保留的直接业务入口仍由各自服务独立鉴权。
     */
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    public Dashboard dashboard(RequestContext call, String view) {
        boolean detail = "DETAIL".equals(view);
        if (!detail && !"SUMMARY".equals(view)) throw new FileWorkflowException(400, "INVALID_INPUT");
        UUID actor = call.actorId();
        var permissions = users.permissions(actor);
        boolean personal = permissions.contains("MANAGE_FILES");
        boolean review = permissions.contains("APPROVE_ACCESS");
        if (!personal && !review) throw new FileWorkflowException(403, "FORBIDDEN");
        var menus = users.menus(actor);
        var now = time.now();
        var asOf = now.toInstant(java.time.ZoneOffset.UTC);
        long pending = review && menus.contains("APPROVALS") ? workspace.pendingReviews(actor) : 0L;
        long pendingFiles=review && menus.contains("APPROVALS") ? reviews.pending(actor,now) : 0L;
        long pendingAi=review && menus.contains("APPROVALS") ? processing.pending(actor,now) : 0L;
        long pendingDestruction=review && menus.contains("APPROVALS") ? workspace.pendingDestructions(actor) : 0L;
        boolean showShares=personal && (menus.contains("SHARES") || menus.contains("FILES"));
        long received=showShares ? invitations(actor,now,1,5,true).total() : 0L;
        long outcomes=showShares ? reviews.updates(actor,now) : 0L;
        if (!personal || !menus.contains("FILES")) {
            return new Dashboard(asOf, pending, 0L, pendingFiles, pendingAi, pendingDestruction, outcomes, received, 0L, 0L, List.of(), List.of());
        }
        var expiring = workspace.expiring(actor, now, detail);
        var updates = workspace.updates(actor, now, detail);
        long available = permissions.contains("REQUEST_ACCESS") ? workspace.availableRequests(actor) : 0L;
        return new Dashboard(asOf, pending, available, pendingFiles, pendingAi, pendingDestruction, outcomes, received, expiring.total(), updates.total(), expiring.items(), updates.items());
    }

    /** 收件箱明细和提醒均在同一可重复读快照下判断邀请、当前版本、角色和授权历史。 */
    @Override
    @Transactional(isolation=Isolation.REPEATABLE_READ,readOnly=true)
    public Page<InvitationNotice> invitations(RequestContext call, int page, int size) {
        access.requirePermission(call,"MANAGE_FILES");
        var menus = users.menus(call.actorId());
        if (!menus.contains("SHARES") && !menus.contains("FILES")) throw new FileWorkflowException(403,"FORBIDDEN");
        return invitations(call.actorId(),time.now(),page,size,false);
    }

    private Page<InvitationNotice> invitations(UUID actor, LocalDateTime now, int page, int size, boolean countOnly) {
        var omitted=new java.util.ArrayList<UUID>();
        var delegated=inbox.delegated(actor,now).stream().collect(Collectors.groupingBy(InvitationRepository.Delegate::creator));
        for (var group:delegated.entrySet()) {
            var files=group.getValue().stream().map(InvitationRepository.Delegate::file).collect(Collectors.toSet());
            var histories=authority.listingHistory(files,group.getKey());
            for (var candidate:group.getValue()) {
                if (!ShareAuthority.covered(histories.getOrDefault(candidate.file(),List.of()),candidate.download(),candidate.start(),now)) {
                    omitted.add(candidate.share());
                }
            }
        }
        return inbox.list(actor,now,omitted,page,size,countOnly);
    }

    /** 和提醒数量使用相同资格。读取菜单、总数及本页要在同一快照，不能因权限过渡漏出旧交接。 */
    @Override
    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    public Page<RequestNotice> requestNotices(RequestContext call, int page, int size) {
        access.requirePermission(call, "MANAGE_FILES", "REQUEST_ACCESS");
        if (!users.menus(call.actorId()).contains("FILES")) throw new FileWorkflowException(403, "FORBIDDEN");
        return workspace.requestNotices(call.actorId(), page, size);
    }

    /** 鉴权与列表一致。每张图只查一次，用固定键补齐零值，避免失败数据被误算成 0%。 */
    @Override
    public Summary summary(RequestContext call, String scope) {
        if (!List.of("FILES", "MINE", "REVIEW").contains(scope)) throw new FileWorkflowException(400, "INVALID_INPUT");
        boolean review = "REVIEW".equals(scope);
        access.requirePermission(call, review ? "APPROVE_ACCESS" : "MANAGE_FILES");
        boolean byLevel = "FILES".equals(scope);
        var keys = byLevel ? List.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED")
                : List.of("PENDING", "APPROVED", "REJECTED", "WITHDRAWN", "CLOSED");
        var counts = new java.util.LinkedHashMap<String,Long>();
        keys.forEach(key -> counts.put(key, 0L));
        var result = byLevel ? workspace.fileCounts(call.actorId(), time.now())
                : workspace.requestCounts(call.actorId(), review);
        result.forEach(row -> counts.put(row.key(), row.count()));
        return new Summary(scope, result.stream().mapToLong(WorkspaceRepository.Group::count).sum(), counts);
    }

    @Override
    public FileView create(RequestContext call, UUID parent, String name, String level) {
        // 目录写入共用所有者锁。先等撤岗或其他目录调整提交，再判定能否创建和使用目标位置。
        users.lockOwner(call.actorId());
        var owner = access.requireUploadActor(call, "FILE_FOLDER_CREATED");
        WorkspacePolicy.name(name);
        if (level == null || !List.of("PUBLIC","INTERNAL","CONFIDENTIAL","RESTRICTED").contains(level)) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        policy.destination(owner.id(), parent, name, null);
        var id = UUID.randomUUID();
        workspace.folder(id, owner, parent, name, level, time.now());
        access.audit(call, "FILE_FOLDER_CREATED", "SUCCESS", id, owner.id(), null, null, null);
        return files.file(owner.id(), id);
    }

    @Override
    public List<FolderSegment> path(RequestContext call, UUID id) {
        users.lockOwner(call.actorId());
        access.requirePermission(call, "MANAGE_FILES");
        return policy.path(call.actorId(), id, null);
    }

    @Override
    public FileView change(RequestContext call, UUID id, String name, boolean move, UUID parent, Instant expected) {
        UUID actor = call.actorId();
        users.lockOwner(actor);
        access.requirePermission(call, "MANAGE_FILES");
        var original = workspace.owned(actor, id, false, true).orElseThrow(() -> access.deny(call,
                "FILE_UPDATED", id, actor, null, null, 404, "NOT_FOUND", "NOT_FOUND"));
        if (expected != null && !expected.equals(original.updated())) throw new FileWorkflowException(409, "STATE_CONFLICT");
        var nextName = name == null ? original.name() : WorkspacePolicy.name(name);
        var nextParent = move ? parent : original.parent();
        boolean renamed = !nextName.equals(original.name());
        boolean moved = !Objects.equals(original.parent(), nextParent);
        if (!renamed && !moved) return files.file(actor, id);
        if (!original.folder()) WorkspacePolicy.sameType(original.name(), nextName);
        policy.destination(actor, nextParent, nextName, id);
        workspace.update(id, nextParent, nextName, time.now());
        if (renamed) access.audit(call, "FILE_RENAMED", "SUCCESS", id, actor, null, null, null);
        if (moved) access.audit(call, "FILE_MOVED", "SUCCESS", id, actor, null, null, null);
        return files.file(actor, id);
    }

    @Override
    public void favorite(RequestContext call, UUID id, boolean value) {
        // 收藏不改变目录结构。共享锁足以保证在一次操作期间岗位不变，不阻塞其他文件上的读取。
        var account = users.lockForAuthorization(call.actorId());
        if (!account.mayWorkWithFiles()) throw new FileWorkflowException(403, "FORBIDDEN");
        var actor = account.id();
        // 目录无正文，凭所有权校验。普通文件始终复查实时查看权，并与撤权、回收互斥。
        if (workspace.owned(actor, id, false, true).isEmpty()) {
            var file = access.lockedFile(call, id, "FILE_FAVORITE");
            access.checkRead(call, account, file, "FILE_FAVORITE", false, time.now());
        }
        workspace.favorite(actor, id, value);
    }
}
