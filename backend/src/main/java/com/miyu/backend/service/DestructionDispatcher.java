package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.DestructionReview;
import com.miyu.backend.repository.DestructionQueueRepository;
import com.miyu.backend.repository.DestructionQueueRepository.Job;
import com.miyu.backend.repository.DestructionRepository;
import com.miyu.backend.repository.DestructionRepository.Entry;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.search.SearchLifecycle;
import com.miyu.backend.storage.PrivateFileStorage;
import com.miyu.backend.utils.BusinessTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 已批准的归档销毁队列。依次提交索引清理、单版开始、单版完成和整单完成。
 * 事务无法撤销物理删除，所以恢复依据是已提交的清单和进度，绝不能把审批、删除和完成合成一笔事务。
 */
@Component
@Profile("mysql")
public class DestructionDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(DestructionDispatcher.class);
    private final TransactionTemplate transaction;
    private final DestructionQueueRepository queue;
    private final DestructionRepository reviews;
    private final UserRepository users;
    private final SearchLifecycle search;
    private final PrivateFileStorage storage;
    private final BusinessTime time;

    public DestructionDispatcher(PlatformTransactionManager manager, DestructionQueueRepository queue,
                                 DestructionRepository reviews, UserRepository users, SearchLifecycle search,
                                 PrivateFileStorage storage, BusinessTime time) {
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.queue = queue;
        this.reviews = reviews;
        this.users = users;
        this.search = search;
        this.storage = storage;
        this.time = time;
    }

    /** 每轮限制处理的文件和版本数，防止单个历史很长的归档独占调度线程。重启后继续消费 QUEUED。 */
    @Scheduled(fixedDelayString="${miyu.destruction.delay-ms:3000}", initialDelayString="${miyu.destruction.delay-ms:3000}")
    public void dispatch() {
        var candidates = transaction.execute(status -> queue.queued());
        for (var job : candidates) {
            try {
                if (!Boolean.TRUE.equals(transaction.execute(status -> removeIndex(job)))) continue;
                for (int step = 0; step < 16; step++) {
                    Entry entry = transaction.execute(status -> begin(job));
                    if (entry == null) break;
                    transaction.executeWithoutResult(status -> erase(job,entry));
                }
                transaction.executeWithoutResult(status -> complete(job));
            } catch (RuntimeException problem) {
                try {
                    // 清理失败和拒绝取件都不能解封。仅固定原因入库，不打印 SDK 异常、请求头或物理位置。
                    transaction.executeWithoutResult(status -> fail(job));
                } catch (RuntimeException unavailable) {
                    LOG.warn("归档清理进度暂不能保存，将重新核对。申请编号 {}",job.id());
                }
            }
        }
    }

    /** 每个独立事务都重新锁文件和申请。同一申请被其他工作者处理过，旧轮次立即退出。 */
    private DestructionReview lock(Job job) {
        var archive = reviews.lock(job.file(),job.owner());
        if (archive.isEmpty()) {
            // 另一工作者可能已经完成本次清理，条件更新会自动忽略这种情况。
            fail(job);
            return null;
        }
        var row = reviews.locked(job.id());
        if (!"QUEUED".equals(row.status()) || row.attempt() != job.attempt()) return null;
        var file = archive.get();
        if (!file.file().equals(row.fileId()) || !file.owner().equals(row.applicantId())
                || !file.version().equals(row.versionId()) || !row.versionId().equals(job.version())
                || !file.archivedAt().toInstant(ZoneOffset.UTC).equals(row.archivedAt())) throw changed();
        return row;
    }

    /** 整单范围复核通过后清索引，完成提交及提交后的清理回调之前不得触碰密文。 */
    private boolean removeIndex(Job job) {
        var row = lock(job);
        if (row == null) return false;
        if (!reviews.matches(row)) throw changed();
        search.clearForDestruction(job.file());
        return true;
    }

    /** 首次清理先确认对象确实在原存储上。配错空目录或空桶时保持失败，不释放配额。 */
    private Entry begin(Job job) {
        if (lock(job) == null) return null;
        var pending = queue.next(job);
        if (pending.isEmpty()) return null;
        var entry = pending.get().entry();
        if (!pending.get().started()) {
            if (!storage.hasCiphertext(entry.backend(),entry.key())) throw changed();
            queue.start(job,entry,time.now());
        }
        return entry;
    }

    private void erase(Job job, Entry entry) {
        if (lock(job) == null) return;
        var next = queue.next(job);
        // 不同工作者并发处理时可能已经前进到下一项。下一项必须先提交自己的开始记录。
        if (next.isEmpty() || !next.get().entry().equals(entry)) return;
        if (!next.get().started()) throw changed();
        storage.eraseCiphertext(entry.backend(),entry.key());
        queue.clear(job,entry,time.now());
    }

    /** 与上传配额按同一账号顺序串行。逐版复核清单和存储空缺，不能只比较已处理数量。 */
    private void complete(Job job) {
        users.lockOwner(job.owner());
        var row = lock(job);
        if (row == null) return;
        if (!reviews.matches(row)) throw changed();
        if (row.versionCount() != row.clearedCount()) {
            if (queue.next(job).isEmpty()) throw changed();
            return;
        }
        for (var entry : reviews.manifest(job.file())) {
            if (storage.hasCiphertext(entry.backend(),entry.key())) {
                queue.reopen(job,entry);
                fail(job);
                return;
            }
        }
        queue.complete(job,time.now());
        audit(job,"SUCCESS",null);
    }

    private void fail(Job job) {
        if (queue.fail(job)) audit(job,"FAILURE","DESTRUCTION_INCOMPLETE");
    }

    private void audit(Job job, String outcome, String reason) {
        reviews.audit(new RequestContext(null,UUID.randomUUID(),null),"FILE_DESTRUCTION_CLEANUP",outcome,
                job.file(),job.version(),job.id(),reason,time.now());
    }

    private static IllegalStateException changed() { return new IllegalStateException("无法确认原件清理范围"); }
}
