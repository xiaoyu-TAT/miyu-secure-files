package com.miyu.backend.service.impl;

import com.miyu.backend.search.SearchLifecycle;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ContentVersion;
import com.miyu.backend.pojo.vo.IntegrityCheck;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.SecurityAlert;
import com.miyu.backend.repository.DestructionRepository;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.IntegrityRepository;
import com.miyu.backend.repository.LifecycleRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.utils.BusinessTime;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 先校验角色和文件范围，再在文件锁内处理固定版本。故障留痕与业务失败一起提交。
 * 调度器每次只调用一个任务，进程退出时事务回滚，下一进程仍可从库中取到这项任务。
 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = FileWorkflowException.class)
public class IntegrityServiceImpl implements IntegrityService {
    private final SearchLifecycle search;
    private final DestructionRepository archives;
    private final IntegrityRepository tasks;
    private final FileRepository files;
    private final LifecycleRepository history;
    private final UserRepository users;
    private final FileAccessPolicy access;
    private final PrivateFileStorage storage;
    private final BusinessTime time;

    public IntegrityServiceImpl(IntegrityRepository tasks, FileRepository files, LifecycleRepository history, UserRepository users,
                                FileAccessPolicy access, PrivateFileStorage storage, BusinessTime time, SearchLifecycle search,
                                DestructionRepository archives) {
        this.archives = archives;
        this.search=search;
        this.tasks = tasks;
        this.files = files;
        this.history = history;
        this.users = users;
        this.access = access;
        this.storage = storage;
        this.time = time;
    }

    @Override
    public IntegrityCheck submit(RequestContext call, UUID id) {
        return submit(call, id, null);
    }

