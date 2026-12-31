package com.miyu.backend.service;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.repository.ApprovalRepository;
import com.miyu.backend.repository.LifecycleRepository;
import com.miyu.backend.security.LocalSessions;
import com.miyu.backend.storage.PrivateFileStorage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import jakarta.servlet.Filter;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 真实登录、控制器、事务、正文与审计。MockMvc 只提供进程内请求和安全连接标记，不能证明网络送达。
 * 不使用测试外层事务，两个请求各自提交。同步点在真实操作之后停住线程，不替代权限或存储实现。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles({"mysql", "https"})
// 本套件有独立的密钥和存储目录。不要让缓存的 Spring 上下文异步处理其他套件的文件。
@SpringBootTest(properties = {"server.ssl.enabled=false", "miyu.https.demo=false", "miyu.search.delay-ms=3600000", "miyu.integrity.delay-ms=3600000"})
class RevocationRaceTests {
    private static final String IP = "127.0.0.1";
    private static final byte[] BODY = "合成撤权样本".getBytes(StandardCharsets.UTF_8);
    @TempDir static Path directory;
    @Autowired private WebApplicationContext context;
    @Autowired private Environment environment;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcClient db;
    @Autowired private LocalSessions sessions;
    @Autowired private FileService files;
    @Autowired private LifecycleService lifecycle;
    @Autowired private ApprovalService approvals;
    @Autowired private ShareService shares;
    @MockitoSpyBean private ApprovalRepository grants;
    @MockitoSpyBean private LifecycleRepository history;
    @MockitoSpyBean private PrivateFileStorage storage;

    private final UUID department = UUID.randomUUID(), owner = UUID.randomUUID(), reader = UUID.randomUUID();
    private final CountDownLatch locked = new CountDownLatch(1), release = new CountDownLatch(1);
    private JdbcClient fixtures;
    private MockMvc http;
    private String ownerIdentity, readerIdentity;

    @DynamicPropertySource
    static void isolateStorage(DynamicPropertyRegistry properties) {
        var random = new SecureRandom();
        for (var property : List.of("MIYU_SESSION_SIGNING_KEY", "MIYU_FILE_STORAGE_KEY")) {
            byte[] key = new byte[32];
            random.nextBytes(key);
            properties.add(property, () -> Base64.getEncoder().encodeToString(key));
        }
        properties.add("miyu.storage.directory", () -> directory.resolve("objects").toString());
        properties.add("miyu.https.parts", () -> directory.resolve("parts").toString());
    }

    /** 仅合成账号的准备、清理使用一次性迁移账号；控制器与证据查询使用项目应用账号。 */
    @BeforeEach
    void prepare() {
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments (id,name) VALUES (?, '合成撤权组')").param(department.toString()).update();
        var password = UUID.randomUUID().toString();
        String hash = new BCryptPasswordEncoder(4).encode(password);
        for (UUID id : List.of(owner, reader)) {
            FileWorkflowTests.addAccount(fixtures, department, id, "EMPLOYEE");
            fixtures.sql("UPDATE accounts SET password_hash=? WHERE id=?").params(hash, id.toString()).update();
        }
        // 手工构造 MockMvc 不会自动注册容器过滤器。与真实入口共用认证链，缺少该 Bean 时验收失败。
        http = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
        ownerIdentity = login(owner, password);
        readerIdentity = login(reader, password);
    }

    private String login(UUID account, String password) {
        var issued = sessions.login(null, account + "@example.invalid", password, false, UUID.randomUUID(), IP);
        return "Bearer " + issued.body().accessToken();
    }

    @AfterEach
    void cleanup() {
        fixtures.sql("DELETE FROM account_sessions WHERE account_id IN (?,?)")
                .params(owner.toString(), reader.toString()).update();
        fixtures.sql("DELETE FROM audit_events WHERE actor_id IN (?,?)")
                .params(owner.toString(), reader.toString()).update();
        FileWorkflowTests.cleanup(fixtures, department, owner);
    }

    private record Subject(FileInfo file, UUID grant) {}

    private Subject upload(String name, byte[] body) {
        var file = files.upload(call(owner), name, body, "INTERNAL", reader);
        var grant = approvals.grant(call(owner), file.id(), reader, true, null, null);
        return new Subject(file, grant.id());
    }

