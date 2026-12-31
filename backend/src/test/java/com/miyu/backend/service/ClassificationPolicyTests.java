package com.miyu.backend.service;

import com.miyu.backend.ai.classification.LocalClassificationDemo;
import com.miyu.backend.ai.classification.LocalTextClassification;
import com.miyu.backend.ai.classification.LocalTextClassification.Fixture;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.search.SearchWorker;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.when;

/**
 * 真实 MySQL 上的分级策略测试。直接调用生产服务，用可控业务时钟核对 120 秒边界。
 * 仅当隔离脚本显式提供模型副本时校验真实推理，其他环境验证模型不可用时的同一上传流程。
 * 分级、文件与审计各自走应用事务，测试不改业务状态来伪造建议或关联成功。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles("mysql")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ClassificationPolicyTests {
    private static final Instant START = Instant.parse("2026-12-20T01:00:00Z");
    private static final String MODEL = System.getenv("MIYU_ISOLATED_MODEL_DIRECTORY");
    @TempDir static Path root;
    @MockitoBean Clock clock;
    @Autowired Environment environment;
    @Autowired FileService files;
    @Autowired ClassificationService classification;
    @Autowired ShareService shares;
    @Autowired SearchWorker search;
    @Autowired JdbcClient db;

    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID peer = UUID.randomUUID();
    private JdbcClient fixtures;

    /** 只读取专项脚本提供的一次性副本。禁用时也强制指向空目录，避免误用日常模型。 */
    @DynamicPropertySource
    static void isolatedStorage(DynamicPropertyRegistry properties) {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        properties.add("MIYU_FILE_STORAGE_KEY", () -> Base64.getEncoder().encodeToString(bytes));
        properties.add("miyu.storage.directory", () -> root.resolve("files").toString());
        properties.add("miyu.classification.local-enabled", () -> MODEL != null);
        properties.add("miyu.classification.directory", () -> MODEL == null ? root.resolve("absent").toString() : MODEL);
    }

    @BeforeEach
    void prepare() {
        when(clock.instant()).thenReturn(START);
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments (id,name) VALUES (?, '合成分级复验组')").param(department.toString()).update();
        FileWorkflowTests.addAccount(fixtures, department, owner, "EMPLOYEE");
        FileWorkflowTests.addAccount(fixtures, department, peer, "EMPLOYEE");
    }

    @AfterEach
    void cleanup() {
        // 只有迁移夹具可清理独立测试账号。无文件目标的建议审计不会被按文件清理的通用逻辑命中。
        fixtures.sql("DELETE FROM audit_events WHERE actor_id IN (?,?) AND target_id IS NULL")
                .params(owner.toString(), peer.toString()).update();
        FileWorkflowTests.cleanup(fixtures, department, owner);
    }

    /** 每个业务动作都有新请求号。建议编号只能作为上传的关联参数，不能冒充本次请求号。 */
    private RequestContext call(UUID actor) {
        return new RequestContext(actor, UUID.randomUUID(), "127.0.0.1");
    }

    private void rejected(Runnable action, int status, String code) {
        assertThatExceptionOfType(FileWorkflowException.class).isThrownBy(action::run).satisfies(error -> {
            assertThat(error.status()).isEqualTo(status);
            assertThat(error.code()).isEqualTo(code);
        });
    }

    /** 同时核对数据库实际密级与上传审计，避免只比较服务返回值就断言已经入库。 */
    private void confirmed(FileInfo file, String level, UUID reference, String status) {
        var row = db.sql("""
                SELECT f.security_level, e.confirmed_security_level, e.classification_status, e.classification_request_id
                FROM file_entries f JOIN audit_events e ON e.target_id=f.id
                WHERE f.id=? AND f.owner_id=? AND e.actor_id=f.owner_id
                    AND e.action='FILE_UPLOAD' AND e.outcome='SUCCESS'
                """).params(file.id().toString(), owner.toString()).query().singleRow();
        assertThat(row.get("security_level")).isEqualTo(level);
        assertThat(row.get("confirmed_security_level")).isEqualTo(level);
        assertThat(row.get("classification_status")).isEqualTo(status);
        assertThat(row.get("classification_request_id")).isEqualTo(reference == null ? null : reference.toString());
    }

    /**
     * 四种固定样本分别计时。只输出预先定义的枚举和数值，推理时间包含本机进程启动与审计。
     * 模型建议与自动化代选的最终等级分别记录。无模型时明确记录不可用，绝不借模拟返回值充数。
     */
    @ParameterizedTest
    @EnumSource(Fixture.class)
    void recordsOnlyTheConfirmedLevelAcrossFourSamples(Fixture fixture) {
        var sample = classification.classificationFixture(call(owner), fixture);
        var start = System.nanoTime();
        var answer = classification.suggestFromLocalModel(call(owner), fixture);
        long micros = (System.nanoTime() - start) / 1_000;
        assertThat(answer.source()).isEqualTo("LOCAL_MODEL");
        assertThat(answer.modelVersion()).isEqualTo(LocalTextClassification.MODEL_VERSION);
        assertThat(answer.expiresAt()).isEqualTo(START.plusSeconds(120));
        assertThat(answer.reason()).isNotBlank().doesNotContain(sample.text(), sample.name());
        if (MODEL != null) {
            assertThat(answer.status()).isEqualTo("AVAILABLE");
            assertThat(answer.suggestedSecurityLevel()).isIn("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");
        } else {
            assertThat(answer.status()).isEqualTo("UNAVAILABLE");
            assertThat(answer.suggestedSecurityLevel()).isNull();
        }
        String chosen = switch (fixture) {
            case PUBLIC_NOTICE -> "PUBLIC";
            case INTERNAL_GUIDE -> "INTERNAL";
            case CONFIDENTIAL_RECORD -> "CONFIDENTIAL";
            case RESTRICTED_POLICY -> "RESTRICTED";
        };
        var file = files.upload(call(owner), sample.name(), fixture.read(), chosen, null, answer.requestId());
        confirmed(file, chosen, answer.requestId(), answer.status());
        assertThat(files.download(call(owner), file.id())).isEqualTo(fixture.read());
        // 检查建议、入库两个阶段都没有附带创建权限、审批或邀请。
        for (String table : List.of("file_acl", "access_requests", "file_shares")) {
            assertThat(db.sql("SELECT COUNT(*) FROM " + table + " WHERE file_id=?")
                    .param(file.id().toString()).query(Integer.class).single()).isZero();
        }
        System.out.printf("MIYU_CLASSIFICATION %s %s %s %s %d%n", fixture, answer.status(),
                answer.suggestedSecurityLevel() == null ? "NONE" : answer.suggestedSecurityLevel(), chosen, micros);
    }

    /** 先以错误账号、字节和密级提交，验证拒绝不会提前消耗编号。成功关联后再使用则必须失败。 */
    @Test
    void rejectsOtherAccountOtherBodyAndReplayButKeepsAFailedAttemptRetryable() {
        var sample = Fixture.PUBLIC_NOTICE;
        var reference = classification.suggestFromLocalModel(call(owner), sample).requestId();
        String problem = "CLASSIFICATION_REFERENCE_INVALID";
        rejected(() -> files.upload(call(peer), "跨账号.txt", sample.read(), "INTERNAL", null, reference), 422, problem);
        rejected(() -> files.upload(call(owner), "不同内容.txt", Fixture.INTERNAL_GUIDE.read(), "INTERNAL", null, reference), 422, problem);
        rejected(() -> files.upload(call(owner), "无效等级.txt", sample.read(), "UNKNOWN", null, reference), 400, "INVALID_INPUT");
        assertThat(files.usedBytes(call(peer))).isZero();
        assertThat(files.usedBytes(call(owner))).isZero();
        when(clock.instant()).thenReturn(START.plusSeconds(120).minusNanos(1_000));
        var file = files.upload(call(owner), "手工上调.txt", sample.read(), "CONFIDENTIAL", null, reference);
        confirmed(file, "CONFIDENTIAL", reference, MODEL == null ? "UNAVAILABLE" : "AVAILABLE");
        // 只取本例的合成文件，显式模拟后台任务重复拿到同一文件。无需等待真实调度器，
        // 也不能跳过索引外键的清理。人工上调密级后只生成一份本机索引，不产生外发资格。
        search.local(file.id());
        search.local(file.id());
        assertThat(db.sql("""
                SELECT COUNT(*) FROM file_search_state WHERE file_id=? AND version_id=?
                    AND security_level='CONFIDENTIAL' AND state='READY' AND eligibility='LOCAL_LEVEL'
                    AND embedding='NONE' AND vector_blob IS NULL
                """).params(file.id().toString(), file.versionId().toString()).query(Integer.class).single()).isOne();
        assertThat(db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE target_id=? AND version_id=?
                    AND action='FILE_INDEX_LOCAL' AND outcome='SUCCESS'
                """).params(file.id().toString(), file.versionId().toString()).query(Integer.class).single()).isOne();
        rejected(() -> files.upload(call(owner), "二次关联.txt", sample.read(), "INTERNAL", null, reference), 422, problem);
        assertThat(files.usedBytes(call(owner))).isEqualTo(sample.read().length);
    }

    /** 截止时刻本身已经失效。无效引用移除后，人工确认仍能独立完成上传。 */
    @Test
    void expiresAtTheDeadlineAndAllowsManualUpload() {
        var reference = classification.suggestFromLocalModel(call(owner), Fixture.INTERNAL_GUIDE).requestId();
        when(clock.instant()).thenReturn(START.plusSeconds(120));
        byte[] body = Fixture.INTERNAL_GUIDE.read();
        rejected(() -> files.upload(call(owner), "已到期.txt", body, "INTERNAL", null, reference),
                422, "CLASSIFICATION_REFERENCE_INVALID");
        confirmed(files.upload(call(owner), "手动确认.txt", body, "INTERNAL", null), "INTERNAL", null, "NOT_REQUESTED");
    }

    /** 模拟建议为公开，用户却确认高度机密。两种分享都必须以实际密级为准。 */
    @Test
    void suggestionDoesNotOverrideFinalSharingPolicy() {
        var mock = classification.suggestClassification(call(owner), LocalClassificationDemo.Sample.PUBLIC_NOTICE);
        assertThat(mock.source()).isEqualTo("LOCAL_MOCK");
        assertThat(mock.suggestedSecurityLevel()).isEqualTo("PUBLIC");
        assertThat(mock.expiresAt()).isNull();
        var file = files.upload(call(owner), "合成保管说明.txt", Fixture.RESTRICTED_POLICY.read(), "RESTRICTED", null, mock.requestId());
        confirmed(file, "RESTRICTED", mock.requestId(), "AVAILABLE");
        for (String permission : List.of("PREVIEW", "DOWNLOAD")) {
            var input = new ShareService.Input(file.id(), "INVITED", List.of(peer), permission, START.plusSeconds(90), 1, true, null, file.versionId(), UUID.randomUUID());
            rejected(() -> shares.create(call(owner), input), 422, "POLICY_BLOCKED");
        }
        assertThat(db.sql("SELECT COUNT(*) FROM file_shares WHERE file_id=?").param(file.id().toString())
                .query(Integer.class).single()).isZero();
    }

    /** 两个并发请求使用不同文件名，排除同名冲突。应用应按所有者串行检查，只有一笔能消耗建议。 */
    @Test
    void concurrentUploadsCanConsumeTheReferenceOnlyOnce() throws Exception {
        var ref = classification.suggestClassification(call(owner), LocalClassificationDemo.Sample.INTERNAL_GUIDE).requestId();
        var ready = new CountDownLatch(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = List.of("甲", "乙").stream().map(label -> pool.submit(() -> {
                ready.countDown();
                if (!ready.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("并发测试未就绪");
                try {
                    files.upload(call(owner), "合成并发" + label + ".txt", Fixture.INTERNAL_GUIDE.read(), "INTERNAL", null, ref);
                    return "CREATED";
                } catch (FileWorkflowException error) {
                    assertThat(error.status()).isEqualTo(422);
                    return error.code();
                }
            })).toList();
            assertThat(List.of(tasks.get(0).get(10, TimeUnit.SECONDS), tasks.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("CREATED", "CLASSIFICATION_REFERENCE_INVALID");
        }
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE classification_request_id=?")
                .param(ref.toString()).query(Integer.class).single()).isOne();
    }
}
