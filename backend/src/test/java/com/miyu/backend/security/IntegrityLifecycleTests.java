package com.miyu.backend.security;

import com.miyu.backend.config.IntegrityDispatcher;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.service.FileService;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.service.LifecycleService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import jakarta.servlet.Filter;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 在隔离 MySQL 事务内验证校验任务的依据、读回证据和恢复边界。主动调用调度器和执行入口，
 * 复现队列已取走编号、随后回收并立即恢复的顺序，不借助睡眠推测调度先后。
 * MockMvc 经过真实会话与业务控制器，模拟安全连接标志，未覆盖 TLS 握手。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles({"mysql", "https"})
// 本套件有独立的密钥和存储目录。不要让缓存的 Spring 上下文异步处理其他套件的文件。
@SpringBootTest(properties = {"server.ssl.enabled=false", "miyu.https.demo=false", "miyu.search.delay-ms=3600000"})
@Transactional
class IntegrityLifecycleTests {
    private static final String IP = "127.0.0.1";
    private static final byte[] BODY = "仅用于本次复检的合成原稿".getBytes(StandardCharsets.UTF_8);
    @TempDir static Path directory;

    @Autowired WebApplicationContext context;
    @Autowired Environment environment;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    @Autowired LocalSessions sessions;
    @Autowired FileService files;
    @Autowired LifecycleService lifecycle;
    @Autowired IntegrityService integrity;
    @Autowired IntegrityDispatcher dispatcher;
    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID reader = UUID.randomUUID();
    private final UUID auditor = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();
    private final String password = UUID.randomUUID().toString();
    private JdbcClient fixtures;
    private MockMvc http;

    private static String key() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    @DynamicPropertySource
    static void isolateStorage(DynamicPropertyRegistry properties) {
        var signing = key();
        var storage = key();
        properties.add("MIYU_SESSION_SIGNING_KEY", () -> signing);
        properties.add("MIYU_FILE_STORAGE_KEY", () -> storage);
        properties.add("miyu.storage.directory", () -> directory.resolve("objects").toString());
        properties.add("miyu.https.parts", () -> directory.resolve("parts").toString());
    }

    /** 只有合成账号的建立和清除使用隔离库迁移权限。业务数据使用应用账号，随测试事务回滚。 */
    @BeforeTransaction
    void seedAccounts() {
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成复检验收组')").param(department.toString()).update();
        String hash = new BCryptPasswordEncoder(4).encode(password);
        for (UUID id : List.of(owner, reader, manager, auditor)) {
            fixtures.sql("""
                    INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                    VALUES (?, ?, ?, '合成复检账号', ?, ?, 'ACTIVE')
                    """).params(id.toString(), department.toString(), id.toString(), id + "@example.invalid", hash).update();
            String role = id.equals(manager) ? "SUPER_ADMIN" : id.equals(auditor) ? "AUDITOR" : "EMPLOYEE";
            fixtures.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)").params(id.toString(), role).update();
        }
        // 手工构造 MockMvc 不会自动注册容器过滤器。与真实入口共用认证链，缺少该 Bean 时验收失败。
        http = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    @AfterTransaction
    void removeAccounts() {
        fixtures.sql("DELETE r FROM account_roles r JOIN accounts a ON a.id=r.account_id WHERE a.department_id=?")
                .param(department.toString()).update();
        fixtures.sql("DELETE FROM accounts WHERE department_id=?").param(department.toString()).update();
        fixtures.sql("DELETE FROM departments WHERE id=?").param(department.toString()).update();
    }