    /** 先改授权行但保留未提交状态；已有下载请求必须等待并看到提交后的撤销。 */
    @Test
    void revokeFirstDeniesWaitingDownload() throws Exception {
        var subject = upload("撤权先行.txt", BODY);
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            holdLock();
            return result;
        }).when(grants).revoke(eq(subject.grant()), any(LocalDateTime.class));
        var result = race("REVOKE_FIRST", subject, () -> revoke(subject), () -> read(subject, false), null);
        verifyRevoke(subject, result.first());
        denied(subject, result.waiting(), "FILE_DOWNLOAD");
    }

    /** 授权与取件先行。撤销获得锁后，旧请求已经在自己的事务中提交成功审计。 */
    @Test
    void downloadFirstRetainsItsAuditedGrant() throws Exception {
        var subject = upload("下载先行.txt", BODY);
        var response = readFirst(subject, null);
        assertThat(response.getContentAsByteArray()).containsExactly(BODY);
    }

    /** 真实 PDF 预览。停在解密后、渲染前，另一文件在同一所有者与同一读者条件下可单独撤权。 */
    @Test
    void slowPreviewDoesNotBlockAnotherFile() throws Exception {
        var output = new ByteArrayOutputStream();
        try (var document = new PDDocument()) {
            document.addPage(new PDPage());
            document.save(output);
        }
        var subject = upload("慢预览.pdf", output.toByteArray());
        var other = upload("对照.txt", BODY);
        var response = readFirst(subject, other);
        assertThat(response.getContentType()).startsWith("image/png");
        assertThat(response.getHeader("X-Preview-Page")).isEqualTo("1");
        assertThat(ImageIO.read(new ByteArrayInputStream(response.getContentAsByteArray()))).isNotNull();
    }

    private MockHttpServletResponse readFirst(Subject subject, Subject other) throws Exception {
        boolean preview = other != null;
        String action = preview ? "FILE_PREVIEW" : "FILE_DOWNLOAD";
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            holdLock();
            return result;
        }).when(storage).read(any(PrivateFileStorage.Stored.class));
        // 在撤权事务内直接查前一请求产生的成功审计，避免依据两个线程返回的墙钟顺序猜测提交顺序。
        doAnswer(invocation -> {
            assertThat(db.sql("""
                    SELECT COUNT(*) FROM audit_events WHERE target_id=? AND acl_id=? AND action=? AND outcome='SUCCESS'
                    """).params(subject.file().id().toString(), subject.grant().toString(), action)
                    .query(Integer.class).single()).isOne();
            return invocation.callRealMethod();
        }).when(grants).revoke(eq(subject.grant()), any(LocalDateTime.class));
        var result = race(preview ? "SLOW_PREVIEW" : "READ_FIRST", subject,
                () -> read(subject, preview), () -> revoke(subject), other);
        var response = result.first();
        assertThat(response.getStatus()).isEqualTo(200);
        String grant = subject.grant().toString();
        audit(response, subject, action, "SUCCESS", reader)
                .containsEntry("acl_id", grant).containsEntry("view_acl_id", grant).containsEntry("share_id", null)
                .containsEntry("version_id", subject.file().versionId().toString()).containsEntry("reason_code", "ACL_ACTIVE")
                .containsEntry("preview_page", preview ? "1" : null);
        verifyRevoke(subject, result.waiting());
        denied(subject, read(subject, preview), action);
        return response;
    }

    private record Received(UUID id, String link, String ticket) {
        @Override public String toString() { return "合成邀请"; }
    }

    /** 同一登录会话耗尽唯一一次领取机会。原始参数只在内存传给受邀取件接口。 */
    private Received claim(FileInfo file) {
        var invitation = shares.create(call(owner), new ShareService.Input(file.id(), "INVITED", List.of(reader),
                "DOWNLOAD", Instant.now().plusSeconds(3600), 1, true, null, file.versionId(), UUID.randomUUID()));
        var session = sessions.identity(readerIdentity, false).session();
        var ticket = shares.redeem(call(reader), session, invitation.linkToken(), null).accessTicket();
        assertThat(shares.detail(call(owner), invitation.share().id()).status()).isEqualTo("EXHAUSTED");
        return new Received(invitation.share().id(), invitation.linkToken(), ticket);
    }

    /** 独立资格对照。直接 ACL 撤销后，最后一次已领取的分享凭证仍可用，单独撤回邀请再拒绝。 */
    @Test
    void independentInvitationSurvivesDirectRevoke() throws Exception {
        var subject = upload("独立邀请.txt", BODY);
        var file = subject.file();
        var invitation = claim(file);
        verifyRevoke(subject, revoke(subject));
        denied(subject, read(subject, false), "FILE_DOWNLOAD");
        var shared = sharedRead(invitation);
        assertThat(shared.getStatus()).isEqualTo(200);
        assertThat(shared.getContentAsByteArray()).containsExactly(BODY);
        var shareId = invitation.id();
        audit(shared, subject, "SHARE_DOWNLOAD", "SUCCESS", reader)
                .containsEntry("acl_id", null).containsEntry("view_acl_id", null)
                .containsEntry("share_id", shareId.toString()).containsEntry("version_id", file.versionId().toString());
        shares.revokeInvitation(call(owner), shareId, reader);
        var rejected = sharedRead(invitation);
        assertThat(rejected.getStatus()).isEqualTo(403);
        assertThat(json.readTree(rejected.getContentAsByteArray()).path("code").asString()).isEqualTo("SHARE_INVITATION_REVOKED");
        audit(rejected, subject, "SHARE_DOWNLOAD", "DENIED", reader)
                .containsEntry("share_id", shareId.toString()).containsEntry("reason_code", "SHARE_INVITATION_REVOKED");
    }

    /** 真实凭证对照。在终止和审计写入后主动抛错，确保连同版本指针一并回滚，再重试正常换版。 */
    @Test
    void exhaustedTicketOnlyEndsWithCommittedReplacement() throws Exception {
        var subject = upload("回滚取件.txt", BODY);
        var file = subject.file();
        var invitation = claim(file);
        byte[] next = "换版后合成样本".getBytes(StandardCharsets.UTF_8);
        var aborted = call(owner);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            assertThat(tickets(invitation)).isZero();
            assertThat(terminationEvents(invitation, aborted)).isOne();
            throw new IllegalStateException("合成事务失败");
        }).when(history).record(eq(aborted), eq("FILE_VERSION_UPLOADED"), eq(file.id()), any(UUID.class),
                eq(file.versionId()), any(LocalDateTime.class));
        assertThatThrownBy(() -> lifecycle.upload(aborted, file.id(), file.versionId(), file.name(), next, ""))
                .isInstanceOf(IllegalStateException.class).hasMessage("合成事务失败");
        assertThat(terminationEvents(invitation, aborted)).isZero();
        assertThat(tickets(invitation)).isOne();
        var original = sharedRead(invitation);
        assertThat(original.getStatus()).isEqualTo(200);
        assertThat(original.getContentAsByteArray()).containsExactly(BODY);
        audit(original, subject, "SHARE_DOWNLOAD", "SUCCESS", reader)
                .containsEntry("version_id", file.versionId().toString()).containsEntry("share_id", invitation.id().toString());

        var committed = call(owner);
        lifecycle.upload(committed, file.id(), file.versionId(), file.name(), next, "");
        assertThat(tickets(invitation)).isZero();
        assertThat(terminationEvents(invitation, committed)).isOne();
        var expired = sharedRead(invitation);
        assertThat(expired.getStatus()).isEqualTo(410);
        audit(expired, subject, "SHARE_DOWNLOAD", "DENIED", reader)
                .containsEntry("reason_code", "VERSION_CHANGED").containsEntry("share_id", invitation.id().toString());
        assertThat(read(subject, false).getContentAsByteArray()).containsExactly(next);
    }

    private int tickets(Received invitation) {
        return db.sql("SELECT COUNT(*) FROM file_share_sessions WHERE share_id=?")
                .param(invitation.id().toString()).query(Integer.class).single();
    }

    private int terminationEvents(Received invitation, RequestContext call) {
        return db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE request_id=? AND share_id=? AND action='SHARE_REVOKED'
                  AND reason_code='VERSION_CHANGED' AND outcome='SUCCESS'
                """).params(call.requestId().toString(), invitation.id().toString()).query(Integer.class).single();
    }

    private void holdLock() throws InterruptedException {
        locked.countDown();
        assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
    }

    private record Race(MockHttpServletResponse first, MockHttpServletResponse waiting) {}

    /** 先等持锁同步点，再等 InnoDB 实际出现等待。超时表示实验未成立，不允许用线程睡眠猜测谁先获锁。 */
    private Race race(String scenario, Subject subject, Callable<MockHttpServletResponse> first,
                      Callable<MockHttpServletResponse> waiter, Subject other) throws Exception {
        try (var workers = Executors.newFixedThreadPool(3)) {
            assertThat(status("Innodb_row_lock_current_waits")).isZero();
            long before = status("Innodb_row_lock_time");
            var holder = workers.submit(first);
            Future<MockHttpServletResponse> queued;
            long different = 0;
            try {
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                queued = workers.submit(waiter);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (status("Innodb_row_lock_current_waits") == 0) {
                    assertThat(queued.isDone()).isFalse();
                    assertThat(System.nanoTime()).isLessThan(until);
                    Thread.sleep(5);
                }
                // 第三条连接检查可见性。撤销即使已经更新记录，也不能在提交前对其他事务可见。
                assertThat(db.sql("SELECT revoked_at IS NULL FROM file_acl WHERE id=?").param(subject.grant().toString())
                        .query(Boolean.class).single()).isTrue();
                if (other != null) {
                    long start = System.nanoTime();
                    var response = workers.submit(() -> revoke(other)).get(5, TimeUnit.SECONDS);
                    different = System.nanoTime() - start;
                    verifyRevoke(other, response);
                    // 在已观察到锁等待后额外延迟，仅用于模拟慢处理，不据此确定事务先后。
                    Thread.sleep(100);
                }
                assertThat(queued.isDone()).isFalse();
            } finally {
                release.countDown();
            }
            var result = new Race(holder.get(10, TimeUnit.SECONDS), queued.get(10, TimeUnit.SECONDS));
            long waited = status("Innodb_row_lock_time") - before;
            System.out.printf("MIYU_RACE %s %d %d%n", scenario, waited, different);
            return result;
        }
    }

    private long status(String name) {
        return db.sql("SHOW GLOBAL STATUS LIKE '" + name + "'").query((row, i) -> row.getLong(2)).single();
    }

    private MockHttpServletResponse read(Subject subject, boolean preview) throws Exception {
        var request = get("/api/v1/files/{id}/" + (preview ? "preview" : "download"), subject.file().id());
        return http.perform(request.secure(true).header("Authorization", readerIdentity)).andReturn().getResponse();
    }

    private MockHttpServletResponse sharedRead(Received invitation) throws Exception {
        return http.perform(get("/api/v1/public/shares/{token}/download", invitation.link()).secure(true)
                .header("Authorization", readerIdentity).header("X-Share-Ticket", invitation.ticket())).andReturn().getResponse();
    }

    private MockHttpServletResponse revoke(Subject subject) throws Exception {
        return http.perform(delete("/api/v1/files/{id}/acl/{grant}", subject.file().id(), subject.grant())
                .secure(true).header("Authorization", ownerIdentity)).andReturn().getResponse();
    }

    private void verifyRevoke(Subject subject, MockHttpServletResponse response) {
        assertThat(response.getStatus()).isEqualTo(204);
        audit(response, subject, "ACL_REVOKED", "SUCCESS", owner)
                .containsEntry("acl_id", subject.grant().toString()).containsEntry("subject_id", reader.toString());
    }

    private void denied(Subject subject, MockHttpServletResponse response, String action) {
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(json.readTree(response.getContentAsByteArray()).path("code").asString()).isEqualTo("ACL_REVOKED");
        audit(response, subject, action, "DENIED", reader)
                .containsEntry("reason_code", "ACL_REVOKED").containsEntry("acl_id", subject.grant().toString())
                .containsEntry("version_id", subject.file().versionId().toString()).containsEntry("share_id", null);
    }

    /** 每个请求号严格对应一条事件，撤权后仍可区分原直接授权和独立分享的交付。 */
    private org.assertj.core.api.MapAssert<String, Object> audit(MockHttpServletResponse response, Subject subject,
                                                                 String action, String outcome, UUID actor) {
        String trace = response.getHeader("X-Request-Id");
        assertThat(trace).isNotBlank();
        Map<String, Object> event = db.sql("""
                SELECT actor_id,subject_id,target_id,action,outcome,reason_code,acl_id,view_acl_id,share_id,version_id,
                    CAST(preview_page AS CHAR) AS preview_page
                FROM audit_events WHERE request_id=?
                """).param(trace).query().singleRow();
        return assertThat(event).containsEntry("actor_id", actor.toString())
                .containsEntry("target_id", subject.file().id().toString())
                .containsEntry("action", action).containsEntry("outcome", outcome);
    }

    private static RequestContext call(UUID actor) {
        return new RequestContext(actor, UUID.randomUUID(), IP);
    }
}
