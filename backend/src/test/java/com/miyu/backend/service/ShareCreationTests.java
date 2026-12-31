package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FileInfo;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static com.miyu.backend.service.FileWorkflowTests.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * 在隔离 MySQL 与临时加密目录内验证创建事务、同操作并发及按状态分页。
 * 测试线程不持有外层事务，两个创建线程各走真实的服务事务。回执只保留内部编号用于比较。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ShareCreationTests {
    private static final Instant NOW = Instant.parse("2026-12-22T01:00:00Z");
    @TempDir static Path directory;
    @Autowired FileService files;
    @Autowired ShareService shares;
    @Autowired LifecycleService versions;
    @Autowired Environment environment;
    @MockitoBean Clock clock;
    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID creator = UUID.randomUUID();
    private final UUID recipient = UUID.randomUUID();
    private JdbcClient fixtures;
    private FileInfo file;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        properties.add("MIYU_FILE_STORAGE_KEY", () -> Base64.getEncoder().encodeToString(key));
        properties.add("miyu.storage.directory", () -> directory.resolve("objects").toString());
    }

    @BeforeEach
    void prepare() {
        when(clock.instant()).thenReturn(NOW);
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        seed(fixtures, department, owner, creator, recipient, UUID.randomUUID());
        file = files.upload(call(owner), "合成分享.txt", new byte[] { 'a' }, "INTERNAL", null);
    }

    @AfterEach
    void remove() {
        cleanup(fixtures, department, owner);
    }

    private RequestContext call(UUID actor) {
        return new RequestContext(actor, UUID.randomUUID(), "127.0.0.1");
    }

    private ShareService.Input request(UUID fileId, UUID version, UUID operation) {
        return new ShareService.Input(fileId, "INVITED", List.of(recipient), "PREVIEW",
                NOW.plusSeconds(3600), null, true, null, version, operation);
    }

    /** 缺字段不能静默取最新版。先查授权，再返回版本冲突，拒绝事件不能冒充成功交付。 */
    @Test
    void shareChecksAuthorityAndVersionBeforeWriting() {
        var operation = UUID.randomUUID();
        rejected(() -> shares.create(call(owner), request(file.id(), null, operation)), 400, "INVALID_INPUT");
        rejected(() -> shares.create(call(owner), request(file.id(), file.versionId(), null)), 400, "INVALID_INPUT");
        var stale = request(file.id(), file.versionId(), operation);
        var current = versions.upload(call(owner), file.id(), file.versionId(), "合成分享.txt", new byte[] { 'b' }, null);
        rejected(() -> shares.create(call(creator), stale), 403, "FORBIDDEN");
        rejected(() -> shares.create(call(owner), stale), 409, "VERSION_CHANGED");
        assertThat(fixtures.sql("SELECT COUNT(*) FROM file_shares WHERE file_id=?")
                .param(file.id().toString()).query(Integer.class).single()).isZero();
        assertThat(fixtures.sql("SELECT COUNT(*) FROM file_share_invitations WHERE invitee_id=?")
                .param(recipient.toString()).query(Integer.class).single()).isZero();
        assertThat(fixtures.sql("""
                SELECT reason_code FROM audit_events WHERE target_id=? AND action='SHARE_CREATED' AND outcome='DENIED'
                """).param(file.id().toString()).query(String.class).list()).containsExactlyInAnyOrder("NO_GRANT", "VERSION_CHANGED");
        assertThat(successes()).isZero();

        var accepted = shares.create(call(owner), request(file.id(), current.id(), UUID.randomUUID()));
        assertThat(fixtures.sql("SELECT confirmed_version_id FROM file_shares WHERE id=?")
                .param(accepted.share().id().toString()).query(String.class).single()).isEqualTo(current.id().toString());
        versions.upload(call(owner), file.id(), current.id(), "合成分享.txt", new byte[] { 'c' }, null);
        rejected(() -> shares.inspect(call(recipient), accepted.linkToken()), 410, "SHARE_UNAVAILABLE");
        assertThat(shares.detail(call(owner), accepted.share().id()).revocationReason()).isEqualTo("VERSION_CHANGED");
    }

    private int successes() {
        return fixtures.sql("SELECT COUNT(*) FROM audit_events WHERE actor_id=? AND action='SHARE_CREATED' AND outcome='SUCCESS'")
                .param(owner.toString()).query(Integer.class).single();
    }

    private record Result(UUID id, boolean created) {}

    /** 避免把创建回执或凭证带进断言输出。冲突只允许暴露本人的内部分享号。 */
    private Result submit(ShareService.Input input) {
        try {
            return new Result(shares.create(call(owner), input).share().id(), true);
        } catch (FileWorkflowException conflict) {
            assertThat(conflict.status()).isEqualTo(409);
            assertThat(conflict.code()).isEqualTo("SHARE_ALREADY_CREATED");
            assertThat(conflict.details().keySet()).containsExactly("shareId");
            return new Result((UUID) conflict.details().get("shareId"), false);
        }
    }

    /** 同文件受文件锁保护，跨文件由唯一索引兜底。重试、撤销和核对都不能新建第二份。 */
    @Test
    void sameOperationCreatesOnlyOneInvitationAndNeverReplaysLink() throws Exception {
        var other = files.upload(call(owner), "另一合成分享.txt", new byte[] { 'b' }, "INTERNAL", null);
        for (var action : List.of("VIEW", "SHARE")) {
            insertGrant(fixtures, file.id(), owner, creator, action, NOW.minusSeconds(60), NOW.plusSeconds(3600));
        }
        for (var second : List.of(file, other)) {
            var operation = UUID.randomUUID();
            var left = request(file.id(), file.versionId(), operation);
            var right = request(second.id(), second.versionId(), operation);
            var start = new CyclicBarrier(2);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var first = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return submit(left); });
                var next = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return submit(right); });
                var one = first.get(15, TimeUnit.SECONDS);
                var two = next.get(15, TimeUnit.SECONDS);
                assertThat(one.id()).isEqualTo(two.id());
                assertThat(one.created()).isNotEqualTo(two.created());
                assertThat(fixtures.sql("SELECT COUNT(*) FROM file_share_invitations WHERE share_id=?")
                        .param(one.id().toString()).query(Integer.class).single()).isOne();
                assertThat(shares.list(call(creator), null, 1, 20, operation).total()).isZero();
                assertThat(shares.list(call(owner), "ACTIVE", 1, 20, operation).items())
                        .extracting(ShareService.View::id).containsExactly(one.id());
                shares.revoke(call(owner), one.id());
                assertThat(submit(left)).isEqualTo(new Result(one.id(), false));
                assertThat(shares.list(call(owner), "REVOKED", 1, 1, operation).total()).isOne();
                assertThat(shares.list(call(owner), null, 2, 1, operation).items()).isEmpty();
                // 相同操作号在另一位有权发起分享的主体下是独立操作，不能返回上一个人的编号。
                var independent = shares.create(call(creator), left).share().id();
                assertThat(independent).isNotEqualTo(one.id());
                assertThat(shares.list(call(creator), null, 1, 20, operation).items())
                        .extracting(ShareService.View::id).containsExactly(independent);
            }
        }
        assertThat(successes()).isEqualTo(2);
        assertThat(shares.list(call(owner), null, 1, 20).total()).isEqualTo(2);
    }

    /**
     * 用旧格式的合成记录覆盖所有状态及其优先级。委托身份的 505 条分享同一时刻创建，
     * 迫使游标在时间相同的记录内翻批。先前的授权空档不能被现有授权补齐。
     */
    @Test
    void filteredPagesMatchListingsAcrossOwnershipChanges() {
        var now = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
        for (var action : List.of("VIEW", "SHARE")) {
            insertGrant(fixtures, file.id(), owner, creator, action, NOW.minusSeconds(60), NOW.plusSeconds(3600));
        }
        for (var actor : List.of(owner, creator)) {
            assertThat(fixtures.sql("""
                    INSERT INTO file_shares(id,file_id,creator_id,link_hash,permission,watermark,created_at,expires_at,
                        max_access_count,used_access_count,revoked_at,revocation_reason)
                    WITH RECURSIVE seq(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM seq WHERE n < 504)
                    SELECT UUID(), ?, ?, RANDOM_BYTES(32), 'PREVIEW', TRUE, ?,
                        IF(MOD(n,5) IN (0,1), ?, ?), 1, MOD(n,5)=2, IF(MOD(n,5)=0,?,NULL),
                        IF(MOD(n,5)=0,'MANUAL',NULL) FROM seq
                    """).params(file.id().toString(), actor.toString(), now.minusSeconds(30),
                    now, now.plusHours(1), now).update()).isEqualTo(505);
        }
        // 同为未过期的委托邀请，只有这条的开始时间早于授权起点。
        fixtures.sql("""
                INSERT INTO file_shares(id,file_id,creator_id,link_hash,permission,watermark,created_at,expires_at)
                VALUES (UUID(), ?, ?, RANDOM_BYTES(32), 'PREVIEW', TRUE, ?, ?)
                """).params(file.id().toString(), creator.toString(), now.minusSeconds(90), now.plusHours(1)).update();
        for (var actor : List.of(owner, creator)) {
            var all = new ArrayList<ShareService.View>();
            for (int page = 1; page <= 6; page++) all.addAll(shares.list(call(actor), null, page, 100).items());
            for (var status : List.of("ACTIVE", "EXPIRED", "EXHAUSTED", "REVOKED", "UNAVAILABLE")) {
                var expected = all.stream().filter(v -> v.status().equals(status)).toList();
                var actual = new ArrayList<ShareService.View>();
                for (int page = 1; page <= (expected.size() + 99) / 100 + 1; page++) {
                    var result = shares.list(call(actor), status, page, 100);
                    assertThat(result.total()).isEqualTo(expected.size());
                    actual.addAll(result.items());
                }
                assertThat(actual).containsExactlyElementsOf(expected);
            }
            assertThat(shares.list(call(actor), "REVOKED", 1, 20).total()).isEqualTo(actor.equals(owner) ? 101 : 102);
        }
        // 隔离夹具模拟分级收紧。不可用优先于领完，但低于撤销、到期及授权中断。
        fixtures.sql("UPDATE file_entries SET security_level='RESTRICTED' WHERE id=?").param(file.id().toString()).update();
        for (var actor : List.of(owner, creator)) {
            assertThat(shares.list(call(actor), "UNAVAILABLE", 1, 20).total()).isEqualTo(303);
            assertThat(shares.list(call(actor), "EXHAUSTED", 1, 20).total()).isZero();
        }
    }
}