    /** 当前与历史任务均应在回收时结束。恢复沿用原版本编号，不能凭该编号把旧任务重新变为有效。 */
    @Test
    void trashEndsPendingChecksBeforeRestore() {
        var first = files.upload(call(owner), "回收复检.txt", BODY, "INTERNAL", reader);
        UUID file = first.id();
        var second = lifecycle.upload(call(owner), file, first.versionId(), "回收复检.txt", next(2), null);
        var current = integrity.submit(call(owner), file);
        assertThat(integrity.submit(call(owner), file, second.id()).id()).isEqualTo(current.id());
        var history = integrity.submit(call(owner), file, first.versionId());
        db.sql("UPDATE integrity_checks SET attempts=1, run_after=DATE_ADD(run_after, INTERVAL 1 HOUR) WHERE id=?")
                .param(history.id().toString()).update();
        lifecycle.trash(call(owner), file, null);
        lifecycle.trash(call(owner), file, null);
        for (UUID id : List.of(current.id(), history.id())) {
            assertThat(integrity.check(call(auditor), id).status()).isEqualTo("SUPERSEDED");
        }
        // 模拟旧库已回收的文件仍带有一项待执行任务。恢复入口须补做终止，不能依赖调度器先执行。
        UUID legacy = legacyCheck(file, second.id(), "PENDING");
        var restored = lifecycle.restore(call(owner), file, false, null, null, null);
        assertThat(restored.currentVersionId()).isEqualTo(second.id());
        dispatcher.dispatch();
        for (UUID id : List.of(current.id(), history.id(), legacy)) {
            integrity.process(id);
            var ended = integrity.check(call(owner), id);
            assertThat(ended.status()).isEqualTo("SUPERSEDED");
            assertThat(ended.reasonCode()).isEqualTo("FILE_TRASHED");
            assertThat(ended.attempts()).isEqualTo(id.equals(history.id()) ? 1 : 0);
            assertThat(ended.actualSha256()).isNull();
            assertThat(ended.alertId()).isNull();
            assertThat(db.sql("""
                    SELECT reason_code FROM audit_events WHERE action='FILE_CHECK_COMPLETED' AND outcome='SUCCESS'
                    AND target_id=? AND version_id=? AND check_id=?
                    """).params(file.toString(), ended.versionId().toString(), id.toString())
                    .query(String.class).list()).containsExactly("FILE_TRASHED");
        }
        assertThat(db.sql("SELECT COUNT(*) FROM file_versions WHERE file_id=? AND last_checked_at IS NOT NULL")
                .param(file.toString()).query(Integer.class).single()).isZero();
        var fresh = integrity.submit(call(owner), file);
        assertThat(fresh.id()).isNotIn(current.id(), history.id(), legacy);
        dispatcher.dispatch();
        assertThat(integrity.check(call(owner), fresh.id()).status()).isEqualTo("VERIFIED");
        assertThat(files.view(call(owner), file).lastCheckedAt()).isNotNull();
    }

