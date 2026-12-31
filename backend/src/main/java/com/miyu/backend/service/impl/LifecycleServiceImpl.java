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
import com.miyu.backend.security.LevelPolicy;
import com.miyu.backend.service.CollaborationClosure;
import com.miyu.backend.service.CollaborationClosure.Cause;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.service.LifecycleService;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.storage.UploadInspection;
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
    private final CollaborationClosure closure;
    private final LevelPolicy levels;
    private final FileReviewRepository reviews;
    private final UserRepository users;
    private final FileAccessPolicy access;
    private final WorkspacePolicy policy;
    private final UploadInspection uploads;
    private final PrivateFileStorage storage;
    private final IntegrityService integrity;
    private final AuditEventRepository events;
    private final BusinessTime time;

    public LifecycleServiceImpl(LifecycleRepository history, WorkspaceRepository workspace, FileRepository files,
            CollaborationClosure closure, LevelPolicy levels, FileReviewRepository reviews,
            UserRepository users, FileAccessPolicy access, WorkspacePolicy policy, UploadInspection uploads,
            PrivateFileStorage storage, IntegrityService integrity, AuditEventRepository events, BusinessTime time) {
        this.history = history;
        this.workspace = workspace;
        this.files = files;
        this.closure=closure;
        this.levels=levels;
        this.reviews=reviews;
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
        // 岗位调整先锁账号。读写同样遵循账号、文件的顺序，持共享锁保留本次决定所依据的岗位。
        var actor = users.lockForAuthorization(call.actorId());
        var file = access.lockedFile(call, id, "FILE_VERSIONS");
        access.checkRead(call, actor, file, "FILE_VERSIONS", false, time.now());
        return history.versions(id);
    }

    /** 即使知道某次版本的编号，也必须具有当下有效的两种直接权限。分享凭证不能用于此入口。 */
    @Override
    public FilePayload download(RequestContext call, UUID file, UUID version) {
        var actor = users.lockForAuthorization(call.actorId());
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
            access.auditReadProblem(call, file, version, rights, "FILE_VERSION_DOWNLOAD", failure);
            throw failure;
        }
    }

    /** 兼容调用也必须经过本类事务代理，不能在接口默认方法内绕开版本写入事务。 */
    @Override
    public VersionView upload(RequestContext call, UUID file, UUID expected, String name, byte[] body, String note) {
        return upload(call,file,expected,name,body,note,null,null);
    }

    @Override
    public VersionView restoreVersion(RequestContext call, UUID file, UUID source, UUID expected, String note) {
        return restoreVersion(call,file,source,expected,note,null,null);
    }

    @Override
    public VersionView upload(RequestContext call, UUID file, UUID expected, String name, byte[] body, String note, String confirmed, String expectedLevel) {
        return write(call, file, expected, name, body, note, null, confirmed, expectedLevel);
    }

    @Override
    public VersionView restoreVersion(RequestContext call, UUID file, UUID source, UUID expected, String note, String confirmed, String expectedLevel) {
        if (source == null) throw invalid();
        return write(call, file, expected, null, null, note, source, confirmed, expectedLevel);
    }

    /** 两类写入复用当前指针比较。恢复时先读回并校验旧版，再加密保存一份新的独立版本。 */
    private VersionView write(RequestContext call, UUID id, UUID expected, String name, byte[] body, String note, UUID source, String confirmed, String expectedLevel) {
        String action = source == null ? "FILE_VERSION_UPLOADED" : "FILE_VERSION_RESTORED";
        if (expected == null || (confirmed != null && expectedLevel == null) || (note != null && note.length() > 500)) throw invalid();
        var actor = access.requireUploadActor(call, action);
        String media = null;
        if (source == null) {
            // 新上传的字节只属于此请求。先廉价确认所有权和版本，再扫描和解析，
            // 避免等待本机引擎期间占用所有者、文件行锁。该次读取不能代替写入前的核对。
            var snapshot = workspace.owned(actor.id(), id, false, false).filter(entry -> !entry.folder())
                    .orElseThrow(() -> missing(call, action, id));
            if (!expected.equals(snapshot.version())) {
                throw access.deny(call, action, id, actor.id(), null, null, 409, "VERSION_CHANGED", "VERSION_CHANGED");
            }
            media = uploads.check(call, action, id, name, body);
        }
        users.lockOwner(actor.id());
        // 扫描期间可能换版、回收、调整岗位或消耗配额。持锁后重新校验权限、文件和剩余容量。
        access.requireUploadActor(call, action);
        var file = workspace.owned(actor.id(), id, false, true).filter(entry -> !entry.folder())
                .orElseThrow(() -> missing(call, action, id));
        // 负责人可以只批准降档而不生成新版本。须同时核对表单中的原密级，防止按旧表单重新升密并撤权。
        if (!expected.equals(file.version()) || (expectedLevel != null && !expectedLevel.equals(file.level()))) {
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
            // 恢复需要读取受保护历史原件，其校验、扫描与生成新版本均在文件锁内完成。
            media = uploads.check(call, action, id, name, body);
        }
        WorkspacePolicy.sameType(file.name(), name);
        if (!media.equals(files.contentVersion(id, expected).mediaType())) throw new FileWorkflowException(415, "FILE_TYPE_BLOCKED");
        long used = files.usedBytes(actor.id());
        if (used > uploads.quotaBytes() - body.length) {
            access.audit(call, action, "DENIED", id, actor.id(), null, null, "QUOTA_EXCEEDED");
            throw new FileWorkflowException(422, "QUOTA_EXCEEDED", Map.of("quotaBytes", uploads.quotaBytes(), "usedBytes", used));
        }

        String prior=source==null ? null : reviews.savedLevel(id,source);
        var decision=levels.check(call,action,id,file.level(),confirmed,prior,media,body);
        // 两种新版本都需要先写出独立密文，失败时旧指针、权限与待审单必须保持不变。
        PrivateFileStorage.Stored stored;
        try {
            stored = storage.writeInTransaction(body);
        } catch (PrivateFileStorage.WriteFailure failure) {
            access.audit(call,action,"FAILURE",id,actor.id(),null,null,failure.code());
            throw failure;
        }
        var now = time.now();
        UUID version = history.append(id, actor.id(), source, stored, media, note == null ? "" : note.strip(), now);
        levels.record(id,version,decision);
        if (decision.raised()) {
            reviews.setLevel(id,version,decision.level(),now);
            history.record(call,"FILE_LEVEL_RAISED",id,version,expected,now);
        }
        closure.end(call,id,decision.raised()?Cause.LEVEL_RAISED:Cause.VERSION_CHANGED,now);
        history.record(call, action, id, version, source == null ? expected : source, now);
        return history.versions(id).getFirst();
    }

    /** 回收前先确认是本人文件或空目录。重复提交不再触发终止事件。 */
    @Override
    public void trash(RequestContext call, UUID id, Instant expected) {
        UUID actor = call.actorId();
        // 撤岗也先锁成员。即使已打开旧回收确认框，等到账号锁时仍按提交后的岗位复核。
        users.lockOwner(actor);
        access.requirePermission(call, "MANAGE_FILES");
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
        if (!entry.folder()) {
            // 回收站原地恢复保留版本号。须在释放文件锁前终止旧任务，否则恢复后调度器无法判断依据已变。
            integrity.supersedeOnTrash(call, id, now);
            closure.end(call,id,Cause.FILE_TRASHED,now);
        }
        history.trash(id, actor, path, now);
        history.record(call, "FILE_TRASHED", id, entry.version(), null, now);
    }

    @Override
    public Page<TrashEntry> trash(RequestContext call, String q, int page, int size) {
        access.requirePermission(call, "MANAGE_FILES");
        return history.trash(call.actorId(), SearchTerm.normalize(q), page, size);
    }

    /** 原目录消失时返回冲突，必须由用户显式指定根或其他可写位置，不悄然改变归属。 */
    @Override
    public FileView restore(RequestContext call, UUID id, boolean move, UUID parent, String name, Instant expected) {
        UUID owner = call.actorId();
        // 还原会重新占用目录名并改变可见性，须与回收采用相同的账号、文件锁顺序。
        users.lockOwner(owner);
        access.requirePermission(call, "MANAGE_FILES");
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
        // 升级前已经在回收站的文件可能还留有排队任务。仍持有文件锁时补终止，
        // 避免恢复后旧任务把同一版本误认为未经历过回收。已终止任务不会重复写审计。
        if (!entry.folder()) integrity.supersedeOnTrash(call, id, now);
        history.restore(id, chosen, target, now);
        history.record(call, "FILE_RESTORED", id, entry.version(), null, now);
        return files.file(owner, id);
    }

    private FileWorkflowException missing(RequestContext call, String action, UUID id) {
        return access.deny(call, action, id, call.actorId(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
    }
    private static FileWorkflowException invalid() { return new FileWorkflowException(400,"INVALID_INPUT"); }
}
