package com.miyu.backend.service.impl;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FilePayload;
import com.miyu.backend.pojo.vo.FileView;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.TrashEntry;
import com.miyu.backend.pojo.vo.VersionView;
import com.miyu.backend.repository.*;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.security.WorkspacePolicy;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.service.LifecycleService;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.storage.UploadPolicy;
import com.miyu.backend.utils.BusinessTime;
import com.miyu.backend.utils.SearchTerm;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 版本、回收与恢复服务。结构操作依次取得所有者、文件及受影响记录的锁。
 * 确认权限、版本、格式与容量之后才落盘，联动失效和审计均在同一数据库事务内提交。
 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
public class LifecycleServiceImpl implements LifecycleService {
    private final LifecycleRepository history;
    private final WorkspaceRepository workspace;
    private final FileRepository files;
    private final ApprovalRepository grants;
    private final AccessRequestRepository requests;
    private final ShareAuthorityRepository shares;
    private final UserRepository users;
    private final FileAccessPolicy access;
    private final WorkspacePolicy policy;
    private final UploadPolicy uploads;
    private final PrivateFileStorage storage;
    private final IntegrityService integrity;
    private final AuditEventRepository events;
    private final BusinessTime time;

    public LifecycleServiceImpl(LifecycleRepository history, WorkspaceRepository workspace, FileRepository files,
            ApprovalRepository grants, AccessRequestRepository requests, ShareAuthorityRepository shares,
            UserRepository users, FileAccessPolicy access, WorkspacePolicy policy, UploadPolicy uploads,
            PrivateFileStorage storage, IntegrityService integrity, AuditEventRepository events, BusinessTime time) {
        this.history = history;
        this.workspace = workspace;
        this.files = files;
        this.grants = grants;
        this.requests = requests;
        this.shares = shares;
        this.users = users;
        this.access = access;
        this.policy = policy;
        this.uploads = uploads;
        this.storage = storage;
        this.integrity = integrity;
        this.events = events;
        this.time = time;
    }

    @Override
    public List<VersionView> versions(RequestContext call, UUID id) {
        var actor = users.actor(call.actorId());
        var file = access.lockedFile(call, id, "FILE_VERSIONS");
        access.checkRead(call, actor, file, "FILE_VERSIONS", false, time.now());
        return history.versions(id);
    }

    /** 即使知道某次版本的编号，也必须具有当下有效的两种直接权限。分享凭证不能用于此入口。 */
    @Override
    public FilePayload download(RequestContext call, UUID file, UUID version) {
        var actor = users.actor(call.actorId());
        var current = access.lockedFile(call, file, "FILE_VERSION_DOWNLOAD");
        var rights = access.checkRead(call, actor, current, "FILE_VERSION_DOWNLOAD", true, time.now(), version);
        if (!history.belongs(file, version)) throw missing(call, "FILE_VERSION_DOWNLOAD", file);
        var content = files.contentVersion(file, version);
        try {
            byte[] bytes = integrity.read(file, version, content);
            workspace.visited(actor.id(), file, time.now());
            access.auditRead(call, file, version, null, rights, "FILE_VERSION_DOWNLOAD");
            return new FilePayload(current.info().name(), content.mediaType(), bytes, null, null);
        } catch (PrivateFileStorage.ReadFailure failure) {
            var source = rights.source();
            events.append(call, "FILE_VERSION_DOWNLOAD", "FAILURE", file, actor.id(),
                    source == null ? null : source.request(), source == null ? null : source.id(),
                    failure.code(), null, time.now(), version, null, rights.view());
            throw failure;
        }
    }

    @Override
    public VersionView upload(RequestContext call, UUID file, UUID expected, String name, byte[] body, String note) {
        return write(call, file, expected, name, body, note, null);
    }

    @Override
    public VersionView restoreVersion(RequestContext call, UUID file, UUID source, UUID expected, String note) {
        if (source == null) throw invalid();
        return write(call, file, expected, null, null, note, source);
    }

    /** 两类写入复用当前指针比较。恢复时先读回并校验旧版，再加密保存一份新的独立版本。 */
    private VersionView write(RequestContext call, UUID id, UUID expected, String name, byte[] body, String note, UUID source) {
        String action = source == null ? "FILE_VERSION_UPLOADED" : "FILE_VERSION_RESTORED";
        if (expected == null || (note != null && note.length() > 500)) throw invalid();
        var actor = access.requireUploadActor(call, action);
        users.lockOwner(actor.id());
        var file = workspace.owned(actor.id(), id, false, true).filter(entry -> !entry.folder())
                .orElseThrow(() -> missing(call, action, id));
        if (!expected.equals(file.version())) {
            throw access.deny(call, action, id, actor.id(), null, null, 409, "VERSION_CHANGED", "VERSION_CHANGED");
        }
        if (source != null) {
            if (source.equals(expected)) throw new FileWorkflowException(409, "STATE_CONFLICT");
            if (!history.belongs(id, source)) throw missing(call, action, id);
            name = file.name();
            try {
                body = integrity.read(id, source, files.contentVersion(id, source));
            } catch (PrivateFileStorage.ReadFailure error) {
                events.append(call, action, "FAILURE", id, actor.id(), null, null, error.code(),
                        null, time.now(), source, null, null);
                throw error;
            }
        }
        String media = uploads.mediaType(name, body);
        WorkspacePolicy.sameType(file.name(), name);
        if (!media.equals(files.contentVersion(id, expected).mediaType())) throw new FileWorkflowException(415, "FILE_TYPE_BLOCKED");
        long used = files.usedBytes(actor.id());
        if (used > uploads.quotaBytes() - body.length) {
            access.audit(call, action, "DENIED", id, actor.id(), null, null, "QUOTA_EXCEEDED");
            throw new FileWorkflowException(422, "QUOTA_EXCEEDED", Map.of("quotaBytes", uploads.quotaBytes(), "usedBytes", used));
        }

        var stored = storage.writeInTransaction(body);
        var now = time.now();
        UUID version = history.append(id, actor.id(), source, stored, media, note == null ? "" : note.strip(), now);
        endAccessPaths(call, id, false, now);
        history.record(call, action, id, version, source == null ? expected : source, now);
        return history.versions(id).getFirst();
    }