    /** 复检只能影响所指向的旧版。即使告警已处置且原件已替换，仍须明确复检通过才允许交付和恢复。 */
    @Test
    void historicalRecheckRepairsOnlyBoundVersion() throws Exception {
        var first = files.upload(call(owner), "历史复检.txt", BODY, "INTERNAL", reader);
        UUID file = first.id();
        UUID old = first.versionId();
        var originalTask = integrity.submit(call(owner), file);
        var second = lifecycle.upload(call(owner), file, old, "历史复检.txt", next(2), null);
        var other = files.upload(call(owner), "另一文件.txt", BODY, "INTERNAL", reader);
        String submit = "/api/v1/files/" + file + "/integrity-checks";
        String issuer = login(owner);
        String member = login(reader);
        String observer = login(auditor);
        for (String bad : List.of("", "invalid", "1-2-3-4-5")) {
            send(issuer, post(submit).param("versionId", bad), 400);
        }
        send(issuer, post(submit).param("versionId", old.toString(), second.id().toString()), 400);
        send(issuer, post(submit).param("versionId", other.versionId().toString()), 404);
        send(member, post(submit).param("versionId", old.toString()), 403);
        send(observer, post(submit).param("versionId", old.toString()), 403);
        assertThat(integrity.check(call(owner), originalTask.id()).status()).isEqualTo("PENDING");

        var receipt = send(issuer, post(submit).param("versionId", old.toString()), 202);
        UUID check = UUID.fromString(receipt.path("id").asString());
        assertThat(receipt.path("versionId").asString()).isEqualTo(old.toString());
        assertThat(check).isNotEqualTo(originalTask.id());
        assertThat(integrity.submit(call(owner), file, old).id()).isEqualTo(check);
        var superseded = integrity.check(call(owner), originalTask.id());
        assertThat(superseded.status()).isEqualTo("SUPERSEDED");
        assertThat(superseded.reasonCode()).isEqualTo("VERSION_CHANGED");
        String task = "/api/v1/integrity-checks/" + check;
        send(member, get(task), 404);
        // 改动范围限制在本测试临时目录下刚写入的合成密文。认证失败不能生成明文摘要。
        Path object = directory.resolve("objects").resolve(db.sql("SELECT storage_key FROM file_versions WHERE id=?")
                .param(old.toString()).query(String.class).single());
        byte[] saved = Files.readAllBytes(object);
        byte[] damaged = saved.clone();
        damaged[0] ^= 1;
        Files.write(object, damaged);
        integrity.process(check);
        var failed = send(observer, get(task), 200);
        assertThat(failed.path("status").asString()).isEqualTo("FAILED");
        assertThat(failed.path("actualSha256").isNull()).isTrue();
        assertThat(files.download(call(owner), file)).isEqualTo(next(2));
        var alert = integrity.alert(call(auditor), UUID.fromString(failed.path("alertId").asString()));
        assertThat(alert.versionId()).isEqualTo(old);
        Files.write(object, saved);
        integrity.handle(call(manager), alert.id(), "RESOLVED", "已恢复合成原件", alert.revision());
        // 回收站的原地恢复只变更文件状态，不能借此消除历史版已确证的损坏。
        lifecycle.trash(call(owner), file, null);
        lifecycle.restore(call(owner), file, false, null, null, null);
        assertThatThrownBy(() -> lifecycle.download(call(owner), file, old))
                .isInstanceOf(FileWorkflowException.class).hasMessage("FILE_INTEGRITY_FAILED");
        assertThatThrownBy(() -> lifecycle.restoreVersion(call(owner), file, old, second.id(), null))
                .isInstanceOf(FileWorkflowException.class).hasMessage("FILE_INTEGRITY_FAILED");

        // 用既有数据格式建立限时管理与查看资格，不包含下载。授权管理者可发起校验但仍不能获取原件。
        UUID grant = UUID.randomUUID();
        db.sql("""
                INSERT INTO file_acl (id,file_id,subject_id,granted_by,permissions,created_at,expires_at)
                VALUES (?,?,?,?,JSON_ARRAY('VIEW','MANAGE_ACL'),UTC_TIMESTAMP(6),DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 1 HOUR))
                """).params(grant.toString(), file.toString(), reader.toString(), owner.toString()).update();
        var recheck = integrity.submit(call(reader), file, old);
        assertThat(recheck.requestedBy()).isEqualTo(reader);
        var third = lifecycle.upload(call(owner), file, second.id(), "历史复检.txt", next(3), null);
        integrity.process(recheck.id());
        assertThat(integrity.check(call(owner), recheck.id()).status()).isEqualTo("VERIFIED");
        var current = files.view(call(owner), file);
        assertThat(current.currentVersionId()).isEqualTo(third.id());
        assertThat(current.lastCheckedAt()).isNull();
        assertThat(current.latestCheckId()).isNull();
        assertThat(files.download(call(owner), file)).isEqualTo(next(3));
        assertThat(lifecycle.download(call(owner), file, old).body()).isEqualTo(BODY);
        send(member, get("/api/v1/files/" + file + "/versions/" + old + "/download"), 403);
        String result = "/api/v1/integrity-checks/" + recheck.id();
        send(member, get(result), 200);
        db.sql("UPDATE file_acl SET revoked_at=UTC_TIMESTAMP(6) WHERE id=?").param(grant.toString()).update();
        send(member, get(result), 404);
        send(member, post(submit).param("versionId", old.toString()), 403);
        var restored = lifecycle.restoreVersion(call(owner), file, old, third.id(), "明确恢复为新版");
        assertThat(restored.id()).isNotIn(old, second.id(), third.id());
        assertThat(restored.number()).isEqualTo(4);
        assertThat(restored.restoreFromId()).isEqualTo(old);
        assertThat(files.download(call(owner), file)).isEqualTo(BODY);
    }