    /** 先锁申请账号，再确认文件的生命周期。归档入口不能沿用普通管理授权或历史版权限。 */
    @Override
    public IntegrityCheck submit(RequestContext call, UUID id, UUID requestedVersion) {
        var actor = users.lockForAuthorization(call.actorId());
        var current = files.findLockedFile(id);
        if (current.isEmpty()) {
            var archive = archives.lock(id,actor.id()).orElseThrow(() ->
                    access.deny(call,"FILE_CHECK_REQUESTED",id,actor.id(),null,null,404,"NOT_FOUND","NOT_FOUND"));
            if (!actor.mayWorkWithFiles()) {
                throw access.deny(call,"FILE_CHECK_REQUESTED",id,actor.id(),null,null,403,"FORBIDDEN","NO_GRANT");
            }
            // 只有明确核对过的归档当前版可以复检。省略版本不能让普通页面的旧请求自动跨入归档。
            if (!archive.version().equals(requestedVersion)) {
                throw access.deny(call,"FILE_CHECK_REQUESTED",id,actor.id(),null,null,404,"NOT_FOUND","NOT_FOUND");
            }
            if (archives.blocksReading(id)) {
                throw access.deny(call,"FILE_CHECK_REQUESTED",id,actor.id(),null,null,
                        409,"DESTRUCTION_APPROVED","DESTRUCTION_APPROVED");
            }
            return queue(call,id,requestedVersion,false,archive.archivedAt(),time.now());
        }
        var file = current.get();
        var now = time.now();
        if (!actor.mayWorkWithFiles() || !access.canManage(actor, file, now)) {
            throw access.deny(call, "FILE_CHECK_REQUESTED", id, actor.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        var version = requestedVersion == null ? file.info().versionId() : requestedVersion;
        boolean historical = !file.info().versionId().equals(version);
        if (historical && !history.belongs(id, version)) {
            throw access.deny(call, "FILE_CHECK_REQUESTED", id, actor.id(), null, null, 404, "NOT_FOUND", "NOT_FOUND");
        }
        return queue(call,id,version,historical,null,now);
    }

    /** 同一版本最多一个待处理任务。普通当前、历史复检、归档复检三种意图不能互相替代。 */
    private IntegrityCheck queue(RequestContext call, UUID id, UUID version, boolean historical,
                                 LocalDateTime archiveSnapshot, LocalDateTime now) {
        var pending = tasks.waiting(version);
        if (pending.isPresent()) {
            var previous = pending.get();
            boolean sameArchive = Objects.equals(previous.archiveSnapshot(),archiveSnapshot)
                    && (archiveSnapshot == null || previous.requestedBy().equals(call.actorId()));
            if (previous.historical() == historical && sameArchive) return tasks.get(previous.id()).orElseThrow();
            // 即使升级前的普通任务仍在等待，也先以独立记录终止，不能把旧任务改作归档复检。
            supersede(call,id,previous,sameArchive ? "VERSION_CHANGED" : "FILE_ARCHIVED",now);
        }
        var check = UUID.randomUUID();
        tasks.enqueue(check,id,version,historical,call.actorId(),now,archiveSnapshot);
        tasks.audit(call, "FILE_CHECK_REQUESTED", "SUCCESS", id, version, check, null, null, now);
        return tasks.get(check).orElseThrow();
    }

    /** 回收与结束任务共同提交。即使立即原地恢复，旧的任务编号也不能再取得待处理行。 */
    @Override
    public void supersedeOnTrash(RequestContext call, UUID file, LocalDateTime now) {
        endPending(call,file,"FILE_TRASHED",now);
    }

    @Override
    public void supersedeOnArchive(RequestContext call, UUID file, LocalDateTime now) {
        endPending(call,file,"FILE_ARCHIVED",now);
    }

    @Override
    public void supersedeOnDestruction(RequestContext call, UUID file, LocalDateTime now) {
        endPending(call,file,"DESTRUCTION_APPROVED",now);
    }

    private void endPending(RequestContext call, UUID file, String reason, LocalDateTime now) {
        for (var task : tasks.pendingForFile(file)) supersede(call,file,task,reason,now);
    }

    private void supersede(RequestContext call, UUID file, IntegrityRepository.Pending task, String reason, LocalDateTime now) {
        tasks.finish(task.id(), "SUPERSEDED", reason, null, now, false, null, null);
        tasks.audit(call, "FILE_CHECK_COMPLETED", "SUCCESS", file, task.version(), task.id(), null, reason, now);
    }

    /** 审计员可追溯所有历史结论。本人只可查看同一次归档的结果，不可顺带查阅归档前的普通任务。 */
    @Override
    public IntegrityCheck check(RequestContext call, UUID id) {
        var actor = users.lockForAuthorization(call.actorId());
        var assignment = tasks.assignment(id).orElseThrow(IntegrityServiceImpl::missing);
        var task = assignment.check();
        if (actor.permissions().contains("VIEW_AUDIT")) return task;
        if (!actor.mayWorkWithFiles()) throw missing();
        if (assignment.archiveSnapshot() != null) {
            if (!task.requestedBy().equals(actor.id())) throw missing();
            var archive = archives.lock(task.fileId(),actor.id()).orElseThrow(IntegrityServiceImpl::missing);
            if (!archive.archivedAt().equals(assignment.archiveSnapshot()) || !archive.version().equals(task.versionId())
                    || archives.blocksReading(task.fileId())) throw missing();
        } else if (files.findLockedFile(task.fileId()).filter(f -> access.canManage(actor,f,time.now())).isEmpty()) {
            throw missing();
        }
        // 取文件锁之前的任务快照可能已过期，比如排队等待期间后台任务刚完成。
        return tasks.get(id).orElseThrow(IntegrityServiceImpl::missing);
    }

    /**
     * 同一任务先锁文件再锁任务。等待期间的换版、回收和其他进程已完成的结果均不能被覆盖。
     * 对存储暂不可读有限退避。确证损坏与不存在立即给出结果，不反复消耗资源。
     */
    @Override
    public void process(UUID id) {
        var first = tasks.assignment(id).orElse(null);
        if (first == null || !"PENDING".equals(first.check().status())) return;
        var initial = first.check();
        UUID file = initial.fileId();
        if (first.archiveSnapshot() != null) {
            processArchive(initial,first.archiveSnapshot());
            return;
        }
        var current = files.findLockedFile(file);
        var now = time.now();
        var pending = tasks.lockIfDue(id, now);
        if (pending.isEmpty()) return;
        var task = tasks.get(id).orElseThrow();
        var actor = new RequestContext(task.requestedBy(), UUID.randomUUID(), null);
        // 普通任务的归档依据始终为空，即使文件还是同一版本也不能在归档后继续执行。
        if (current.isEmpty() || (!pending.get().historical() && !task.versionId().equals(current.get().info().versionId()))) {
            supersede(actor, file, pending.get(), current.isEmpty() ? files.inactiveReason(file,now) : "VERSION_CHANGED", now);
            return;
        }
        measure(task,actor,now);
    }

    /**
     * 先锁原申请账号，与岗位更新及销毁审批串行，再锁归档行和任务。停用账号也必须正常收尾，
     * 所以用账号行锁和显式状态检查，不能让交互登录失败异常导致调度器无限重试这一项。
     */
    private void processArchive(IntegrityCheck initial, LocalDateTime snapshot) {
        UUID file = initial.fileId();
        UUID owner = initial.requestedBy();
        users.lockOwner(owner);
        var archive = archives.lock(file,owner);
        var now = time.now();
        var pending = tasks.lockIfDue(initial.id(),now);
        if (pending.isEmpty()) return;
        var task = pending.get();
        var actor = new RequestContext(owner,UUID.randomUUID(),null);
        if (!users.active(owner) || !users.canReceiveGrant(owner) || !owner.equals(task.requestedBy())) {
            supersede(actor,file,task,"NO_GRANT",now);
        } else if (archive.isEmpty() || !snapshot.equals(archive.get().archivedAt())
                || !snapshot.equals(task.archiveSnapshot()) || task.historical()) {
            supersede(actor,file,task,"FILE_ARCHIVED",now);
        } else if (!archive.get().version().equals(task.version())) {
            supersede(actor,file,task,"VERSION_CHANGED",now);
        } else if (archives.blocksReading(file)) {
            supersede(actor,file,task,"DESTRUCTION_APPROVED",now);
        } else {
            measure(tasks.get(task.id()).orElseThrow(),actor,now);
        }
    }

    /** 校验读取不发放任何正文。只有确认通过才解除对应版本的隔离，不激活归档、重建索引或恢复授权。 */
    private void measure(IntegrityCheck task, RequestContext actor, LocalDateTime now) {
        UUID file = task.fileId(), version = task.versionId(), id = task.id();
        String result;
        String reason = null;
        boolean attempted = false;
        byte[] expected = null;
        var measurement = new PrivateFileStorage.Measurement();
        if (!task.createdAt().plusSeconds(86400).isAfter(now.toInstant(ZoneOffset.UTC))) {
            result = "UNAVAILABLE";
            reason = "CHECK_TIMED_OUT";
        } else {
            attempted = true;
            try {
                // 复检必须直接核对存储。普通读取会被上一次 FAILED 拦截，不能用它来验证修复。
                var metadata = files.contentVersion(file, version).metadata();
                expected = metadata.digest();
                storage.read(metadata, measurement);
                result = "VERIFIED";
            } catch (PrivateFileStorage.ReadFailure failure) {
                reason = failure.code();
                if ("FILE_CONTENT_UNREADABLE".equals(reason) && task.attempts() < 2) {
                    tasks.retry(id, now.plusSeconds(task.attempts() == 0 ? 2 : 8), reason);
                    return;
                }
                result = "FILE_INTEGRITY_FAILED".equals(reason) ? "FAILED" : "UNAVAILABLE";
            }
        }
        var finished = time.now();
        if ("VERIFIED".equals(result) || "FAILED".equals(result)) {
            if ("FAILED".equals(result)) search.quarantine(file,version);
            tasks.mark(file, version, "VERIFIED".equals(result), finished);
        }
        boolean failed = "FAILED".equals(result) || "UNAVAILABLE".equals(result);
        var alert = failed ? tasks.report(file, version, id, reason, finished) : null;
        tasks.finish(id, result, reason, alert, finished, attempted, expected, measurement.actualSha256());
        tasks.audit(actor, "FILE_CHECK_COMPLETED", failed ? "FAILURE" : "SUCCESS", file, version, id, alert, reason, finished);
    }

    /** 已知损坏不能因为一次读取成功而悄然解除。重复访问被拦截不算新故障，只有真实读取失败才累加。 */
    @Override
    public byte[] read(UUID file, UUID version, ContentVersion content) {
        if ("FAILED".equals(content.integrity())) throw PrivateFileStorage.ReadFailure.quarantined();
        try {
            return storage.read(content.metadata());
        } catch (PrivateFileStorage.ReadFailure failure) {
            var now = time.now();
            if ("FILE_INTEGRITY_FAILED".equals(failure.code())) {
                search.quarantine(file,version);
                tasks.mark(file, version, false, now);
            }
            tasks.report(file, version, null, failure.code(), now);
            throw failure;
        }
    }

    @Override
    public Page<SecurityAlert> alerts(RequestContext call, String status, String risk, UUID file, int page, int size) {
        access.requirePermission(call, "VIEW_AUDIT");
        if ((status != null && !List.of("OPEN","IN_PROGRESS","RESOLVED","IGNORED").contains(status))
                || (risk != null && !List.of("LOW","MEDIUM","HIGH","CRITICAL").contains(risk))) throw invalid();
        return tasks.alerts(status, risk, file, page, size);
    }

    @Override
    public SecurityAlert alert(RequestContext call, UUID id) {
        access.requirePermission(call, "VIEW_AUDIT");
        return tasks.alert(id, false).orElseThrow(IntegrityServiceImpl::missing);
    }

    /** 已关闭不可改写，处置过程中发生新故障也必须重新核对。操作者与时间不接受前端代填。 */
    @Override
    public SecurityAlert handle(RequestContext call, UUID id, String state, String resolution, Integer revision) {
        if (!users.actor(call.actorId()).permissions().containsAll(List.of("MANAGE_ROLES","VIEW_AUDIT"))) {
            tasks.audit(call, "FILE_ALERT_HANDLED", "DENIED", null, null, null, id, "NO_GRANT", time.now());
            throw new FileWorkflowException(403, "FORBIDDEN");
        }
        if (state == null || !List.of("IN_PROGRESS","RESOLVED","IGNORED").contains(state)
                || resolution == null || resolution.isBlank() || resolution.length() > 500 || revision == null) throw invalid();
        var alert = tasks.alert(id, true).orElseThrow(IntegrityServiceImpl::missing);
        if (List.of("RESOLVED","IGNORED").contains(alert.status()) || alert.revision() != revision) {
            throw new FileWorkflowException(409, "STATE_CONFLICT");
        }
        var now = time.now();
        tasks.handle(id, state, resolution.strip(), call.actorId(), now);
        tasks.audit(call, "FILE_ALERT_HANDLED", "SUCCESS", alert.fileId(), alert.versionId(), alert.checkId(),
                id, state, now);
        return tasks.alert(id, false).orElseThrow();
    }

    private static FileWorkflowException missing() { return new FileWorkflowException(404, "NOT_FOUND"); }
    private static FileWorkflowException invalid() { return new FileWorkflowException(400, "INVALID_INPUT"); }
}
