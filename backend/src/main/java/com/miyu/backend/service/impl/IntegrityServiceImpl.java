package com.miyu.backend.service.impl;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ContentVersion;
import com.miyu.backend.pojo.vo.IntegrityCheck;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.SecurityAlert;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.IntegrityRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.utils.BusinessTime;
import java.time.ZoneOffset;
import java.util.List;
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
    private final IntegrityRepository tasks;
    private final FileRepository files;
    private final UserRepository users;
    private final FileAccessPolicy access;
    private final PrivateFileStorage storage;
    private final BusinessTime time;

    public IntegrityServiceImpl(IntegrityRepository tasks, FileRepository files, UserRepository users,
                                FileAccessPolicy access, PrivateFileStorage storage, BusinessTime time) {
        this.tasks = tasks;
        this.files = files;
        this.users = users;
        this.access = access;
        this.storage = storage;
        this.time = time;
    }

    @Override
    public IntegrityCheck submit(RequestContext call, UUID id) {
        var actor = users.actor(call.actorId());
        var file = access.lockedFile(call, id, "FILE_CHECK_REQUESTED");
        var now = time.now();
        if (!actor.mayWorkWithFiles() || !access.canManage(actor, file, now)) {
            throw access.deny(call, "FILE_CHECK_REQUESTED", id, actor.id(), null, null, 403, "FORBIDDEN", "NO_GRANT");
        }
        var version = file.info().versionId();
        UUID check = tasks.waiting(version).orElseGet(() -> {
            var task = UUID.randomUUID();
            tasks.enqueue(task, id, version, actor.id(), now);
            tasks.audit(call, "FILE_CHECK_REQUESTED", "SUCCESS", id, version, task, null, null, now);
            return task;
        });
        return tasks.get(check).orElseThrow();
    }

    @Override
    public IntegrityCheck check(RequestContext call, UUID id) {
        var actor = users.actor(call.actorId());
        var task = tasks.get(id).orElseThrow(IntegrityServiceImpl::missing);
        if (!actor.permissions().contains("VIEW_AUDIT") && (!actor.mayWorkWithFiles()
                || files.findLockedFile(task.fileId()).filter(f -> access.canManage(actor, f, time.now())).isEmpty())) {
            throw missing();
        }
        return task;
    }

    /**
     * 同一任务先锁文件再锁任务。等待期间的换版、回收和其他进程已完成的结果均不能被覆盖。
     * 对存储暂不可读有限退避。确证损坏与不存在立即给出结果，不反复消耗资源。
     */
    @Override
    public void process(UUID id) {
        var first = tasks.get(id);
        if (first.isEmpty() || !"PENDING".equals(first.get().status())) return;
        UUID file = first.get().fileId();
        var current = files.findLockedFile(file);
        var now = time.now();
        if (!tasks.lockIfDue(id, now)) return;
        var task = tasks.get(id).orElseThrow();
        var actor = new RequestContext(task.requestedBy(), UUID.randomUUID(), null);
        var version = task.versionId();
        String result;
        String reason = null;
        boolean attempted = false;
        if (current.isEmpty() || !version.equals(current.get().info().versionId())) {
            result = "SUPERSEDED";
            reason = "VERSION_CHANGED";
        } else if (!task.createdAt().plusSeconds(86400).isAfter(now.toInstant(ZoneOffset.UTC))) {
            result = "UNAVAILABLE";
            reason = "CHECK_TIMED_OUT";
        } else {
            attempted = true;
            try {
                // 复检必须直接核对存储。普通读取会被上一次 FAILED 拦截，不能用它来验证修复。
                storage.read(files.contentVersion(file, version).metadata());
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
            tasks.mark(file, version, "VERIFIED".equals(result), finished);
        }
        boolean failed = "FAILED".equals(result) || "UNAVAILABLE".equals(result);
        var alert = failed ? tasks.report(file, version, id, reason, finished) : null;
        tasks.finish(id, result, reason, alert, finished, attempted);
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
            if ("FILE_INTEGRITY_FAILED".equals(failure.code())) tasks.mark(file, version, false, now);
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
