package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ShareInterval;
import com.miyu.backend.repository.ShareAuthorityRepository;
import com.miyu.backend.repository.ShareAuthorityRepository.ActiveShare;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.security.ShareAuthority;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 仅供单进程隔离库使用。分别测量已提交的撤权与随后的只读对照，两段不能相加。
 * 不在生产路径内插入计时器，不记录文件、人员、请求编号或邀请内容。
 */
record RevocationTiming(JdbcClient db, TransactionTemplate tx, ApprovalService approvals,
                        FileAccessPolicy access, ShareAuthorityRepository grants,
                        UUID file, UUID owner, UUID creator, LocalDateTime now) {
    private record Sample(boolean[] decisions, int reads, long readNs, long scanNs) {}

    /** 每组一轮预热、五轮取样。逐条与复用交替先后顺序，避免总是同一种读取先填充缓存。 */
    void measure(int rows, int shares, List<UUID> targets) {
        assertThat(targets).hasSize(6);
        for (int i = 0; i < targets.size(); i++) {
            var call = new RequestContext(owner, UUID.randomUUID(), "127.0.0.1");
            var acl = targets.get(i);
            long waits = rowWaitMillis();
            long start = System.nanoTime();
            approvals.revoke(call, file, acl);
            long service = System.nanoTime() - start;
            long waited = rowWaitMillis() - waits;
            assertThat(db.sql("SELECT revoked_at IS NOT NULL FROM file_acl WHERE id=?")
                    .param(acl.toString()).query(Boolean.class).single()).isTrue();
            int round = i;
            tx.executeWithoutResult(status -> {
                long mark = System.nanoTime();
                access.lockedFile(call, file, "ACL_VIEW");
                long lockQuery = System.nanoTime() - mark;
                var active = grants.activeShares(file, creator, now);
                assertThat(active).hasSize(shares);
                boolean reuseFirst = round % 2 == 0;
                Sample first = compare(active, rows, reuseFirst);
                Sample second = compare(active, rows, !reuseFirst);
                Sample old = reuseFirst ? second : first;
                Sample current = reuseFirst ? first : second;
                assertThat(current.decisions()).containsExactly(old.decisions()).doesNotContain(false);
                assertThat(old.reads()).isEqualTo(shares);
                assertThat(current.reads()).isOne();
                if (round > 0) {
                    System.out.printf("MIYU_REVOKE %d %d %d %d %d %d %d %d %d %d %d %d%n",
                            rows, shares, round, service, waited, lockQuery, old.reads(), current.reads(),
                            old.readNs(), current.readNs(), old.scanNs(), current.scanNs());
                }
            });
        }
    }

    /** 该全局毫秒计数只用于无其他业务流量的临时实例。区分行锁等待和锁定查询往返时间。 */
    private long rowWaitMillis() {
        return db.sql("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_time'")
                .query((row, index) -> row.getLong(2)).single();
    }

    /** 只比较历史读取和区间判断，不把角色查询、审计等成本混入两种算法的计时。 */
    private Sample compare(List<ActiveShare> active, int rows, boolean reuse) {
        int reads = 0;
        long readNs = 0, scanNs = 0;
        boolean[] results = new boolean[active.size()];
        List<ShareInterval> history = null;
        for (int i = 0; i < active.size(); i++) {
            var share = active.get(i);
            if (!reuse || history == null) {
                long start = System.nanoTime();
                history = grants.history(file, creator);
                readNs += System.nanoTime() - start;
                reads++;
                assertThat(history).hasSize(rows);
            }
            long start = System.nanoTime();
            results[i] = ShareAuthority.covered(history, share.download(), share.created(), now);
            scanNs += System.nanoTime() - start;
        }
        return new Sample(results, reads, readNs, scanNs);
    }
}
