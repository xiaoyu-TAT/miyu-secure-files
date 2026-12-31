package com.miyu.backend.service;

import com.miyu.backend.ai.campus.AppleKnowledgeEmbedding;
import com.miyu.backend.ai.campus.HutbKnowledge;
import com.miyu.backend.ai.campus.HutbKnowledgeService;
import com.miyu.backend.repository.CampusKnowledgeRepository;
import com.miyu.backend.repository.LifecycleRepository;
import com.miyu.backend.storage.ClamAvScanner;
import com.miyu.backend.ai.classification.LocalClassificationDemo;
import com.miyu.backend.ai.classification.LocalTextClassification;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.Decision;
import com.miyu.backend.pojo.vo.FileInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/** 使用真实 MySQL 和独立临时存储验证领域链路。测试直接调用服务，身份夹具不进入 HTTP 或登录链路。 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(FileWorkflowTests.TimeConfiguration.class)
class FileWorkflowTests {

    private static final Instant START = Instant.parse("2026-12-05T04:00:00Z");
    private static final AtomicReference<Instant> TIME = new AtomicReference<>(START);

    @TempDir
    static Path files;

    @Autowired
    private FileService fileService;
    @Autowired private com.miyu.backend.service.IntegrityService integrity;
    @Autowired private com.miyu.backend.service.LifecycleService lifecycle;
    @Autowired private org.springframework.transaction.support.TransactionTemplate transaction;
    @Autowired private AccessRequestService accessRequests;
    @Autowired private WorkspaceService workspaceService;
    @Autowired private ApprovalService approvalService;
    @Autowired private AuditService auditService;
    @Autowired private ClassificationService classificationService;

    @Autowired
    private ShareService sharing;

    @Autowired private HutbKnowledgeService knowledge;
    @Autowired private CampusKnowledgeRepository catalog;
    @MockitoBean private AppleKnowledgeEmbedding embedding;
    @MockitoSpyBean private ClamAvScanner scanner;
    @MockitoSpyBean private LifecycleRepository history;

    @Autowired
    private Environment environment;

    @DynamicPropertySource
    static void testStorage(DynamicPropertyRegistry properties) {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        properties.add("MIYU_FILE_STORAGE_KEY", () -> Base64.getEncoder().encodeToString(key));
        properties.add("miyu.storage.directory", () -> files.toString());
        properties.add("miyu.upload.max-file-bytes", () -> "96");
        properties.add("miyu.upload.account-quota-bytes", () -> "180");
    }

    /** EICAR 官方无害测试串仅在内存构造，验证真实引擎。禁止放入上传示例、审计或报告。 */
    @Test
    void clamAvBlocksTestMarkerWithoutChangingStorageOrVersion() throws Exception {
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID();
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        byte[] marker = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"
                .getBytes(StandardCharsets.US_ASCII);
        try {
            seed(fixtures, department, owner, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
            byte[] safe = "合成文本".getBytes(StandardCharsets.UTF_8);
            var file = fileService.upload(call(owner), "合成.txt", safe, "INTERNAL", null);
            long count;
            try (var stream = Files.list(files)) { count = stream.count(); }
            rejected(() -> fileService.upload(call(owner), "检测.txt", marker, "INTERNAL", null),
                    422, "FILE_THREAT_DETECTED");
            rejected(() -> lifecycle.upload(call(owner), file.id(), file.versionId(), file.name(), marker, ""),
                    422, "FILE_THREAT_DETECTED");
            try (var stream = Files.list(files)) { assertThat(stream.count()).isEqualTo(count); }
            assertThat(fileService.usedBytes(call(owner))).isEqualTo(safe.length);
            assertThat(lifecycle.versions(call(owner), file.id())).hasSize(1);
            assertThat(fileService.download(call(owner), file.id())).isEqualTo(safe);
            assertThat(fixtures.sql("""
                    SELECT action FROM audit_events WHERE actor_id=? AND outcome='DENIED'
                    AND reason_code='FILE_THREAT_DETECTED'
                    """).param(owner.toString()).query(String.class).list())
                    .containsExactlyInAnyOrder("FILE_UPLOAD", "FILE_VERSION_UPLOADED");
        } finally {
            fixtures.sql("DELETE FROM audit_events WHERE actor_id=? AND target_id IS NULL").param(owner.toString()).update();
            cleanup(fixtures, department, owner);
        }
    }

    /** 让两次上传竞争同一份剩余额度，验证并发下不会重复占用。 */
    @Test
    void concurrentUploadsCannotReserveTheSameQuota() throws Exception {
        UUID department = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成配额验证部')").param(department.toString()).update();
            addAccount(fixtures, department, owner, "EMPLOYEE");
            byte[] oversize = emptyZipWithComment(97);
            rejected(() -> fileService.upload(call(owner), "超限合成包.zip", oversize, "INTERNAL", null),
                    413, "FILE_TOO_LARGE");
            byte[] body = emptyZipWithComment(91);
            // 两个合法 ZIP 都小于 96 字节单件限制，但累计超过 180 字节配额。配额按原件字节计入，包含 ZIP 注释。
            var first = executor.submit(() -> tryUpload(owner, "合成并发一.zip", body));
            var second = executor.submit(() -> tryUpload(owner, "合成并发二.zip", body));
            assertThat(java.util.List.of(first.get(), second.get())).containsExactlyInAnyOrder("CREATED", "QUOTA_EXCEEDED");
            assertThat(fixtures.sql("SELECT COUNT(*) FROM file_entries WHERE owner_id = ?").param(owner.toString())
                    .query(Integer.class).single()).isEqualTo(1);
            var storageKey = fixtures.sql("""
                    SELECT v.storage_key FROM file_versions v JOIN file_entries f ON f.id = v.file_id
                    WHERE f.owner_id = ? AND v.size_bytes = ?
                    """).params(owner.toString(), body.length).query(String.class).single();
            assertThat(Files.readAllBytes(files.resolve(storageKey))).isNotEqualTo(body);
        } finally {
            fixtures.sql("DELETE FROM audit_events WHERE actor_id = ? AND target_id IS NULL").param(owner.toString()).update();
            cleanup(fixtures, department, owner);
        }
    }

    /**
     * 两位主管同时批复同一笔待审申请，每个线程使用独立事务。
     * 除了返回值，还要核对申请人、授权来源和成功、冲突两次审计。
     */
    @Test
    void concurrentApproversCanIssueOnlyOneGrant() throws Exception {
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID(), applicant = UUID.randomUUID();
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        var fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            seed(fixtures, department, owner, applicant, first, UUID.randomUUID());
            addAccount(fixtures, department, second, "ADMIN");
            byte[] contents = "synthetic quote".getBytes(StandardCharsets.UTF_8);
            var file = fileService.upload(call(owner), "并发复核.txt", contents, "INTERNAL", applicant);
            var request = accessRequests.request(call(applicant), file.id(), true, true, "合成复核");
            var last = START.plus(Duration.ofDays(30));
            // 允许恰好 30 天，多一微秒即拒绝，拒绝后仍须可以批复同一申请。
            for (var invalid : List.of(START.minusSeconds(1), START, last.plusNanos(1000))) {
                rejected(() -> approvalService.decide(call(first), request, true, invalid, null, null, Set.of("VIEW", "DOWNLOAD")), 422, "ACL_EXPIRY_INVALID");
            }
            assertThat(fixtures.sql("SELECT status FROM access_requests WHERE id=?")
                    .param(request.toString()).query(String.class).single()).isEqualTo("PENDING");

            var gate = new CountDownLatch(2);
            var attempts = List.of(first, second).stream().map(actor -> pool.<UUID>submit(() -> {
                gate.countDown();
                assertThat(gate.await(5, TimeUnit.SECONDS)).isTrue();
                try {
                    var decision = approvalService.decide(call(actor), request, true, last, null, null, Set.of("VIEW", "DOWNLOAD"));
                    assertThat(decision.expiresAt()).isEqualTo(last);
                    return decision.grantId();
                } catch (FileWorkflowException conflict) {
                    assertThat(conflict.status()).isEqualTo(409);
                    assertThat(conflict.code()).isEqualTo("REQUEST_DECIDED");
                    return null;
                }
            })).toList();
            var left = attempts.get(0).get(10, TimeUnit.SECONDS);
            var right = attempts.get(1).get(10, TimeUnit.SECONDS);
            assertThat((left == null) != (right == null)).isTrue();
            var winner = (left == null ? second : first).toString();
            var loser = (left == null ? first : second).toString();
            var grantId = (left == null ? right : left).toString();
            var issued = fixtures.sql("""
                    SELECT a.id FROM file_acl a JOIN access_requests r ON r.id=a.source_access_request_id
                    WHERE a.file_id=? AND r.id=? AND a.subject_id=? AND a.granted_by=?
                      AND r.decided_by=a.granted_by AND r.status='APPROVED'
                    """).params(file.id().toString(), request.toString(), applicant.toString(), winner)
                    .query(String.class).list();
            assertThat(issued).containsExactly(grantId);
            assertThat(fixtures.sql("SELECT COUNT(*) FROM file_acl WHERE file_id=?")
                    .param(file.id().toString()).query(Integer.class).single()).isOne();
            var events = fixtures.sql("""
                    SELECT actor_id, action, outcome FROM audit_events WHERE access_request_id=?
                     AND action IN ('ACCESS_REQUEST_APPROVED','ACCESS_DECISION_DUPLICATE')
                    """).param(request.toString()).query((row,n) ->
                            List.of(row.getString("actor_id"), row.getString("action"), row.getString("outcome"))).list();
            assertThat(events).containsExactlyInAnyOrder(List.of(winner, "ACCESS_REQUEST_APPROVED", "SUCCESS"),
                    List.of(loser, "ACCESS_DECISION_DUPLICATE", "DENIED"));
            assertThat(fileService.download(call(applicant), file.id())).isEqualTo(contents);
        } finally {
            cleanup(fixtures, department, owner);
        }
    }

    /**
     * 在独立事务中先锁定审批人并撤销岗位，模拟成员资格调整先于批复。
     * 确认第二个连接实际等待 InnoDB 行锁，再提交变更。该断言不能由顺序调用替代。
     */
    @Test
    void approvalWaitsForCommittedReviewerChange() throws Exception {
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID(), applicant = UUID.randomUUID();
        UUID reviewer = UUID.randomUUID();
        var source = new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password"));
        var fixtures = JdbcClient.create(source);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            seed(fixtures, department, owner, applicant, reviewer, UUID.randomUUID());
            var file = fileService.upload(call(owner), "合成岗位调整.txt", new byte[]{65}, "INTERNAL", applicant);
            var request = accessRequests.request(call(applicant), file.id(), true, false, "合成复核");
            try (var change = source.getConnection()) {
                change.setAutoCommit(false);
                try (var lock = change.prepareStatement("SELECT id FROM accounts WHERE id=? FOR UPDATE");
                     var remove = change.prepareStatement("DELETE FROM account_roles WHERE account_id=? AND role_id='ADMIN'")) {
                    lock.setString(1, reviewer.toString());
                    try (var row = lock.executeQuery()) { assertThat(row.next()).isTrue(); }
                    remove.setString(1, reviewer.toString());
                    assertThat(remove.executeUpdate()).isOne();
                }
                var decision = pool.submit(() -> rejected(() -> approvalService.decide(
                        call(reviewer), request, true, null, null, null, Set.of("VIEW")), 403, "FORBIDDEN"));
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (fixtures.sql("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_current_waits'")
                        .query((row, i) -> row.getLong(2)).single() == 0) {
                    assertThat(decision.isDone()).isFalse();
                    assertThat(System.nanoTime()).isLessThan(limit);
                    Thread.sleep(5);
                }
                change.commit();
                decision.get(5, TimeUnit.SECONDS);
            }
            rejected(() -> approvalService.decide(call(reviewer), request, false, null, "合成驳回",
                    null, Set.of()), 403, "FORBIDDEN");
            assertThat(fixtures.sql("SELECT status FROM access_requests WHERE id=?")
                    .param(request.toString()).query(String.class).single()).isEqualTo("PENDING");
            assertThat(fixtures.sql("SELECT COUNT(*) FROM file_acl WHERE source_access_request_id=?")
                    .param(request.toString()).query(Integer.class).single()).isZero();
            assertThat(fixtures.sql("SELECT COUNT(*) FROM audit_events WHERE actor_id=? AND outcome='SUCCESS'")
                    .param(reviewer.toString()).query(Integer.class).single()).isZero();
        } finally {
            fixtures.sql("DELETE FROM audit_events WHERE actor_id=?").param(reviewer.toString()).update();
            cleanup(fixtures, department, owner);
        }
    }

    /** 暂停一份新上传的扫描，另一份同文件换版仍能提交。放行真实扫描后，旧表单必须重新比对版本。 */
    @Test
    void slowScanDoesNotBlockReplacementOrOverwriteWinner() throws Exception {
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID();
        var fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            seed(fixtures, department, owner, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
            var file = fileService.upload(call(owner), "合成检测顺序.txt", new byte[]{65}, "INTERNAL", null);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            byte[] delayed = {66}, winner = {67};
            doAnswer(invocation -> {
                entered.countDown();
                assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
                return invocation.callRealMethod();
            }).when(scanner).inspect(delayed);
            var first = pool.submit(() -> rejected(() -> lifecycle.upload(call(owner), file.id(),
                    file.versionId(), file.name(), delayed, ""), 409, "VERSION_CHANGED"));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var next = pool.submit(() -> lifecycle.upload(call(owner), file.id(),
                        file.versionId(), file.name(), winner, ""));
                assertThat(next.get(5, TimeUnit.SECONDS).id()).isNotEqualTo(file.versionId());
            } finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
            assertThat(fileService.download(call(owner), file.id())).isEqualTo(winner);
            assertThat(lifecycle.versions(call(owner), file.id())).hasSize(2);
        } finally {
            cleanup(fixtures, department, owner);
        }
    }

    /** 回收必须使用同一观察时间。即使处理分享期间越过另一笔 ACL 的截止时刻，也不应漏掉撤销审计。 */
    @Test
    void trashUsesOneInstantForGrantExpiry() {
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID(), member = UUID.randomUUID();
        var fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        try {
            seed(fixtures, department, owner, member, UUID.randomUUID(), UUID.randomUUID());
            var file = fileService.upload(call(owner), "合成截止.txt", new byte[]{65}, "INTERNAL", null);
            var pending = insertGrant(fixtures, file.id(), owner, member, "VIEW", START.minusSeconds(1), START.plusSeconds(1));
            insertGrant(fixtures, file.id(), owner, member, "DOWNLOAD", START.minusSeconds(1), START);
            var call = call(owner);
            doAnswer(invocation -> {
                invocation.callRealMethod();
                TIME.set(START.plusSeconds(2));
                return null;
            }).when(history).retireShares(call, file.id(), "FILE_TRASHED", LocalDateTime.ofInstant(START, ZoneOffset.UTC));
            lifecycle.trash(call, file.id(), null);
            assertThat(TIME.get()).isEqualTo(START.plusSeconds(2));
            assertThat(fixtures.sql("SELECT id FROM file_acl WHERE file_id=? AND revoked_at IS NOT NULL")
                    .param(file.id().toString()).query(String.class).list()).containsExactly(pending.toString());
            assertThat(fixtures.sql("""
                    SELECT acl_id FROM audit_events WHERE target_id=? AND action='ACL_REVOKED'
                    AND outcome='SUCCESS' AND reason_code='FILE_TRASHED'
                    """).param(file.id().toString()).query(String.class).list()).containsExactly(pending.toString());
        } finally {
            TIME.set(START);
            cleanup(fixtures, department, owner);
        }
    }

    /** 同一基准版本的并发上传只能成功一次。事务明确回滚时，私有存储不得残留新增对象。 */
    @Test
    void serializesWritersAndCleansUpRollback() throws Exception {
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID();
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            seed(fixtures, department, owner, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
            byte[] body = "synthetic".getBytes(StandardCharsets.UTF_8);
            var file = fileService.upload(call(owner), "并发交付.txt", body, "INTERNAL", null);
            var gate = new CountDownLatch(1);
            java.util.concurrent.Callable<String> write = () -> {
                gate.await(5, TimeUnit.SECONDS);
                try {
                    lifecycle.upload(call(owner), file.id(), file.versionId(), file.name(), body, "");
                    return "CREATED";
                } catch (FileWorkflowException failure) { return failure.code(); }
            };
            var first = executor.submit(write);
            var second = executor.submit(write);
            gate.countDown();
            assertThat(java.util.List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("CREATED", "VERSION_CHANGED");
            var current = lifecycle.versions(call(owner), file.id()).getFirst();
            assertThat(current.number()).isEqualTo(2);
            long before;
            try (var keys = Files.list(files)) { before = keys.count(); }
            transaction.executeWithoutResult(status -> {
                var candidate = lifecycle.upload(call(owner), file.id(), current.id(), file.name(), body, "合成回滚");
                assertThat(candidate.number()).isEqualTo(3);
                status.setRollbackOnly();
            });
            try (var keys = Files.list(files)) { assertThat(keys.count()).isEqualTo(before); }
            assertThat(fileService.usedBytes(call(owner))).isEqualTo(body.length * 2L);
            assertThat(lifecycle.versions(call(owner), file.id())).hasSize(2);
            var big = "a".repeat(90).getBytes(StandardCharsets.UTF_8);
            var third = lifecycle.upload(call(owner), file.id(), current.id(), file.name(), big, "");
            rejected(() -> lifecycle.upload(call(owner), file.id(), third.id(), file.name(), big, ""), 422, "QUOTA_EXCEEDED");
            lifecycle.trash(call(owner), file.id(), null);
            assertThat(fileService.usedBytes(call(owner))).isEqualTo(body.length * 2L + big.length);
            rejected(() -> fileService.upload(call(owner), "另一个.txt", big, "INTERNAL", null), 422, "QUOTA_EXCEEDED");
        } finally {
            fixtures.sql("DELETE FROM audit_events WHERE actor_id = ? AND target_id IS NULL").param(owner.toString()).update();
            cleanup(fixtures, department, owner);
        }
    }

    /** 先按账号判断能否访问，只有获准访问者才应收到具体的原件故障原因。 */
    @Test
    void recordsSpecificStorageFailuresOnlyAfterVerifyingAccess() throws IOException {
        UUID department = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        try {
            seed(fixtures, department, owner, recipient, UUID.randomUUID(), UUID.randomUUID());
            byte[] body = "合成正文".getBytes(StandardCharsets.UTF_8);
            var file = fileService.upload(call(owner), "合成存储故障.txt", body, "INTERNAL", recipient);
            var share = sharing.create(call(owner), new ShareService.Input(file.id(), "INVITED", List.of(recipient),
                    "DOWNLOAD", START.plus(Duration.ofHours(1)), null, true, null, file.versionId(), UUID.randomUUID()));
            UUID session = UUID.randomUUID();
            var ticket = sharing.redeem(call(recipient), session, share.linkToken(), null);
            Path object = files.resolve(fixtures.sql("SELECT storage_key FROM file_versions WHERE id = ?")
                    .param(file.versionId().toString()).query(String.class).single());
            byte[] encrypted = Files.readAllBytes(object);
            Files.delete(object);

            // 同一份缺失的合成文件，有权者看见存储故障，未取得直接授权的收件人仍只看见原有的申请提示。
            rejected(() -> fileService.readContent(call(owner), file.id(), false), 503, "FILE_CONTENT_MISSING");
            rejected(() -> fileService.readContent(call(recipient), file.id(), false), 403, "ACCESS_REQUESTABLE");
            rejected(() -> sharing.content(call(recipient), session, share.linkToken(), ticket.accessTicket(), true, 1),
                    503, "FILE_CONTENT_MISSING");

            Files.createDirectory(object);
            rejected(() -> fileService.download(call(owner), file.id()), 503, "FILE_CONTENT_UNREADABLE");
            Files.delete(object);
            byte[] corrupt = encrypted.clone();
            corrupt[0] ^= 1;
            Files.write(object, corrupt);
            rejected(() -> fileService.download(call(owner), file.id()), 503, "FILE_INTEGRITY_FAILED");
            Files.write(object, encrypted);
            // 受损后即使修复原件，也需要成功复检。先解除第一次隔离，再独立验证长度不一致的拒绝。
            var repair = integrity.submit(call(owner), file.id());
            integrity.process(repair.id());
            assertThat(integrity.check(call(owner), repair.id()).status()).isEqualTo("VERIFIED");
            // 恢复时密文可能完整而版本记录来自另一批备份。两条授权路径都不得交付长度不一致的正文。
            fixtures.sql("UPDATE file_versions SET size_bytes = ? WHERE id = ?")
                    .params(body.length + 1, file.versionId().toString()).update();
            rejected(() -> fileService.download(call(owner), file.id()), 503, "FILE_INTEGRITY_FAILED");
            rejected(() -> sharing.content(call(recipient), session, share.linkToken(), ticket.accessTicket(), true, 1),
                    503, "FILE_INTEGRITY_FAILED");
            rejected(() -> fileService.download(call(recipient), file.id()), 403, "ACCESS_REQUESTABLE");
            fixtures.sql("UPDATE file_versions SET size_bytes = ? WHERE id = ?")
                    .params(body.length, file.versionId().toString()).update();
            var lengthRepair = integrity.submit(call(owner), file.id());
            integrity.process(lengthRepair.id());
            assertThat(fileService.download(call(owner), file.id())).containsExactly(body);
            assertThat(fixtures.sql("""
                    SELECT CONCAT(action, ':', reason_code) FROM audit_events WHERE target_id = ? AND outcome = 'FAILURE'
                    """).param(file.id().toString()).query(String.class).list()).containsExactlyInAnyOrder(
                            "FILE_PREVIEW:FILE_CONTENT_MISSING", "SHARE_DOWNLOAD:FILE_CONTENT_MISSING",
                            "FILE_DOWNLOAD:FILE_CONTENT_UNREADABLE", "FILE_DOWNLOAD:FILE_INTEGRITY_FAILED",
                            "FILE_DOWNLOAD:FILE_INTEGRITY_FAILED", "SHARE_DOWNLOAD:FILE_INTEGRITY_FAILED");
        } finally {
            cleanup(fixtures, department, owner);
        }
    }

    private static byte[] emptyZipWithComment(int length) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var archive = new ZipOutputStream(bytes)) {
            archive.setComment("x".repeat(length - 22));
        }
        return bytes.toByteArray();
    }

    private String tryUpload(UUID owner, String name, byte[] body) {
        try {
            fileService.upload(call(owner), name, body, "INTERNAL", null);
            return "CREATED";
        } catch (FileWorkflowException error) {
            return error.code();
        }
    }

    /** 沿上传、拒绝、申请、审批和下载走一遍，再验证到期与主动撤权后均会拒绝，并核对审计。 */
    @Test
    void verifiesAuthorizationExpiryRevocationAndAuditWithSyntheticFiles() throws Exception {
        UUID department = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID applicant = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        UUID auditor = UUID.randomUUID();
        byte[] body = "合成文档内容".getBytes(StandardCharsets.UTF_8);
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));

        try {
            seed(fixtures, department, owner, applicant, admin, auditor);
            FileInfo file = fileService.upload(call(owner), "合成撤权.txt", body, "CONFIDENTIAL", applicant);
            String storageKey = fixtures.sql("SELECT storage_key FROM file_versions WHERE id = ?")
                    .param(file.versionId().toString()).query(String.class).single();
            assertThat(Arrays.equals(Files.readAllBytes(files.resolve(storageKey)), body)).isFalse();
            rejected(() -> fileService.view(call(applicant), file.id()), 403, "ACCESS_REQUESTABLE");
            rejected(() -> fileService.download(call(admin), file.id()), 404, "NOT_FOUND");
            rejected(() -> fileService.view(call(auditor), file.id()), 404, "NOT_FOUND");

            UUID request = accessRequests.request(call(applicant), file.id(), true, true, "合成理由");
            rejected(() -> accessRequests.request(call(applicant), file.id(), true, true, "重复合成理由"), 409, "REQUEST_PENDING");
            Decision approved = approvalService.decide(call(admin), request, true, null, null, null, Set.of("VIEW", "DOWNLOAD"));
            assertThat(approved.expiresAt()).isEqualTo(START.plus(Duration.ofDays(7)));
            rejected(() -> approvalService.decide(call(admin), request, true, null, null, null, Set.of("VIEW", "DOWNLOAD")), 409, "REQUEST_DECIDED");
            assertThat(fileService.download(call(applicant), file.id())).containsExactly(body);
            rejected(() -> approvalService.revoke(call(admin), file.id(), approved.grantId()), 403, "FORBIDDEN");
            approvalService.revoke(call(owner), file.id(), approved.grantId());
            approvalService.revoke(call(owner), file.id(), approved.grantId());
            rejected(() -> fileService.download(call(applicant), file.id()), 403, "ACL_REVOKED");
            assertThat(fixtures.sql("SELECT status FROM access_requests WHERE id = ?")
                    .param(request.toString()).query(String.class).single()).isEqualTo("APPROVED");

            var trail = auditService.auditTrail(call(auditor), file.id());
            assertThat(trail.stream().filter(event -> "ACL_REVOKED".equals(event.action()) && "SUCCESS".equals(event.outcome())))
                    .hasSize(1);
            assertThat(trail).anySatisfy(event -> {
                assertThat(event.action()).isEqualTo("FILE_DOWNLOAD");
                assertThat(event.outcome()).isEqualTo("DENIED");
                assertThat(event.reasonCode()).isEqualTo("ACL_REVOKED");
                assertThat(event.grantId()).isEqualTo(approved.grantId());
                assertThat(event.accessRequestId()).isEqualTo(request);
            });
            rejected(() -> auditService.auditTrail(call(applicant), file.id()), 403, "FORBIDDEN");

            // 撤权后的新申请可立即提交，重新审批产生独立凭证，旧授权仍保留撤销记录。
            UUID freshRequest = accessRequests.request(call(applicant), file.id(), true, false, "合成重申");
            Decision viewOnly = approvalService.decide(call(admin), freshRequest, true, null, null, null, Set.of("VIEW"));
            assertThat(viewOnly.grantId()).isNotEqualTo(approved.grantId());
            assertThat(fileService.readContent(call(applicant), file.id(), false).body()).containsExactly(body);
            rejected(() -> fileService.download(call(applicant), file.id()), 403, "ACL_REVOKED");
            UUID upgrade = accessRequests.request(call(applicant), file.id(), false, true, "单独申请下载");
            rejected(() -> accessRequests.request(call(applicant), file.id(), false, true, "重复升级"), 409, "REQUEST_PENDING");
            approvalService.decide(call(admin), upgrade, true, null, null, null, Set.of("DOWNLOAD"));
            assertThat(fileService.download(call(applicant), file.id())).containsExactly(body);
            approvalService.revoke(call(owner), file.id(), viewOnly.grantId());
            rejected(() -> fileService.download(call(applicant), file.id()), 403, "ACL_REVOKED");

            // 到期与撤销使用独立文件验证，从而明确每次拒绝对应的授权来源。
            FileInfo expiring = fileService.upload(call(owner), "合成到期.txt", body, "INTERNAL", applicant);
            UUID secondRequest = accessRequests.request(call(applicant), expiring.id(), true, true, "另一份合成文件");
            Instant expiry = START.plus(Duration.ofHours(1));
            approvalService.decide(call(admin), secondRequest, true, expiry, null, null, Set.of("VIEW", "DOWNLOAD"));
            TIME.set(expiry.minus(1, java.time.temporal.ChronoUnit.MICROS));
            assertThat(fileService.download(call(applicant), expiring.id())).containsExactly(body);
            TIME.set(expiry);
            rejected(() -> fileService.download(call(applicant), expiring.id()), 403, "ACL_EXPIRED");

            FileInfo self = fileService.upload(call(owner), "合成自审.txt", body, "INTERNAL", admin);
            UUID ownRequest = accessRequests.request(call(admin), self.id(), true, false, "申请查看合成文件");
            rejected(() -> approvalService.decide(call(admin), ownRequest, true, null, null, null, Set.of("VIEW")), 403, "SELF_APPROVAL_FORBIDDEN");
            // 自审限制同时覆盖驳回。未经独立审批，不能让本人终结待审单或生成文件权限。
            rejected(() -> approvalService.decide(call(admin), ownRequest, false, null, "合成驳回理由", null, Set.of()),
                    403, "SELF_APPROVAL_FORBIDDEN");
            assertThat(fixtures.sql("SELECT status FROM access_requests WHERE id = ?")
                    .param(ownRequest.toString()).query(String.class).single()).isEqualTo("PENDING");
            assertThat(fixtures.sql("SELECT COUNT(*) FROM file_acl WHERE file_id=?")
                    .param(self.id().toString()).query(Integer.class).single()).isZero();
            assertThat(fixtures.sql("""
                    SELECT COUNT(*) FROM audit_events WHERE access_request_id=? AND actor_id=?
                    AND action='ACCESS_SELF_APPROVAL_DENIED' AND outcome='DENIED' AND reason_code='SELF_APPROVAL_FORBIDDEN'
                    """).params(ownRequest.toString(),admin.toString()).query(Integer.class).single()).isEqualTo(2);
        } finally {
            // 当前时钟供同一测试类中的用例共享。即使数据库清理异常，也不能让后续用例沿用到期时刻。
            TIME.set(START);
            cleanup(fixtures, department, owner);
        }
    }

    /** 在同一文件上改变历史条数和分享数。每次撤销一笔独立冗余授权，维持剩余分享可用。 */
    @Test
    void measuresCommittedRevocationsAndComparesHistoryReads(
            @Autowired JdbcClient db, @Autowired com.miyu.backend.security.FileAccessPolicy access,
            @Autowired com.miyu.backend.repository.ShareAuthorityRepository grants) {
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID();
        UUID creator = UUID.randomUUID(), recipient = UUID.randomUUID();
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        try {
            seed(fixtures, department, owner, creator, recipient, UUID.randomUUID());
            UUID file = fileService.upload(call(owner), "计时合成.txt", new byte[]{'a'}, "INTERNAL", null).id();
            var timing = new RevocationTiming(db, transaction, approvalService, access, grants,
                    file, owner, creator, LocalDateTime.ofInstant(START, ZoneOffset.UTC));
            Instant end = START.plusSeconds(3600);
            for (String action : List.of("VIEW", "DOWNLOAD", "SHARE")) {
                insertGrant(fixtures, file, owner, creator, action, START.minusSeconds(5), end);
            }
            int existing = 3;
            var active = new java.util.ArrayList<UUID>();
            for (int rows : List.of(16, 128)) {
                // 填入已过期的历史和本轮将逐项撤销的十二笔授权，组内总行数保持不变。
                for (int n = existing; n < rows - 12; n++) {
                    insertGrant(fixtures, file, owner, creator, "VIEW", START.minusSeconds(600 + n), START.minusSeconds(30));
                }
                var targets = new java.util.ArrayList<UUID>();
                for (int n = 0; n < 12; n++) {
                    targets.add(insertGrant(fixtures, file, owner, creator, "VIEW", START.minusSeconds(1), end));
                }
                existing = rows;
                int offset = 0;
                for (int count : rows == 16 ? List.of(1, 12) : List.of(12, 1)) {
                    while (active.size() > count) sharing.revoke(call(creator), active.removeLast());
                    while (active.size() < count) {
                        var input = new ShareService.Input(file, "INVITED", List.of(recipient),
                                active.size() % 2 == 0 ? "DOWNLOAD" : "PREVIEW", end, null, true, null, fileService.file(call(owner), file).currentVersionId(), UUID.randomUUID());
                        active.add(sharing.create(call(creator), input).share().id());
                    }
                    timing.measure(rows, count, targets.subList(offset, offset + 6));
                    offset += 6;
                }
            }
        } finally {
            cleanup(fixtures, department, owner);
        }
    }

    /** 在真实提交边界前主动回滚。交接、申请、授权和审计必须一起恢复，不能只恢复列表。 */
    @Test
    void noticeConsumptionAndAuditRollbackTogether() {
        var department = UUID.randomUUID();
        var owner = UUID.randomUUID();
        var member = UUID.randomUUID();
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        try {
            seed(fixtures, department, owner, member, UUID.randomUUID(), UUID.randomUUID());
            var actor = call(member);
            var saved = fileService.upload(call(owner), "合成交接.txt", new byte[] { 'A' }, "INTERNAL", member);
            transaction.executeWithoutResult(tx -> {
                accessRequests.request(actor, saved.id(), true, false, "合成核对", saved.versionId());
                assertThat(workspaceService.requestNotices(actor, 1, 5).total()).isZero();
                tx.setRollbackOnly();
            });
            assertThat(workspaceService.dashboard(actor, "SUMMARY").availableRequests()).isOne();
            transaction.executeWithoutResult(tx -> {
                approvalService.grant(call(owner), saved.id(), member, false, START.plusSeconds(300), null);
                assertThat(workspaceService.requestNotices(actor, 1, 5).total()).isZero();
                tx.setRollbackOnly();
            });
            assertThat(workspaceService.requestNotices(actor, 1, 5).items()).singleElement()
                    .satisfies(item -> assertThat(item.fileId()).isEqualTo(saved.id()));
            assertThat(fixtures.sql("""
                    SELECT COUNT(*) FROM audit_events WHERE target_id=? AND action IN ('ACL_GRANTED','ACCESS_REQUEST_SUBMITTED')
                    """).param(saved.id().toString()).query(Long.class).single()).isZero();
            assertThat(fixtures.sql("SELECT COUNT(*) FROM access_requests WHERE file_id=?").param(saved.id().toString())
                    .query(Long.class).single()).isZero();
            assertThat(fixtures.sql("SELECT COUNT(*) FROM file_acl WHERE file_id=?").param(saved.id().toString())
                    .query(Long.class).single()).isZero();
            accessRequests.request(actor, saved.id(), true, true, "回滚后首次提交", saved.versionId());
            assertThat(workspaceService.dashboard(actor, "DETAIL").availableRequests()).isZero();
        } finally {
            cleanup(fixtures, department, owner);
        }
    }

    static void seed(JdbcClient fixtures, UUID department, UUID owner, UUID applicant, UUID admin, UUID auditor) {
        fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成授权部')").param(department.toString()).update();
        addAccount(fixtures, department, owner, "EMPLOYEE");
        addAccount(fixtures, department, applicant, "EMPLOYEE");
        addAccount(fixtures, department, admin, "ADMIN");
        addAccount(fixtures, department, auditor, "AUDITOR");
    }

    /** 用重叠与中断的授权历史对照，区分连续持权和失权后重新获得权限。 */
    @Test
    void creatorKeepsOverlappingPermissionsButCannotRestoreSharesAfterAnAuthorityGap() {
        UUID department = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID creator = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        UUID auditor = UUID.randomUUID();
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        try {
            seed(fixtures, department, owner, creator, recipient, auditor);
            // 本用例验证可直发的委托分享。机密分享另覆审批期间授权中断和批准后的连续性。
            var file = fileService.upload(call(owner), "分享授权合成.txt", new byte[] { 'a' }, "INTERNAL", creator);
            Instant later = START.plus(Duration.ofHours(4));
            insertGrant(fixtures, file.id(), owner, creator, "VIEW", START.minusSeconds(1), later);
            insertGrant(fixtures, file.id(), owner, creator, "DOWNLOAD", START.minusSeconds(1), later);
            UUID first = insertGrant(fixtures, file.id(), owner, creator, "SHARE", START.minusSeconds(1), later);
            UUID second = insertGrant(fixtures, file.id(), owner, creator, "SHARE", START.minusSeconds(1), later);
            java.util.function.Supplier<ShareService.Input> input = () -> new ShareService.Input(file.id(), "INVITED", List.of(recipient), "DOWNLOAD",
                    START.plus(Duration.ofHours(3)), null, true, null, file.versionId(), UUID.randomUUID());
            var original = sharing.create(call(creator), input.get());
            UUID originalId = original.share().id();
            approvalService.revoke(call(owner), file.id(), first);
            assertThat(sharing.detail(call(creator), originalId).status()).isEqualTo("ACTIVE");
            // 多份权限来自不同的授权记录，列表批取区间后仍要和逐条详情一致。
            assertThat(sharing.list(call(creator), "ACTIVE", 1, 20).items())
                    .containsExactly(sharing.detail(call(creator), originalId));
            assertThat(sharing.list(call(recipient), null, 1, 20).total()).isZero();

            // 最后一条来源撤销时立即保存状态。直接查库验证旧链接从未被打开也能终止。
            approvalService.revoke(call(owner), file.id(), second);
            assertThat(fixtures.sql("SELECT revocation_reason FROM file_shares WHERE id = ?").param(originalId.toString())
                    .query(String.class).single()).isEqualTo("CREATOR_PERMISSION_LOST");
            assertThat(fixtures.sql("SELECT acl_id FROM audit_events WHERE share_id = ? AND action = 'SHARE_AUTHORITY_LOST'")
                    .param(originalId.toString()).query(String.class).single()).isEqualTo(second.toString());
            var gapStart = START.plus(Duration.ofHours(1));
            insertGrant(fixtures, file.id(), owner, creator, "SHARE", START, gapStart);
            rejected(() -> sharing.inspect(call(recipient), original.linkToken()), 410, "SHARE_UNAVAILABLE");
            var next = sharing.create(call(creator), input.get());

            // 时间越过到期点后才有新来源，连续区间仍能证明旧分享经历过权限缺口。
            TIME.set(gapStart.plusSeconds(2));
            insertGrant(fixtures, file.id(), owner, creator, "SHARE", gapStart.plusSeconds(1), later);
            assertThat(sharing.list(call(creator), "ACTIVE", 1, 1).total()).isZero();
            var stopped = sharing.list(call(creator), "REVOKED", 2, 1);
            assertThat(stopped.total()).isEqualTo(2);
            assertThat(stopped.items()).hasSize(1).allMatch(row -> "CREATOR_PERMISSION_LOST".equals(row.revocationReason()));
            rejected(() -> sharing.inspect(call(recipient), next.linkToken()), 410, "SHARE_UNAVAILABLE");
            assertThat(sharing.detail(call(creator), next.share().id()).revocationReason()).isEqualTo("CREATOR_PERMISSION_LOST");
            assertThat(sharing.create(call(creator), input.get()).share().status()).isEqualTo("ACTIVE");
        } finally {
            TIME.set(START);
            cleanup(fixtures, department, owner);
        }
    }

    /** 角色权限变化立即影响分享交付，恢复角色也不能重新启用旧分享。 */
    @Test
    void roleGrantChangesTakeEffectAndDoNotReviveOldShares() {
        UUID department = UUID.randomUUID(), creator = UUID.randomUUID(), recipient = UUID.randomUUID();
        String role = "TEST_" + UUID.randomUUID();
        var fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        try {
            fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成角色验证部')").param(department.toString()).update();
            fixtures.sql("INSERT INTO roles (id, name) VALUES (?, '合成角色')").param(role).update();
            addAccount(fixtures, department, creator, role);
            addAccount(fixtures, department, recipient, "COLLABORATOR");
            fixtures.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'MANAGE_FILES')").param(role).update();
            fixtures.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'UPLOAD_FILES')").param(role).update();
            var file = fileService.upload(call(creator), "合成角色.txt", new byte[]{65}, "INTERNAL", recipient);
            java.util.function.Supplier<ShareService.Input> input = () -> new ShareService.Input(file.id(), "INVITED", List.of(recipient), "PREVIEW",
                    START.plusSeconds(600), null, true, null, file.versionId(), UUID.randomUUID());
            var shared = sharing.create(call(creator), input.get());

            // 即便配置的是此前没有内置业务含义的角色，授权、移除及补授也在下一次请求生效。
            fixtures.sql("DELETE FROM role_permissions WHERE role_id = ?").param(role).update();
            sharing.terminateAfterRoleChange(call(creator), role);
            rejected(() -> fileService.view(call(creator), file.id()), 404, "NOT_FOUND");
            rejected(() -> sharing.list(call(creator), null, 1, 20), 403, "FORBIDDEN");
            fixtures.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'MANAGE_FILES')").param(role).update();
            assertThat(fileService.view(call(creator), file.id()).id()).isEqualTo(file.id());
            rejected(() -> sharing.inspect(call(recipient), shared.linkToken()), 410, "SHARE_UNAVAILABLE");
            assertThat(sharing.detail(call(creator), shared.share().id()).revocationReason()).isEqualTo("CREATOR_PERMISSION_LOST");

            // 其他角色依旧提供同一能力时，移除本角色的授权不影响新分享。
            var next = sharing.create(call(creator), input.get());
            fixtures.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, 'EMPLOYEE')").param(creator.toString()).update();
            fixtures.sql("DELETE FROM role_permissions WHERE role_id = ?").param(role).update();
            sharing.terminateAfterRoleChange(call(creator), role);
            assertThat(sharing.inspect(call(recipient), next.linkToken()).status()).isEqualTo("ACTIVE");
        } finally {
            cleanup(fixtures, department, creator);
            fixtures.sql("DELETE FROM role_permissions WHERE role_id = ?").param(role).update();
            fixtures.sql("DELETE FROM roles WHERE id = ?").param(role).update();
        }
    }

    /** 单独关闭上传或申请入口，确认已有文件权限和待处理审批仍符合策略。 */
    @Test
    void uploadAndRequestSwitchesDoNotRemoveFileAccessOrBlockPendingDecisions() {
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID(), applicant = UUID.randomUUID(), reviewer = UUID.randomUUID();
        String role = "TEST_" + UUID.randomUUID();
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        try {
            fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成独立授权组')").param(department.toString()).update();
            fixtures.sql("INSERT INTO roles (id, name) VALUES (?, '合成文件角色')").param(role).update();
            addAccount(fixtures, department, owner, "EMPLOYEE");
            addAccount(fixtures, department, applicant, role);
            addAccount(fixtures, department, reviewer, "ADMIN");
            fixtures.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'MANAGE_FILES')").param(role).update();
            var call = call(applicant);
            byte[] text = "合成资料".getBytes(StandardCharsets.UTF_8);
            rejected(() -> fileService.upload(call, "不可上传.txt", text, "INTERNAL", null), 403, "FORBIDDEN");
            rejected(() -> classificationService.suggestClassification(call, LocalClassificationDemo.Sample.PUBLIC_NOTICE), 403, "FORBIDDEN");
            rejected(() -> classificationService.classificationFixture(call, LocalTextClassification.Fixture.PUBLIC_NOTICE), 403, "FORBIDDEN");
            rejected(() -> classificationService.suggestFromLocalModel(call, LocalTextClassification.Fixture.PUBLIC_NOTICE), 403, "FORBIDDEN");
            rejected(() -> fileService.upload(call(owner), "指定申请.txt", text, "INTERNAL", applicant), 422, "POLICY_BLOCKED");

            fixtures.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'REQUEST_ACCESS')").param(role).update();
            var file = fileService.upload(call(owner), "指定申请.txt", text, "INTERNAL", applicant);
            UUID pending = accessRequests.request(call(applicant), file.id(), true, false, "合成用途");
            fixtures.sql("DELETE FROM role_permissions WHERE role_id = ? AND permission_code = 'REQUEST_ACCESS'").param(role).update();
            // 已登记的单据可以继续批复。批准后的查看资格仍保留，新的下载申请与可申请提示则关闭。
            rejected(() -> fileService.view(call(applicant), file.id()), 404, "NOT_FOUND");
            approvalService.decide(call(reviewer), pending, true, null, null, null, Set.of("VIEW"));
            assertThat(fileService.view(call(applicant), file.id()).id()).isEqualTo(file.id());
            rejected(() -> accessRequests.request(call(applicant), file.id(), false, true, "合成下载用途"), 403, "FORBIDDEN");
            assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> fileService.download(call(applicant), file.id()))
                    .satisfies(error -> {
                        assertThat(error.code()).isEqualTo("DOWNLOAD_NOT_GRANTED");
                        assertThat(error.details()).doesNotContainKey("requestablePermissions");
                    });
            fixtures.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'REQUEST_ACCESS')").param(role).update();
            assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(() -> fileService.download(call(applicant), file.id()))
                    .satisfies(error -> assertThat(error.details()).containsEntry("requestablePermissions", List.of("DOWNLOAD")));
            assertThat(accessRequests.request(call(applicant), file.id(), false, true, "合成下载用途")).isNotNull();
            fixtures.sql("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'UPLOAD_FILES')").param(role).update();
            assertThat(classificationService.suggestClassification(call(applicant), LocalClassificationDemo.Sample.PUBLIC_NOTICE).status()).isEqualTo("AVAILABLE");
        } finally {
            fixtures.sql("DELETE FROM audit_events WHERE actor_id = ? AND target_id IS NULL").param(applicant.toString()).update();
            cleanup(fixtures, department, owner);
            fixtures.sql("DELETE FROM role_permissions WHERE role_id = ?").param(role).update();
            fixtures.sql("DELETE FROM roles WHERE id = ?").param(role).update();
        }
    }

    static UUID insertGrant(JdbcClient fixtures, UUID file, UUID owner, UUID subject, String permission,
                                    Instant start, Instant expiry) {
        UUID id = UUID.randomUUID();
        fixtures.sql("""
                INSERT INTO file_acl (id, file_id, subject_id, granted_by, permissions, created_at, expires_at)
                    VALUES (?, ?, ?, ?, JSON_ARRAY(?), ?, ?)
                """).params(id.toString(), file.toString(), subject.toString(), owner.toString(), permission,
                        LocalDateTime.ofInstant(start, ZoneOffset.UTC), LocalDateTime.ofInstant(expiry, ZoneOffset.UTC)).update();
        return id;
    }

    /** 成员被移出后，本次回答与后续访问都必须拒绝。单独命名以便验收器确认该分支已运行。 */
    @Test
    void removedMemberCannotReceiveInFlightAnswer() throws Exception {
        checkKnowledgeRevocationDuringAnswer(true);
    }

    /** 资料下架后仍有成员资格，但旧答案与引用不能返回或进入下一轮检索。 */
    @Test
    void unpublishedSourceDiscardsInFlightCitations() throws Exception {
        checkKnowledgeRevocationDuringAnswer(false);
    }

    /** 暂停本地检索，等待成员移除或资料下架提交后再继续。两条路径共用同一时序和夹具。 */
    private void checkKnowledgeRevocationDuringAnswer(boolean removeMember) throws Exception {
        UUID department = UUID.randomUUID();
        UUID reader = UUID.randomUUID();
        UUID document = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        var subject = new HutbKnowledge.Subject(call(reader), session);
        var enteredAnswer = new CountDownLatch(1);
        var resumeAnswer = new CountDownLatch(1);
        when(embedding.vectors(anyList())).thenAnswer(invocation -> {
            enteredAnswer.countDown();
            assertThat(resumeAnswer.await(8, TimeUnit.SECONDS)).isTrue();
            return java.util.Optional.empty();
        });
        JdbcClient fixtures = JdbcClient.create(new DriverManagerDataSource(
                environment.getRequiredProperty("spring.flyway.url"), environment.getRequiredProperty("spring.flyway.user"),
                environment.getRequiredProperty("spring.flyway.password")));
        String question = "合成教学记录如何查询？";
        try {
            fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成教学部')").param(department.toString()).update();
            addAccount(fixtures, department, reader, "EMPLOYEE");
            catalog.addActiveMember(reader);
            catalog.insertDraft(document, "test-" + document);
            catalog.insertVersion(document, 1, "0".repeat(64), """
                    {"title":"合成教学记录","topic":"教务学籍","questions":["合成教学记录如何查询？"],
                     "facts":["合成测试依据"],"sources":[]}
                    """);
            catalog.updateStatus(document, "PUBLISHED");
            byte[] refreshHash = new byte[32];
            new SecureRandom().nextBytes(refreshHash);
            fixtures.sql("""
                    INSERT INTO account_sessions (id, account_id, refresh_token_hash, created_at, expires_at)
                    VALUES (?, ?, ?, ?, ?)
                    """).params(session.toString(), reader.toString(), refreshHash,
                    LocalDateTime.ofInstant(START.minusSeconds(1), ZoneOffset.UTC),
                    LocalDateTime.ofInstant(START.plus(Duration.ofHours(1)), ZoneOffset.UTC)).update();

            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                // localOnly 确保测试不请求公开网页。等待期间没有持有数据库锁，撤权可直接提交。
                var inProgress = executor.submit(() -> knowledge.ask(subject, question, true));
                try {
                    assertThat(enteredAnswer.await(5, TimeUnit.SECONDS)).isTrue();
                    if (removeMember) assertThat(catalog.removeMember(reader)).isOne();
                    else catalog.updateStatus(document, "REMOVED");
                } finally {
                    resumeAnswer.countDown();
                }
                var fresh = new HutbKnowledge.Subject(call(reader), session);
                if (removeMember) {
                    assertThatExceptionOfType(java.util.concurrent.ExecutionException.class)
                            .isThrownBy(() -> inProgress.get(8, TimeUnit.SECONDS))
                            .withCauseInstanceOf(FileWorkflowException.class).satisfies(error -> {
                                var reason = (FileWorkflowException) error.getCause();
                                assertThat(reason.status()).isEqualTo(404);
                                assertThat(reason.code()).isEqualTo("NOT_FOUND");
                            });
                    rejected(() -> knowledge.ask(fresh, question, true), 404, "NOT_FOUND");
                    return;
                }
                var result = inProgress.get(8, TimeUnit.SECONDS);
                assertThat(result.status()).isEqualTo("INSUFFICIENT_EVIDENCE");
                assertThat(result.answer()).isEmpty();
                assertThat(result.citations()).isEmpty();
                assertThat(result.retrieval()).isEqualTo("NONE");
                assertThat(result.generation()).isEqualTo("NOT_RUN");
                assertThat(knowledge.ask(fresh, question, true).citations()).isEmpty();
            }
            var trail = fixtures.sql("SELECT reason_code, knowledge_sources FROM audit_events WHERE request_id = ?")
                    .param(subject.call().requestId().toString()).query((row, index) ->
                            List.of(row.getString("reason_code"), row.getString("knowledge_sources"))).single();
            assertThat(trail).containsExactly("KNOWLEDGE_SOURCE_CHANGED", "[]");
        } finally {
            // 只清理本次随机编号的测试夹具，不能按全库范围删除审计。
            fixtures.sql("DELETE FROM audit_events WHERE actor_id = ?").param(reader.toString()).update();
            fixtures.sql("DELETE FROM hutb_kb_versions WHERE document_id = ?").param(document.toString()).update();
            fixtures.sql("DELETE FROM hutb_kb_documents WHERE id = ?").param(document.toString()).update();
            fixtures.sql("DELETE FROM hutb_kb_members WHERE account_id = ?").param(reader.toString()).update();
            fixtures.sql("DELETE FROM account_sessions WHERE id = ?").param(session.toString()).update();
            cleanup(fixtures, department, reader);
        }
    }

    /** 文件与分级集成测试共用的合成身份，只允许在测试包内创建。 */
    static void addAccount(JdbcClient fixtures, UUID department, UUID account, String role) {
        String id = account.toString();
        fixtures.sql("""
                INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                VALUES (?, ?, ?, '授权合成账号', ?, 'fixture-no-login', 'ACTIVE')
                """).params(id, department.toString(), id, id + "@example.invalid").update();
        fixtures.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)").params(id, role).update();
    }

    /** 按本轮随机部门及所有者清理测试依赖关系，绝不清理其他测试或现有用户的记录。 */
    static void cleanup(JdbcClient fixtures, UUID department, UUID owner) {
        // 仅迁移账号可清理测试自产的合成记录，应用账号的审计修改权限仍保持关闭。
        String ownerId = owner.toString();
        // 先解除当前版本指针。后台任务按当前版本查找文件，持锁复核时也要能看出该夹具已结束。
        // 若先删索引再断开当前版本，其他 HTTPS 测试上下文可能在两条语句之间为它补建索引。
        fixtures.sql("UPDATE file_entries SET current_version_id=NULL WHERE owner_id=?").param(ownerId).update();
        fixtures.sql("DELETE e FROM audit_events e JOIN file_entries f ON f.id = e.target_id WHERE f.owner_id = ?")
                .param(ownerId).update();
        // 即使没有向量，正文检索和外发申请也分别引用版本。按同一所有者限定范围，
        // 销毁明细先于申请删除，分享审批先于关联的分享删除。全部保留真实外键检查。
        fixtures.sql("DELETE i FROM destruction_items i JOIN file_entries f ON i.file_id=f.id WHERE f.owner_id=?")
                .param(ownerId).update();
        fixtures.sql("DELETE r FROM destruction_reviews r JOIN file_entries f ON r.file_id=f.id WHERE f.owner_id=?")
                .param(ownerId).update();
        fixtures.sql("DELETE r FROM file_ai_reviews r JOIN file_entries f ON r.file_id=f.id WHERE f.owner_id=?")
                .param(ownerId).update();
        fixtures.sql("DELETE s FROM file_search_state s JOIN file_entries f ON s.file_id=f.id WHERE f.owner_id=?")
                .param(ownerId).update();
        fixtures.sql("""
                DELETE i FROM file_review_invitees i JOIN file_reviews r ON i.review_id=r.id
                    JOIN file_entries f ON r.file_id=f.id WHERE f.owner_id=?
                """).param(ownerId).update();
        fixtures.sql("DELETE r FROM file_reviews r JOIN file_entries f ON r.file_id=f.id WHERE f.owner_id=?")
                .param(ownerId).update();
        fixtures.sql("""
                DELETE s FROM file_share_sessions s JOIN file_shares sh ON sh.id = s.share_id
                    JOIN file_entries f ON f.id = sh.file_id WHERE f.owner_id = ?
                """).param(ownerId).update();
        fixtures.sql("""
                DELETE i FROM file_share_invitations i JOIN file_shares sh ON sh.id = i.share_id
                    JOIN file_entries f ON f.id = sh.file_id WHERE f.owner_id = ?
                """).param(ownerId).update();
        fixtures.sql("DELETE sh FROM file_shares sh JOIN file_entries f ON f.id = sh.file_id WHERE f.owner_id = ?")
                .param(ownerId).update();
        fixtures.sql("DELETE a FROM file_acl a JOIN file_entries f ON f.id = a.file_id WHERE f.owner_id = ?")
                .param(ownerId).update();
        fixtures.sql("DELETE r FROM access_requests r JOIN file_entries f ON f.id = r.file_id WHERE f.owner_id = ?")
                .param(ownerId).update();
        fixtures.sql("DELETE m FROM personal_file_activity m JOIN file_entries f ON m.file_id=f.id WHERE f.owner_id=?").param(ownerId).update();
        fixtures.sql("DELETE a FROM security_alerts a JOIN file_entries f ON a.file_id=f.id WHERE f.owner_id=?").param(ownerId).update();
        fixtures.sql("DELETE c FROM integrity_checks c JOIN file_entries f ON c.file_id=f.id WHERE f.owner_id=?").param(ownerId).update();
        fixtures.sql("DELETE v FROM file_versions v JOIN file_entries f ON f.id = v.file_id WHERE f.owner_id = ?")
                .param(ownerId).update();
        fixtures.sql("DELETE FROM file_entries WHERE owner_id = ?").param(ownerId).update();
        // 同一份文件可能由所有者和其他成员分别取件。监测行按账号而非文件归属，只清理本轮随机部门。
        fixtures.sql("DELETE m FROM download_monitors m JOIN accounts a ON a.id=m.actor_id WHERE a.department_id=?")
                .param(department.toString()).update();
        fixtures.sql("DELETE r FROM account_roles r JOIN accounts a ON a.id = r.account_id WHERE a.department_id = ?")
                .param(department.toString()).update();
        fixtures.sql("DELETE FROM accounts WHERE department_id = ?").param(department.toString()).update();
        fixtures.sql("DELETE FROM departments WHERE id = ?").param(department.toString()).update();
    }

    private static RequestContext call(UUID actor) {
        return new RequestContext(actor, UUID.randomUUID(), "127.0.0.1");
    }

    static void rejected(Runnable action, int status, String code) {
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(action::run).satisfies(exception -> {
            assertThat(exception.status()).isEqualTo(status);
            assertThat(exception.code()).isEqualTo(code);
        });
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimeConfiguration {

        @Bean
        Clock workflowClock() {
            return new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return Clock.fixed(instant(), zone);
                }

                @Override
                public Instant instant() {
                    return TIME.get();
                }
            };
        }
    }

    /** 同一员工分别收到所有者和受托人的邀请，核对每个管理者所能看到的范围、撤销与已领资格的边界。 */
    @Test
    void remainingAccessShowsOnlyMyInvitations(@Autowired FileAccessSummaryService summaries) {
        UUID department = UUID.randomUUID(), owner = UUID.randomUUID(), delegate = UUID.randomUUID();
        UUID recipient = UUID.randomUUID(), session = UUID.randomUUID();
        var fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        try {
            seed(fixtures, department, owner, delegate, recipient, UUID.randomUUID());
            var file = fileService.upload(call(owner), "合成核对单.txt", new byte[] {65}, "INTERNAL", null).id();
            Instant end = START.plusSeconds(3600);
            for (String action : List.of("VIEW", "SHARE", "DOWNLOAD", "MANAGE_ACL")) {
                insertGrant(fixtures, file, owner, delegate, action, START.minusSeconds(1), end);
            }
            var view = insertGrant(fixtures, file, owner, recipient, "VIEW", START.minusSeconds(1), end);
            var download = insertGrant(fixtures, file, owner, recipient, "DOWNLOAD", START.minusSeconds(1), end);
            insertGrant(fixtures, file, owner, recipient, "VIEW", START.minusSeconds(1), START);
            var input = new ShareService.Input(file, "INVITED", List.of(recipient), "DOWNLOAD", end, 1, true, null, fileService.file(call(owner), file).currentVersionId(), UUID.randomUUID());
            var mine = sharing.create(call(owner), input);
            var theirs = sharing.create(call(delegate), input);
            rejected(() -> summaries.read(call(recipient), file, recipient), 403, "FORBIDDEN");
            var initial = summaries.read(call(owner), file, recipient);
            assertThat(initial.scope()).isEqualTo("OWN_INVITATIONS_ONLY");
            assertThat(initial.directGrants()).hasSize(2);
            assertThat(initial.invitations()).singleElement().satisfies(invitation -> {
                assertThat(invitation.shareId()).isEqualTo(mine.share().id());
                assertThat(invitation.canRedeem()).isTrue();
                assertThat(invitation.ticketUntil()).isNull();
            });

            // 只撤销查看，仍保留可独立撤销的下载授权。已领资格最多到登录会话结束。
            approvalService.revoke(call(owner), file, view);
            var sessionEnd = START.plusSeconds(60);
            byte[] marker = new byte[32];
            new SecureRandom().nextBytes(marker);
            fixtures.sql("""
                    INSERT INTO account_sessions (id, account_id, refresh_token_hash, created_at, expires_at)
                    VALUES (?, ?, ?, ?, ?)
                    """).params(session.toString(), recipient.toString(), marker, LocalDateTime.ofInstant(START, ZoneOffset.UTC),
                    LocalDateTime.ofInstant(sessionEnd, ZoneOffset.UTC)).update();
            sharing.redeem(call(recipient), session, mine.linkToken(), null);
            var remaining = summaries.read(call(owner), file, recipient);
            assertThat(remaining.directGrants()).singleElement().satisfies(row -> assertThat(row.id()).isEqualTo(download));
            assertThat(remaining.invitations()).singleElement().satisfies(invitation -> {
                assertThat(invitation.canRedeem()).isFalse();
                assertThat(invitation.ticketUntil()).isEqualTo(sessionEnd);
            });
            TIME.set(sessionEnd);
            assertThat(summaries.read(call(owner), file, recipient).invitations()).isEmpty();
            assertThat(summaries.read(call(delegate), file, recipient).invitations()).singleElement()
                    .satisfies(invitation -> assertThat(invitation.shareId()).isEqualTo(theirs.share().id()));
            sharing.revokeInvitation(call(delegate), theirs.share().id(), recipient);
            assertThat(summaries.read(call(delegate), file, recipient).invitations()).isEmpty();
            assertThat(summaries.read(call(delegate), file, recipient).directGrants()).hasSize(1);
        } finally {
            TIME.set(START);
            fixtures.sql("DELETE FROM account_sessions WHERE id=?").param(session.toString()).update();
            cleanup(fixtures, department, owner);
        }
    }
}
