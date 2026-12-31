package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.WorkspaceRepository;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;

/**
 * 仅由 local/lifecycle_measure.py 在独立空库显式调用。先测无竞争的提交，再在不同轮次取连接计数、
 * 验证回滚、构造同文件撤权排队。避免计时覆盖造数、核对审计、统计查询或人为等待。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_LIFECYCLE_MEASURE", matches = "true")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class LifecycleScaleDrill {
    private static final byte[] BODY = "合成换版样本".getBytes(StandardCharsets.UTF_8);
    private static final String NAME = "合成换版.txt";
    @Autowired private FileService files;
    @Autowired private LifecycleService lifecycle;
    @Autowired private ApprovalService approvals;
    @Autowired private ShareService shares;
    @Autowired private Environment environment;
    @Autowired private JdbcClient db;
    @Autowired private TransactionTemplate transactions;
    @MockitoSpyBean private WorkspaceRepository workspace;

    @Test
    void measuresReplacementAndChecksRetirement() throws Exception {
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        for (int size : new int[]{100, 1000, 10000}) {
            UUID group = UUID.randomUUID(), owner = UUID.randomUUID(), reader = UUID.randomUUID();
            try {
                fixtures.sql("INSERT INTO departments (id,name) VALUES (?, '合成换版组')").param(group.toString()).update();
                FileWorkflowTests.addAccount(fixtures, group, owner, "EMPLOYEE");
                FileWorkflowTests.addAccount(fixtures, group, reader, "EMPLOYEE");
                measure(owner, reader, size);
            } finally {
                FileWorkflowTests.cleanup(fixtures, group, owner);
            }
        }
    }

    private void measure(UUID owner, UUID reader, int size) throws Exception {
        var entry = files.upload(call(owner), NAME, BODY, "INTERNAL", reader);
        UUID file = entry.id(), version = entry.versionId();
        UUID grant = approvals.grant(call(owner), file, reader, true, null, null).id();
        populate(file, owner, reader, size);
        for (int round = 0; round <= 20; round++) {
            // 同组持续换版。首轮预热不计，后续各轮复用同一文件和相同分享分布，审计自然累积。
            reset(file, reader, size);
            var request = call(owner);
            long start = System.nanoTime();
            var page = shares.list(request, "ACTIVE", size / 50, 20);
            long list = System.nanoTime() - start;
            assertThat(page.total()).isEqualTo(size * 2 / 5);
            assertThat(page.items()).hasSize(20).allMatch(item -> item.status().equals("ACTIVE") && item.invitations().size() == 1);
            var upload = call(owner);
            start = System.nanoTime();
            var next = lifecycle.upload(upload, file, version, NAME, BODY, "");
            long elapsed = System.nanoTime() - start;
            assertThat(next.number()).isEqualTo(round + 2);
            version = next.id();
            verify(file, upload, size, "VERSION_CHANGED");
            if (round > 0) System.out.printf("MIYU_SAMPLE %d %d %d %d%n", size, round, elapsed, list);
        }
        reset(file, reader, size);
        long uploadQueries = rollback(file, version, owner, size, false);
        long trashQueries = rollback(file, version, owner, size, true);
        measureWait(file, version, owner, grant, size);
        reset(file, reader, size);
        var trash = call(owner);
        lifecycle.trash(trash, file, null);
        verify(file, trash, size, "FILE_TRASHED");
        System.out.printf("MIYU_COUNT %d %d %d%n", size, uploadQueries, trashQueries);
    }

    /** 与 ShareScaleFixture 同分布。交替设置下载与预览，检查两套审计动作都正确。 */
    private void populate(UUID file, UUID owner, UUID reader, int size) {
        assertThat(db.sql("""
                INSERT INTO file_shares (id,file_id,creator_id,link_hash,permission,watermark,created_at,expires_at,
                    max_access_count,used_access_count,revoked_at,revocation_reason)
                WITH RECURSIVE seq(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM seq WHERE n<99),
                rows_to_add AS (SELECT a.n * 100 + b.n AS n FROM seq a CROSS JOIN seq b)
                SELECT UUID(), ?, ?, RANDOM_BYTES(32), IF(MOD(n,2)=0,'PREVIEW','DOWNLOAD'), TRUE,
                    UTC_TIMESTAMP(6) - INTERVAL 1 DAY,
                    IF(MOD(n,5)=1,UTC_TIMESTAMP(6) - INTERVAL 1 HOUR,UTC_TIMESTAMP(6) + INTERVAL 1 DAY),
                    1, MOD(n,5)=2, IF(MOD(n,5)=0,UTC_TIMESTAMP(6),NULL), IF(MOD(n,5)=0,'MANUAL',NULL)
                FROM rows_to_add WHERE n<?
                """).params(file.toString(), owner.toString(), size).update()).isEqualTo(size);
        assertThat(db.sql("""
                INSERT INTO file_share_invitations(share_id,invitee_id)
                SELECT id,? FROM file_shares WHERE file_id=?
                """).params(reader.toString(), file.toString()).update()).isEqualTo(size);
    }

    /** 仅重置本轮随机文件的夹具。随机摘要没有可用明文，已领完的每份分享仍有一条未过期凭证行。 */
    private void reset(UUID file, UUID reader, int size) {
        db.sql("""
                UPDATE file_shares SET revoked_at=NULL,revocation_reason=NULL
                WHERE file_id=? AND revocation_reason='VERSION_CHANGED'
                """).param(file.toString()).update();
        assertThat(db.sql("""
                INSERT INTO file_share_sessions(ticket_hash,share_id,invitee_id,account_session_id,expires_at)
                SELECT RANDOM_BYTES(32),id,?,UUID(),UTC_TIMESTAMP(6)+INTERVAL 5 MINUTE
                FROM file_shares WHERE file_id=? AND used_access_count=1
                """).params(reader.toString(), file.toString()).update()).isEqualTo(size / 5);
    }

    /** 除总量外再按分享逐一匹配身份、期限、时间、权限和原因，防止用多写一条抵消漏写一条。 */
    private void verify(UUID file, RequestContext call, int size, String reason) {
        assertThat(count("SELECT COUNT(*) FROM audit_events WHERE request_id=? AND action='SHARE_REVOKED'",
                call.requestId())).isEqualTo(size * 3 / 5);
        assertThat(db.sql("""
                SELECT COUNT(DISTINCT s.id) FROM audit_events e JOIN file_shares s ON s.id=e.share_id
                WHERE e.request_id=? AND e.category='SHARE' AND e.action='SHARE_REVOKED' AND e.outcome='SUCCESS'
                  AND e.actor_id=? AND e.source_ip=? AND e.target_id=s.file_id AND s.file_id=? AND e.subject_id=s.creator_id
                  AND e.expires_at=s.expires_at AND e.occurred_at=s.revoked_at AND e.reason_code=s.revocation_reason
                  AND s.revocation_reason=? AND e.acl_id IS NULL
                  AND e.permissions=IF(s.permission='DOWNLOAD',JSON_ARRAY('VIEW','DOWNLOAD'),JSON_ARRAY('VIEW'))
                """).params(call.requestId().toString(), call.actorId().toString(), call.sourceIp(), file.toString(), reason)
                .query(Integer.class).single()).isEqualTo(size * 3 / 5);
        assertThat(count("SELECT COUNT(*) FROM file_shares WHERE file_id=? AND revocation_reason='MANUAL'", file))
                .isEqualTo(size / 5);
        assertThat(count("SELECT COUNT(*) FROM file_shares WHERE file_id=? AND revoked_at IS NULL AND expires_at<=UTC_TIMESTAMP(6)", file))
                .isEqualTo(size / 5);
        assertThat(tickets(file)).isZero();
    }

    /** 外层事务固定物理连接。扣掉末尾 SHOW，计数不含提交、回滚与核验语句，亦不代表 TCP 往返。 */
    private long rollback(UUID file, UUID version, UUID owner, int size, boolean trash) {
        var request = call(owner);
        long measured = transactions.execute(status -> {
            long before = questions();
            if (trash) lifecycle.trash(request, file, null);
            else lifecycle.upload(request, file, version, NAME, BODY, "");
            long queries = questions() - before - 1;
            verify(file, request, size, trash ? "FILE_TRASHED" : "VERSION_CHANGED");
            status.setRollbackOnly();
            return queries;
        });
        assertThat(db.sql("SELECT current_version_id FROM file_entries WHERE id=? AND state='ACTIVE'")
                .param(file.toString()).query(String.class).single()).isEqualTo(version.toString());
        assertThat(count("SELECT COUNT(*) FROM audit_events WHERE request_id=?", request.requestId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM file_shares WHERE file_id=? AND revoked_at IS NULL", file)).isEqualTo(size * 4 / 5);
        assertThat(tickets(file)).isEqualTo(size / 5);
        assertThat(measured).isPositive();
        return measured;
    }

    /** 在真实持锁查询返回后发起同文件撤权，观察到 MySQL 排队才放行换版。独立一轮，不混入分位数。 */
    private void measureWait(UUID file, UUID version, UUID owner, UUID grant, int size) throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiting = new AtomicReference<Future<Long>>();
            var revoke = call(owner);
            var upload = call(owner);
            doAnswer(invocation -> {
                var row = invocation.callRealMethod();
                // 只有本轮换版触发排队，后续回收仍按原规则读取同一文件。
                if (waiting.get() != null) return row;
                waiting.set(executor.submit(() -> {
                    long start = System.nanoTime();
                    approvals.revoke(revoke, file, grant);
                    return System.nanoTime() - start;
                }));
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (status("Innodb_row_lock_current_waits") == 0) {
                    assertThat(System.nanoTime()).isLessThan(until);
                    Thread.sleep(5);
                }
                assertThat(waiting.get().isDone()).isFalse();
                return row;
            }).when(workspace).owned(owner, file, false, true);
            assertThat(status("Innodb_row_lock_current_waits")).isZero();
            long before = status("Innodb_row_lock_time");
            lifecycle.upload(upload, file, version, NAME, BODY, "");
            long elapsed = waiting.get().get(30, TimeUnit.SECONDS);
            long wait = status("Innodb_row_lock_time") - before;
            verify(file, upload, size, "VERSION_CHANGED");
            assertThat(count("SELECT COUNT(*) FROM audit_events WHERE request_id=? AND action='ACL_REVOKED' AND outcome='SUCCESS'",
                    revoke.requestId())).isOne();
            System.out.printf("MIYU_WAIT %d %d %d%n", size, elapsed, wait);
        }
    }

    private long status(String variable) {
        return db.sql("SHOW GLOBAL STATUS LIKE '" + variable + "'").query((r, i) -> r.getLong(2)).single();
    }

    private long questions() {
        return db.sql("SHOW SESSION STATUS LIKE 'Questions'").query((r, i) -> r.getLong(2)).single();
    }

    private int tickets(UUID file) {
        return count("""
                SELECT COUNT(*) FROM file_share_sessions t JOIN file_shares s ON s.id=t.share_id WHERE s.file_id=?
                """, file);
    }

    private int count(String sql, UUID id) {
        return db.sql(sql).param(id.toString()).query(Integer.class).single();
    }

    private static RequestContext call(UUID actor) {
        return new RequestContext(actor, UUID.randomUUID(), "127.0.0.1");
    }
}