    /** 回收前先确认是本人文件或空目录。重复提交不再触发终止事件。 */
    @Override
    public void trash(RequestContext call, UUID id, Instant expected) {
        access.requirePermission(call, "MANAGE_FILES");
        UUID actor = call.actorId();
        users.lockOwner(actor);
        var row = workspace.owned(actor, id, false, true);
        if (row.isEmpty()) {
            if (workspace.owned(actor, id, true, true).isPresent()) return;
            throw missing(call, "FILE_TRASHED", id);
        }
        var entry = row.get();
        if (expected != null && !expected.equals(entry.updated())) throw new FileWorkflowException(409, "STATE_CONFLICT");
        if (entry.folder() && history.hasChildren(id)) throw new FileWorkflowException(409, "FOLDER_NOT_EMPTY");
        String path = policy.path(actor, entry.parent(), null).stream().map(part -> " / " + part.name())
                .collect(Collectors.joining("", "我的空间", ""));
        var now = time.now();
        if (!entry.folder()) endAccessPaths(call, id, true, now);
        history.trash(id, actor, path, now);
        history.record(call, "FILE_TRASHED", id, entry.version(), null, now);
    }

    /**
     * 换版和回收都终止旧入口及待审申请。回收额外撤销全部尚有效直接授权。
     * 旧团队来源还须同时匹配当前版本和启用标记，因此换版不会绑定新内容，原地恢复也不会重新发布。
     */
    private void endAccessPaths(RequestContext call, UUID file, boolean trash, LocalDateTime now) {
        String code = trash ? "FILE_TRASHED" : "VERSION_CHANGED";
        for (var share : history.activeShares(file, now)) {
            history.endShare(share.id(), code, now);
            shares.audit(call, "SHARE_REVOKED", "SUCCESS", file, share.id(), share.creator(), null, code,
                    share.download(), share.expiry(), now);
        }
        for (var pending : requests.pendingFor(file, null)) {
            if (requests.finish(pending.id(), false, trash ? "文件已移入回收站" : "文件已换版", now)) {
                access.audit(call, "ACCESS_REQUEST_CLOSED", "SUCCESS", file, pending.applicant(),
                        pending.id(), null, code);
            }
        }
        if (trash) {
            for (var grant : grants.acl(file)) {
                if (!"ACTIVE".equals(grant.status())) continue;
                grants.revoke(grant.id(), now);
                access.audit(call, "ACL_REVOKED", "SUCCESS", file, grant.subjectId(), grant.accessRequestId(),
                        grant.id(), code);
            }
        }
    }

    @Override
    public Page<TrashEntry> trash(RequestContext call, String q, int page, int size) {
        access.requirePermission(call, "MANAGE_FILES");
        return history.trash(call.actorId(), SearchTerm.normalize(q), page, size);
    }

    /** 原目录消失时返回冲突，必须由用户显式指定根或其他可写位置，不悄然改变归属。 */
    @Override
    public FileView restore(RequestContext call, UUID id, boolean move, UUID parent, String name, Instant expected) {
        access.requirePermission(call, "MANAGE_FILES");
        UUID owner = call.actorId();
        users.lockOwner(owner);
        var entry = workspace.owned(owner, id, true, true).orElseThrow(() -> missing(call, "FILE_RESTORED", id));
        if (expected != null && !expected.equals(history.deletedAt(id))) throw new FileWorkflowException(409,"STATE_CONFLICT");
        String chosen = name == null ? entry.name() : WorkspacePolicy.name(name);
        if (!entry.folder()) WorkspacePolicy.sameType(entry.name(), chosen);
        UUID target = move ? parent : entry.parent();
        try {
            policy.destination(owner, target, chosen, id);
        } catch (FileWorkflowException error) {
            if (error.status() == 404) throw new FileWorkflowException(409, "DESTINATION_UNAVAILABLE");
            throw error;
        }
        var now = time.now();
        history.restore(id, chosen, target, now);
        history.record(call, "FILE_RESTORED", id, entry.version(), null, now);
        return files.file(owner, id);
    }

    private FileWorkflowException missing(RequestContext call, String action, UUID id) {
        return access.deny(call, action, id, call.actorId(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
    }
    private static FileWorkflowException invalid() { return new FileWorkflowException(400,"INVALID_INPUT"); }
}