    /** 单独计算合成明文摘要作为对照。登记值变化后，先前任务的证据保持执行时原样。 */
    @Test
    void measuresDigestWithoutBackfillingLegacyTasks() throws Exception {
        FileInfo first = files.upload(call(owner), "实测摘要.txt", BODY, "INTERNAL", reader);
        UUID file = first.id();
        UUID version = first.versionId();
        var digest = MessageDigest.getInstance("SHA-256");
        var measured = HexFormat.of().formatHex(digest.digest(BODY));
        var old = integrity.check(call(owner), legacyCheck(file, version, "VERIFIED"));
        assertThat(old.expectedSha256()).isEqualTo(measured);
        assertThat(old.actualSha256()).isNull();
        var check = integrity.submit(call(owner), file);
        assertThat(check.actualSha256()).isNull();
        integrity.process(check.id());
        assertThat(db.sql("SELECT LOWER(HEX(actual_sha256)) FROM integrity_checks WHERE id=?")
                .param(check.id().toString()).query(String.class).single()).isEqualTo(measured);

        // 仅在回滚事务内改变合成样本的登记值。原件仍能通过认证，因此摘要不符时也能留下实际测量结果。
        byte[] different = digest.digest(next(2));
        db.sql("UPDATE file_versions SET sha256=? WHERE id=?").params(different, version.toString()).update();
        var verified = integrity.check(call(owner), check.id());
        assertThat(verified.status()).isEqualTo("VERIFIED");
        assertThat(verified.expectedSha256()).isEqualTo(measured);
        assertThat(verified.actualSha256()).isEqualTo(measured);
        var newCheck = integrity.submit(call(owner), file);
        integrity.process(newCheck.id());
        var mismatch = integrity.check(call(owner), newCheck.id());
        assertThat(mismatch.status()).isEqualTo("FAILED");
        assertThat(mismatch.reasonCode()).isEqualTo("FILE_INTEGRITY_FAILED");
        assertThat(mismatch.expectedSha256()).isEqualTo(HexFormat.of().formatHex(different));
        assertThat(mismatch.actualSha256()).isEqualTo(measured);
    }

    /** 只填升级前已有的列，验证默认任务语义和空摘要读取。实际升级由全库迁移验收另行覆盖。 */
    private UUID legacyCheck(UUID file, UUID version, String state) {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO integrity_checks (id,file_id,version_id,requested_by,status,created_at,run_after,finished_at)
                VALUES (?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),IF(?='PENDING',NULL,UTC_TIMESTAMP(6)))
                """).params(id.toString(), file.toString(), version.toString(), owner.toString(), state, state).update();
        return id;
    }

    private static byte[] next(int number) {
        return ("仅用于复检的合成版本 " + number).getBytes(StandardCharsets.UTF_8);
    }

    private static RequestContext call(UUID account) {
        return new RequestContext(account, UUID.randomUUID(), IP);
    }

    private String login(UUID account) {
        return "Bearer " + sessions.login(null, account + "@example.invalid", password, false, UUID.randomUUID(), IP)
                .body().accessToken();
    }

    private JsonNode send(String authorization, AbstractMockHttpServletRequestBuilder<?> request, int expected) throws Exception {
        var response = http.perform(request.secure(true).header("Authorization", authorization))
                .andExpect(status().is(expected)).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray());
    }
}
