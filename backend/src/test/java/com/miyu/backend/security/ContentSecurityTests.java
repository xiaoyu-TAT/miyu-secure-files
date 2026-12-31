package com.miyu.backend.security;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.Decision;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.service.AccessRequestService;
import com.miyu.backend.service.ApprovalService;
import com.miyu.backend.service.FileService;
import com.miyu.backend.service.ShareService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import com.miyu.backend.storage.PdfPreview;
import org.mockito.Mockito;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import jakarta.servlet.Filter;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 五个文件正文入口的权限与审计验收。先由业务服务准备合成文件、授权和分享，
 * 再通过 MockMvc 走实际 Spring Security 过滤链、会话、控制器与 MySQL，逐请求比对响应和审计。
 * 测试只模拟安全连接标志和业务时间，TLS 协商另由本机 HTTPS 验收。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_TEST_MYSQL", matches = "true")
@ActiveProfiles({"mysql", "https"})
// 本套件有独立的密钥和存储目录。不要让缓存的 Spring 上下文异步处理其他套件的文件。
@SpringBootTest(properties = {"server.ssl.enabled=false", "miyu.https.demo=false", "miyu.search.delay-ms=3600000"})
@Transactional
class ContentSecurityTests {
    private static final String IP = "127.0.0.1";
    private static final Instant START = Instant.parse("2026-12-12T00:00:00Z");
    private static final Instant EXPIRY = START.plusSeconds(120);
    private static final String MARKER = "synthetic-content-" + UUID.randomUUID();
    private static final byte[] BODY = MARKER.getBytes(StandardCharsets.UTF_8);
    private static final byte[] FILE_KEY = randomKey();
    @TempDir static Path directory;

    @Autowired WebApplicationContext context;
    @Autowired Environment environment;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    @Autowired LocalSessions sessions;
    @Autowired FileService files;
    @Autowired com.miyu.backend.service.LifecycleService lifecycle;
    @Autowired private AccessRequestService accessRequests;
    @Autowired private ApprovalService approvalService;
    @Autowired ShareService shares;
    @Autowired com.miyu.backend.service.IntegrityService integrity;
    @Autowired com.miyu.backend.config.IntegrityDispatcher dispatcher;
    @Autowired com.miyu.backend.repository.CampusKnowledgeRepository campus;
    @MockitoBean Clock clock;

    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID reader = UUID.randomUUID();
    private final UUID approver = UUID.randomUUID();
    private final UUID auditor = UUID.randomUUID();
    private final String password = UUID.randomUUID().toString();
    private JdbcClient fixtures;
    private MockMvc http;
    private FileInfo file;
    private final Set<String> traces = new HashSet<>();
    private final Set<Route> allowed = EnumSet.noneOf(Route.class);
    private final Set<Route> denied = EnumSet.noneOf(Route.class);
    private int audited;
    private int successes;

    /** 枚举名同时是审计动作。分母只包含本轮预先列明的五个正文入口。 */
    private enum Route {
        FILE_PREVIEW("/files/{id}/preview", "text/plain"),
        FILE_DOWNLOAD("/files/{id}/download", "application/octet-stream"),
        FILE_VERSION_DOWNLOAD("/files/{id}/versions/{version}/download", "application/octet-stream"),
        SHARE_PREVIEW("/public/shares/{id}/preview", "image/png"),
        SHARE_DOWNLOAD("/public/shares/{id}/download", "application/octet-stream");

        final String path;
        final String mediaType;

        Route(String path, String mediaType) {
            this.path = path;
            this.mediaType = mediaType;
        }
    }

    private static byte[] randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    @DynamicPropertySource
    static void isolateStorage(DynamicPropertyRegistry properties) {
        String signingKey = Base64.getEncoder().encodeToString(randomKey());
        properties.add("MIYU_SESSION_SIGNING_KEY", () -> signingKey);
        properties.add("MIYU_FILE_STORAGE_KEY", () -> Base64.getEncoder().encodeToString(FILE_KEY));
        properties.add("miyu.storage.directory", () -> directory.resolve("objects").toString());
        properties.add("miyu.https.parts", () -> directory.resolve("parts").toString());
    }

    /** 只有建立与移除合成账号需要迁移账号。业务数据、会话及审计使用应用账号，在测试事务结束时回滚。 */
    @BeforeTransaction
    void seedAccounts() {
        fixtures = JdbcClient.create(new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password")));
        fixtures.sql("INSERT INTO departments (id, name) VALUES (?, '合成正文验收组')").param(department.toString()).update();
        String hash = new BCryptPasswordEncoder(4).encode(password);
        for (UUID id : List.of(owner, reader, approver, auditor)) {
            fixtures.sql("""
                    INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                    VALUES (?, ?, ?, '合成验收账号', ?, ?, 'ACTIVE')
                    """).params(id.toString(), department.toString(), id.toString(), id + "@example.invalid", hash).update();
            String role = id.equals(approver) ? "ADMIN" : id.equals(auditor) ? "AUDITOR" : "EMPLOYEE";
            fixtures.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)").params(id.toString(), role).update();
        }
        // 手工构造 MockMvc 不会自动注册容器过滤器。与真实入口共用认证链，缺少该 Bean 时验收失败。
        http = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    /** 清除本轮单独建立的合成账号，防止后续用例继承身份状态。 */
    @AfterTransaction
    void removeAccounts() {
        fixtures.sql("DELETE r FROM account_roles r JOIN accounts a ON a.id=r.account_id WHERE a.department_id=?")
                .param(department.toString()).update();
        fixtures.sql("DELETE FROM accounts WHERE department_id=?").param(department.toString()).update();
        fixtures.sql("DELETE FROM departments WHERE id=?").param(department.toString()).update();
    }

    /**
     * 使用同一枚仍在签名有效期内的访问令牌，分别模拟停用、锁定和服务端会话到期。
     * 变更仅发生在当前测试事务的合成记录中。重新访问本人文件也必须被身份层拦截。
     */
    @ParameterizedTest
    @ValueSource(strings = {"DISABLED", "LOCKED", "EXPIRED"})
    void staleIdentityCannotReadEvenOwnedContent(String state) throws Exception {
        when(clock.instant()).thenReturn(Instant.now());
        var actor = login(owner);
        var saved = files.upload(call(owner), "身份复查.txt", BODY, "INTERNAL", null);
        var path = "/api/v1/files/" + saved.id() + "/download";
        var before = http.perform(get(path).secure(true).header("Authorization", actor.authorization()))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(before.getContentAsByteArray()).isEqualTo(BODY);
        if ("EXPIRED".equals(state)) {
            // 只调整一次性账号的数据库会话，避免依赖本机时钟或真实等待八小时。
            assertThat(db.sql("""
                    UPDATE account_sessions SET created_at=UTC_TIMESTAMP(6) - INTERVAL 9 HOUR,
                    expires_at=UTC_TIMESTAMP(6) - INTERVAL 1 HOUR WHERE account_id=?
                    """).param(owner.toString()).update()).isOne();
        } else {
            assertThat(db.sql("UPDATE accounts SET status=? WHERE id=?")
                    .params(state, owner.toString()).update()).isOne();
        }
        var denied = http.perform(get(path).secure(true).header("Authorization", actor.authorization()))
                .andExpect(status().isUnauthorized()).andReturn().getResponse();
        assertThat(denied.getContentAsString()).doesNotContain(MARKER);
        assertThat(denied.getHeader("Content-Disposition")).isNull();
        send(actor, get("/api/v1/me"), 401);
    }

    /** 四个级别均独立检查密文、元数据和解密结果。公开只表示密级，不扩大直接下载范围。 */
    @ParameterizedTest
    @ValueSource(strings = {"PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED"})
    void allLevelsUsePrivateAuthenticatedStorage(String level) throws Exception {
        when(clock.instant()).thenReturn(Instant.now());
        file = files.upload(call(owner), "分级存储.txt", BODY, level, null);
        verifyEncryptedObject();
        assertThat(files.download(call(owner), file.id())).isEqualTo(BODY);
        var view = send(login(owner), get("/api/v1/files/{id}", file.id()), 200);
        assertThat(view.get("securityLevel").asString()).isEqualTo(level);
        assertThat(view.toString()).doesNotContain("storageKey", "cipherNonce", directory.toString(), MARKER);
        send(login(reader), get("/api/v1/files/{id}/download", file.id()), 404);
    }

    /** 所有者只在单件详情中核对指定申请人。即使同名，也不能把目录中的其他员工当作收件对象。 */
    @Test
    void onlyOwnerCanConfirmAnEligibleApplicantOnTheDetail() throws Exception {
        when(clock.instant()).thenReturn(START);
        var issuer = login(owner);
        var member = login(reader);
        var code = send(member,get("/api/v1/me"),200).path("memberCode").asString();
        file = files.upload(call(owner),"交付对象.txt",BODY,"INTERNAL",reader);
        String path = "/api/v1/files/" + file.id();
        var detail = send(issuer,get(path),200);
        var recipient = detail.path("requestApplicant");
        assertThat(recipient.propertyNames()).containsExactlyInAnyOrder("id","name","memberCode");
        assertThat(recipient.path("id").asString()).isEqualTo(reader.toString());
        assertThat(recipient.path("memberCode").asString()).isEqualTo(code);
        var list = send(issuer,get("/api/v1/files"),200);
        assertThat(list.path("items").get(0).path("requestApplicant").isNull()).isTrue();
        approvalService.grant(call(owner),file.id(),reader,false,EXPIRY,null);
        var restricted = send(member,get(path),200);
        assertThat(restricted.path("requestApplicantId").isNull()).isTrue();
        assertThat(restricted.path("requestApplicant").isNull()).isTrue();
        db.sql("DELETE FROM role_permissions WHERE role_id='EMPLOYEE' AND permission_code='REQUEST_ACCESS'").update();
        var changed = send(issuer,get(path),200);
        assertThat(changed.path("requestApplicantId").asString()).isEqualTo(reader.toString());
        assertThat(changed.path("requestApplicant").isNull()).isTrue();
    }

    /** 通过真实控制器和数据库检查授权管理范围。直接授权和本人邀请可分别撤销，响应不得夹带领取凭据。 */
    @Test
    void enforcesMemberAccessSummaryContract() throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "合成成员核对.txt", BODY, "INTERNAL", reader);
        var issuer = login(owner);
        var recipient = login(reader);
        var grant = approvalService.grant(call(owner), file.id(), reader, false, EXPIRY, null);
        var invitation = invite("PREVIEW");
        String path = "/api/v1/files/" + file.id() + "/access-summary";
        String member = reader.toString();
        var summary = send(issuer, get(path).param("subjectId", member), 200);
        assertThat(summary.propertyNames()).containsExactlyInAnyOrder("subjectId", "scope", "directGrants", "invitations");
        assertThat(summary.path("subjectId").asString()).isEqualTo(member);
        assertThat(summary.path("scope").asString()).isEqualTo("OWN_INVITATIONS_ONLY");
        var grants = summary.path("directGrants");
        assertThat(grants.isArray() && grants.size() == 1).isTrue();
        var row = grants.get(0);
        assertThat(row.propertyNames()).containsExactlyInAnyOrder("id", "subjectId", "subjectType", "subjectName",
                "memberCode", "grantedBy", "permissions", "source", "sourceFileId", "inheritable", "status",
                "accessRequestId", "createdAt", "revokedAt", "expiresAt");
        assertThat(row.path("id").asString()).isEqualTo(grant.id().toString());
        assertThat(row.path("subjectId").asString()).isEqualTo(member);
        assertThat(row.path("grantedBy").propertyNames()).containsExactlyInAnyOrder("id", "name", "memberCode");
        assertThat(row.path("grantedBy").path("id").asString()).isEqualTo(owner.toString());
        assertThat(row.path("permissions").get(0).asString()).isEqualTo("VIEW");
        assertThat(row.path("status").asString()).isEqualTo("ACTIVE");
        var invitations = summary.path("invitations");
        assertThat(invitations.isArray() && invitations.size() == 1).isTrue();
        var item = invitations.get(0);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("shareId", "permission", "expiresAt", "canRedeem", "ticketUntil");
        assertThat(item.path("shareId").asString()).isEqualTo(invitation.id.toString());
        assertThat(item.path("permission").asString()).isEqualTo("PREVIEW");
        assertThat(Instant.parse(item.path("expiresAt").asString())).isEqualTo(EXPIRY);
        assertThat(item.path("canRedeem").isBoolean() && item.path("canRedeem").asBoolean()).isTrue();
        assertThat(item.path("ticketUntil").isNull()).isTrue();

        // 持有查看权及邀请并不授予管理权。分别验证输入、身份、管理权和文件不存在的错误契约。
        summaryDenied(issuer, get(path), 400, "INVALID_INPUT");
        summaryDenied(issuer, get(path).param("subjectId", "invalid"), 400, "INVALID_INPUT");
        summaryDenied(null, get(path).param("subjectId", member), 401, "UNAUTHENTICATED");
        summaryDenied(recipient, get(path).param("subjectId", member), 403, "FORBIDDEN");
        summaryDenied(issuer, get("/api/v1/files/{id}/access-summary", UUID.randomUUID())
                .param("subjectId", member), 404, "NOT_FOUND");

        // 撤销直接授权后，已领邀请的有效期仍须展示。撤销个人邀请后才应清空该数组。
        invitation.redeem(recipient);
        approvalService.revoke(call(owner), file.id(), grant.id());
        var remaining = send(issuer, get(path).param("subjectId", member), 200);
        assertThat(remaining.path("directGrants").isArray() && remaining.path("directGrants").isEmpty()).isTrue();
        var redeemed = remaining.path("invitations").get(0);
        assertThat(redeemed.propertyNames()).containsExactlyInAnyOrder("shareId", "permission", "expiresAt", "canRedeem", "ticketUntil");
        assertThat(Instant.parse(redeemed.path("ticketUntil").asString())).isAfter(START).isBeforeOrEqualTo(EXPIRY);
        shares.revokeInvitation(call(owner), invitation.id, reader);
        var removed = send(issuer, get(path).param("subjectId", member), 200);
        assertThat(removed.path("invitations").isArray() && removed.path("invitations").isEmpty()).isTrue();
    }

    /** 错误体限于公共字段。仅 403 返回拒绝原因，其他状态均不能借 details 泄露授权或成员信息。 */
    private void summaryDenied(Client client, AbstractMockHttpServletRequestBuilder<?> request,
                               int expected, String code) throws Exception {
        request.secure(true);
        if (client != null) request.header("Authorization", client.authorization());
        var response = http.perform(request).andExpect(status().is(expected)).andReturn().getResponse();
        var error = json.readTree(response.getContentAsByteArray());
        assertThat(error.propertyNames()).containsExactlyInAnyOrder("code", "message", "details", "requestId");
        assertThat(error.path("code").asString()).isEqualTo(code);
        assertThat(error.path("requestId").asString()).isEqualTo(response.getHeader("X-Request-Id"));
        var details = error.path("details");
        assertThat(details.isObject()).isTrue();
        if (expected == 403) {
            assertThat(details.propertyNames()).containsExactly("reasonCode");
            assertThat(details.path("reasonCode").asString()).isEqualTo("NO_GRANT");
        } else {
            assertThat(details.isEmpty()).isTrue();
        }
    }

    /** 文件级的有效截止与单张申请的有效期分开。分批给权后，各自校验早到期和精确截止。 */
    @Test
    void fileDeadlinesIntersectActionsForTheCurrentMemberOnly() throws Exception {
        when(clock.instant()).thenReturn(START);
        var issuer = login(owner);
        var member = login(reader);
        file = files.upload(call(owner), "合同期限.txt", BODY, "INTERNAL", reader);
        String path = "/api/v1/files/" + file.id();
        Instant longer = START.plusSeconds(300);
        var view = approvalService.grant(call(owner), file.id(), reader, false, EXPIRY, null);
        var first = send(member, get(path), 200);
        assertThat(first.path("viewUntil").asString()).isEqualTo(EXPIRY.toString());
        assertThat(first.path("downloadUntil").isNull()).isTrue();
        approvalService.grant(call(owner), file.id(), reader, true, longer, null);
        var shared = send(member, get("/api/v1/files").param("scope", "SHARED"), 200).path("items").get(0);
        assertThat(shared.path("viewUntil").asString()).isEqualTo(EXPIRY.toString());
        assertThat(shared.path("downloadUntil").asString()).isEqualTo(EXPIRY.toString());
        var own = send(issuer, get(path), 200);
        assertThat(own.path("viewUntil").isNull()).isTrue();
        assertThat(own.path("downloadUntil").isNull()).isTrue();
        approvalService.revoke(call(owner), file.id(), view.id());
        assertThat(send(member, get(path), 403).path("details").path("downloadRestoresUntil").asString())
                .isEqualTo(longer.toString());
        assertThat(send(member, get("/api/v1/files").param("scope", "SHARED"), 200).path("total").asLong()).isZero();
        Instant latest = longer.plusSeconds(100);
        approvalService.grant(call(owner), file.id(), reader, false, latest, longer);
        var both = send(member, get(path), 200);
        assertThat(both.path("viewUntil").asString()).isEqualTo(latest.toString());
        assertThat(both.path("downloadUntil").asString()).isEqualTo(longer.toString());
        when(clock.instant()).thenReturn(longer);
        var later = send(member, get(path), 200);
        assertThat(later.path("viewUntil").asString()).isEqualTo(latest.toString());
        assertThat(later.path("downloadUntil").isNull()).isTrue();
        assertThat(later.path("permissions").toString()).doesNotContain("DOWNLOAD");
        send(member, get(path + "/download"), 403);
        when(clock.instant()).thenReturn(latest);
        send(member, get(path), 403);
    }

    /** 待办只含收件人识别交接所需的字段。页面外的排序、越界与越权请求均经过真实控制器。 */
    @Test
    void designatedNoticesArePrivateMinimalAndPaged() throws Exception {
        when(clock.instant()).thenReturn(START);
        var member = login(reader);
        var sender = login(owner);
        String path = "/api/v1/workspace/request-notices";
        http.perform(get(path).secure(true)).andExpect(status().isUnauthorized());
        send(login(auditor), get(path), 403);
        send(member, get(path).param("size", "101"), 400);
        send(member, get(path).param("page", "0"), 400);
        files.upload(call(owner), "未指定的合成文件.txt", BODY, "INTERNAL", null);
        var first = files.upload(call(owner), "文件甲合成名称.txt", BODY, "CONFIDENTIAL", reader);
        var second = files.upload(call(owner), "文件乙合成名称.txt", BODY, "INTERNAL", reader);
        // 两笔在同一微秒上传。文件编号只决定并列顺序，不能拿短编号作为提交依据。
        var ordered = List.of(first.id().toString(), second.id().toString()).stream().sorted().toList();
        var summary = send(member, get("/api/v1/dashboard"), 200);
        assertThat(summary.path("availableRequests").asLong()).isEqualTo(2);
        assertThat(summary.toString()).doesNotContain(first.id().toString(), second.id().toString(), first.name(), second.name());
        assertThat(send(sender, get(path).param("actorId", reader.toString()), 200).path("total").asLong()).isZero();
        assertThat(send(member, get("/api/v1/files"), 200).path("total").asLong()).isZero();
        assertThat(send(member, get("/api/v1/access-requests"), 200).path("total").asLong()).isZero();
        for (int i = 1; i <= 2; i++) {
            var result = send(member, get(path).param("size", "1").param("page", Integer.toString(i)), 200);
            assertThat(result.path("total").asLong()).isEqualTo(2);
            assertThat(result.path("items").size()).isOne();
            var row = result.path("items").get(0);
            assertThat(row.propertyNames()).containsExactlyInAnyOrder("fileId", "versionId", "ownerName", "ownerCode",
                    "createdAt", "previewAvailable");
            String expected = ordered.get(i - 1);
            assertThat(row.path("fileId").asString()).isEqualTo(expected);
            assertThat(row.path("versionId").asString()).isEqualTo((first.id().toString().equals(expected)
                    ? first.versionId() : second.versionId()).toString());
            assertThat(row.path("ownerCode").asString()).matches("M[0-9]{6,}");
            assertThat(row.path("ownerName").asString()).isEqualTo("合成验收账号");
            assertThat(row.path("previewAvailable").asBoolean()).isTrue();
            assertThat(result.toString()).doesNotContain(first.name(), second.name(), owner.toString(), reader.toString(), MARKER);
        }
        assertThat(send(member, get(path).param("page","3").param("size","1"), 200).path("items").size()).isZero();
        send(member, get("/api/v1/files/" + first.id() + "/download"), 403);
        db.sql("DELETE FROM role_menus WHERE role_id='EMPLOYEE' AND menu_code='FILES'").update();
        assertThat(send(member, get("/api/v1/dashboard"), 200).path("availableRequests").asLong()).isZero();
        send(member, get(path), 403);
        submitNotice(member, first, 403, "FORBIDDEN");
        db.sql("INSERT INTO role_menus(role_id,menu_code) VALUES ('EMPLOYEE','FILES')").update();
        assertThat(send(member, get(path), 200).path("total").asLong()).isEqualTo(2);
        db.sql("DELETE FROM role_permissions WHERE role_id='EMPLOYEE' AND permission_code='REQUEST_ACCESS'").update();
        send(member, get(path), 403);
        assertThat(send(member, get("/api/v1/dashboard"), 200).path("availableRequests").asLong()).isZero();
        submitNotice(member, first, 403, "FORBIDDEN");
    }

    /** 验证指定入口和备用链接共用同一个待办。旧表单既不能在换版后提交，也不能在撤回、回收或另授后复活。 */
    @Test
    void requestNoticeTracksVersionSubmissionAndIndependentGrants() throws Exception {
        when(clock.instant()).thenReturn(START);
        var member = login(reader);
        var supervisor = login(approver);
        var actor = call(owner);
        String notices = "/api/v1/workspace/request-notices";
        var original = files.upload(actor, "老交接.txt", BODY, "INTERNAL", reader);
        // 显式传入空版本与从普通入口省略版本含义不同。输入失败不得消费本人仍在办理的交接。
        for (String invalid : List.of("null", "\"\"", "\"1-2-3-4-5\"", "\"不是编号\"", "false", "[]")) {
            String bad = """
                    {"permissions":["VIEW"], "reason":"合成用途", "noticeVersionId":%s}
                    """.formatted(invalid);
            var rejected = send(member, post("/api/v1/files/" + original.id() + "/access-requests")
                    .contentType("application/json").content(bad), 400);
            assertThat(rejected.path("code").asString()).isEqualTo("INVALID_INPUT");
        }
        assertThat(send(member, get(notices), 200).path("total").asLong()).isEqualTo(1);
        var submitted = submitNotice(member, original, 201, null);
        var requestId = UUID.fromString(submitted.path("id").asString());
        var duplicate = submitNotice(member, original, 409, "REQUEST_PENDING");
        assertThat(duplicate.path("details").path("accessRequestId").asString()).isEqualTo(requestId.toString());
        assertThat(send(member, get(notices), 200).path("total").asLong()).isZero();
        accessRequests.withdraw(call(reader), requestId);
        submitNotice(member, original, 409, "STATE_CONFLICT");
        // 撤回后保留成员经普通入口再次申请的资格，旧确认不能用于新一笔授权。
        var retry = accessRequests.request(call(reader), original.id(), true, false, "重新核对合成对账单");
        approvalService.decide(call(approver), retry, false, null, "请补齐合成说明", null, Set.of());
        submitNotice(member, original, 409, "STATE_CONFLICT");
        var fallback = files.upload(actor, "备用入口.txt", BODY, "INTERNAL", reader);
        send(member, post("/api/v1/files/" + fallback.id() + "/access-requests").contentType("application/json").content("""
                {"permissions":["VIEW","DOWNLOAD"], "reason":"从备用入口申请"}
                """), 201);
        assertThat(send(member, get(notices), 200).path("total").asLong()).isZero();

        var changed = files.upload(actor, "待换版.txt", BODY, "INTERNAL", reader);
        lifecycle.upload(actor, changed.id(), changed.versionId(), changed.name(), BODY, "已更新");
        submitNotice(member, changed, 409, "VERSION_CHANGED");
        // 非指定用户即使持有旧的内部编号，仍不能凭错误类型判断版本是否变更。
        submitNotice(supervisor, changed, 404, "NOT_FOUND");
        assertThat(send(member, get(notices), 200).path("total").asLong()).isZero();
        var recovered = files.upload(actor, "待回收.txt", BODY, "INTERNAL", reader);
        lifecycle.trash(actor, recovered.id(), null);
        lifecycle.restore(actor, recovered.id(), false, null, null, null);
        submitNotice(member, recovered, 404, "NOT_FOUND");
        var grantFile = files.upload(actor, "提前授权.txt", BODY, "INTERNAL", reader);
        approvalService.grant(actor, grantFile.id(), approver, false, EXPIRY, null);
        assertThat(send(member, get(notices), 200).path("total").asLong()).isOne();
        var granted = approvalService.grant(actor, grantFile.id(), reader, false, EXPIRY, null);
        submitNotice(member, grantFile, 409, "ALREADY_AUTHORIZED");
        approvalService.revoke(actor, grantFile.id(), granted.id());
        submitNotice(member, grantFile, 409, "STATE_CONFLICT");
        assertThat(send(member, get(notices), 200).path("total").asLong()).isZero();
        assertThat(db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE actor_id=? AND action='ACCESS_REQUEST_SUBMITTED' AND outcome='SUCCESS'
                """).param(reader.toString()).query(Long.class).single()).isEqualTo(3);
    }

    /** 每次按最初所见版本提交。测试只核对业务结果，不把请求、凭证或合成正文写到输出中。 */
    private JsonNode submitNotice(Client actor, FileInfo target, int statusCode, String code) throws Exception {
        String body = json.writeValueAsString(java.util.Map.of("permissions", List.of("VIEW"), "reason", "合成申请用途",
                "noticeVersionId", target.versionId()));
        var response = send(actor, post("/api/v1/files/" + target.id() + "/access-requests")
                .contentType("application/json").content(body), statusCode);
        if (code != null) assertThat(response.path("code").asString()).isEqualTo(code);
        return response;
    }

    /** 从同一账号查看待办、结果和撤权影响，菜单隐藏后摘要和标题必须同时清空。 */
    @Test
    void remindersFollowCurrentScopeAndKeepDetailOutOfTheSummary() throws Exception {
        when(clock.instant()).thenReturn(START);
        String path = "/api/v1/dashboard";
        var member = login(reader);
        var supervisor = login(approver);
        send(login(auditor), get(path),403);
        send(member,get(path).param("view","EVERYONE"),400);
        long before = send(supervisor,get(path),200).path("pendingReviews").asLong();
        file = files.upload(call(owner), "七日内的授权结果.txt", BODY, "INTERNAL", reader);
        var first = accessRequests.request(call(reader),file.id(),true,false,"合成申请");
        assertThat(send(supervisor,get(path),200).path("pendingReviews").asLong()).isEqualTo(before + 1);
        assertThat(send(member,get(path),200).path("pendingReviews").asLong()).isZero();
        approvalService.decide(call(approver),first,false,null,"材料不全", null, Set.of());
        var rejected = send(member,get(path).param("view","DETAIL"),200).path("updates").get(0);
        assertThat(rejected.path("kind").asString()).isEqualTo("REJECTED");
        assertThat(rejected.path("requestId").asString()).isEqualTo(first.toString());
        when(clock.instant()).thenReturn(START.plusSeconds(1));
        var second = accessRequests.request(call(reader),file.id(),true,true,"补齐材料");
        var grant = approvalService.decide(call(approver),second,true,EXPIRY,null, null, Set.of("VIEW", "DOWNLOAD"));
        var summary = send(member,get(path),200);
        assertThat(summary.path("expiringFiles").asLong()).isOne();
        assertThat(summary.path("recentUpdates").asLong()).isOne();
        assertThat(summary.toString()).doesNotContain(file.name(), file.id().toString(), second.toString());
        assertThat(send(supervisor,get(path),200).path("pendingReviews").asLong()).isEqualTo(before);
        var detail = send(member,get(path).param("view","DETAIL"),200);
        assertThat(detail.path("updates").get(0).path("kind").asString()).isEqualTo("APPROVED");
        assertThat(detail.path("expiring").get(0).path("kind").asString()).isEqualTo("BOTH_ENDING");
        assertThat(detail.path("expiring").get(0).path("at").asString()).isEqualTo(EXPIRY.toString());
        approvalService.revoke(call(owner),file.id(),grant.grantId());
        var revoked = send(member,get(path).param("view","DETAIL"),200);
        assertThat(revoked.path("expiringFiles").asLong()).isZero();
        assertThat(revoked.path("recentUpdates").asLong()).isZero();
        assertThat(revoked.toString()).doesNotContain(second.toString(), "APPROVED", "REJECTED");
        when(clock.instant()).thenReturn(START.plusSeconds(2));
        approvalService.grant(call(owner),file.id(),reader,false,EXPIRY,null);
        assertThat(send(member,get(path).param("view","DETAIL"),200).path("recentUpdates").asLong()).isOne();
        db.sql("DELETE FROM role_menus WHERE role_id='EMPLOYEE' AND menu_code='FILES'").update();
        var hidden = send(member,get(path).param("view","DETAIL"),200);
        assertThat(hidden.path("recentUpdates").asLong()).isZero();
        assertThat(hidden.toString()).doesNotContain(file.name(), first.toString());
    }

    /** 下载先于查看失效时只提示下载。截止微秒、72 小时和七天按同一业务时钟判断。 */
    @Test
    void noticesUseEffectiveDeadlinesAndLimitOnlyTheRows() throws Exception {
        when(clock.instant()).thenReturn(START);
        var member = login(reader);
        String path = "/api/v1/dashboard?view=DETAIL";
        file = files.upload(call(owner), "权限组合.txt", BODY, "INTERNAL", reader);
        var end = START.plusSeconds(72 * 3600);
        var view = approvalService.grant(call(owner),file.id(),reader,false,end,null);
        var download = approvalService.grant(call(owner),file.id(),reader,true,EXPIRY,null);
        var preview = send(member,get(path),200);
        assertThat(preview.path("expiringFiles").asLong()).isOne();
        assertThat(preview.path("expiring").get(0).path("kind").asString()).isEqualTo("DOWNLOAD_ENDING");
        assertThat(preview.path("updates").get(0).path("kind").asString()).isEqualTo("GRANTED");
        approvalService.revoke(call(owner),file.id(),view.id());
        var orphan = send(member,get(path),200);
        assertThat(orphan.path("recentUpdates").asLong()).isZero();
        assertThat(orphan.path("expiringFiles").asLong()).isZero();
        approvalService.revoke(call(owner),file.id(),download.id());
        approvalService.grant(call(owner),file.id(),reader,false,end,null);
        assertThat(send(member,get(path),200).path("expiring").get(0).path("kind").asString()).isEqualTo("VIEW_ENDING");
        for (int i=0; i<7; i++) {
            var next = files.upload(call(owner), "较晚到期" + i + ".txt", BODY, "INTERNAL", reader);
            approvalService.grant(call(owner),next.id(),reader,false,START.plusSeconds(9 * 86400),null);
        }
        var many = send(member,get(path),200);
        assertThat(many.path("recentUpdates").asLong()).isEqualTo(8);
        assertThat(many.path("updates").size()).isEqualTo(5);
        assertThat(many.path("expiringFiles").asLong()).isOne();
        when(clock.instant()).thenReturn(end);
        assertThat(send(member,get(path),200).path("expiringFiles").asLong()).isZero();
        when(clock.instant()).thenReturn(START.plusSeconds(7 * 86400));
        assertThat(send(member,get(path),200).path("recentUpdates").asLong()).isEqualTo(7);
        when(clock.instant()).thenReturn(START.plusSeconds(7 * 86400).plusNanos(1000));
        var late = send(member,get(path),200);
        assertThat(late.path("recentUpdates").asLong()).isZero();
        assertThat(late.path("expiringFiles").asLong()).isEqualTo(7);
        assertThat(late.path("expiring").size()).isEqualTo(5);
    }

    /** 分布不能通过切换范围查看他人数据。目录、独立邀请及到期授权均不计入当前可读文件。 */
    @Test
    void groupsOnlyAccessibleFilesAndAllRequestStates() throws Exception {
        when(clock.instant()).thenReturn(START);
        var me = login(reader);
        var issuer = login(owner);
        var reviewer = login(approver);
        String path = "/api/v1/workspace/summary";
        send(me, get(path).param("scope", "REVIEW"),403);
        send(me, get(path).param("scope", "OTHER"),400);
        send(login(auditor), get(path).param("scope", "FILES"),403);
        var mine = send(me, get(path).param("scope","MINE"),200);
        assertThat(mine.path("counts").size()).isEqualTo(5);
        assertThat(mine.path("total").asInt()).isZero();
        send(issuer, post("/api/v1/folders").contentType("application/json")
                .content("{\"name\":\"汇总测试\",\"securityLevel\":\"INTERNAL\"}"),201);
        file = files.upload(call(owner),"合成分组.txt",BODY,"INTERNAL", reader);
        invite("PREVIEW");
        assertThat(send(me,get(path).param("scope","FILES"),200).path("total").asInt()).isZero();
        assertThat(send(issuer,get(path).param("scope","FILES"),200).path("total").asInt()).isOne();
        var before = send(reviewer, get(path).param("scope","REVIEW"),200);
        var first = accessRequests.request(call(reader),file.id(),true,false,"合成申请");
        accessRequests.withdraw(call(reader), first);
        accessRequests.request(call(reader),file.id(),true,false,"合成复核");
        send(issuer, post("/api/v1/files/" + file.id() + "/acl").contentType("application/json")
                .content("{\"subjectType\":\"USER\",\"subjectId\":\"" + reader + "\",\"permissions\":[\"VIEW\"],\"expiresAt\":\"" + EXPIRY + "\"}"),201);
        var review = send(reviewer, get(path).param("scope","REVIEW"),200);
        assertThat(review.path("total").asInt()).isEqualTo(before.path("total").asInt() + 2);
        var now = send(me, get(path).param("scope","MINE"),200);
        assertThat(now.path("counts").path("WITHDRAWN").asInt()).isOne();
        assertThat(now.path("counts").path("CLOSED").asInt()).isOne();
        assertThat(send(issuer, get(path).param("scope","MINE"),200).path("total").asInt()).isZero();
        var visible = send(me, get(path).param("scope","FILES"),200);
        assertThat(visible.path("counts").path("INTERNAL").asInt()).isOne();
        assertThat(visible.toString()).doesNotContain(file.id().toString(), file.name());
        when(clock.instant()).thenReturn(EXPIRY);
        assertThat(send(me, get(path).param("scope","FILES"),200).path("total").asInt()).isZero();
    }

    /** 同一人、同一文件，普通请求可读。错误版本、已停用的文件引用及缺版本条件均不得交付正文。 */
    @Test
    void previewDownloadAndDetailsRespectPageVersion() throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "合成版本复核.txt", BODY, "INTERNAL", null);
        var issuer = login(owner);
        var observer = login(auditor);
        String base = "/api/v1/files/" + file.id();
        String current = file.versionId().toString();
        String before = UUID.randomUUID().toString();
        for (var suffix : List.of("", "/preview", "/download")) {
            assertThat(send(issuer, get(base + suffix).param("expectedVersionId", before), 409).path("code").asString())
                    .isEqualTo("VERSION_CHANGED");
            send(issuer, get(base + suffix).param("fromKnowledge","true"), 400);
            send(issuer, get(base + suffix).param("fromKnowledge","true").param("expectedVersionId", current),404);
            send(observer, get(base + suffix).param("expectedVersionId", before),404);
            http.perform(get(base + suffix).param("expectedVersionId",current).secure(true)
                    .header("Authorization", issuer.authorization())).andExpect(status().isOk());
        }
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE target_id=? AND reason_code='VERSION_CHANGED' AND outcome='DENIED'")
                .param(file.id().toString()).query(Integer.class).single()).isEqualTo(3);
    }

    /** 使用实际账号、菜单及审计查询验证阅读范围与功能权限独立，变更可以追溯到目标账号。 */
    @Test
    void campusCatalogDistinguishesRolesAndRecordsTarget() throws Exception {
        when(clock.instant()).thenReturn(START);
        assertThat(campus.addActiveMember(reader)).isOne();
        assertThat(campus.addActiveMember(reader)).isZero();
        assertThat(campus.addActiveMember(auditor)).isOne();
        var members = campus.candidates(reader, auditor);
        assertThat(members).hasSize(2).allMatch(m -> m.active() && m.memberCode().startsWith("M"));
        assertThat(members.get(0).memberCode()).isNotEqualTo(members.get(1).memberCode());
        assertThat(members).anyMatch(m -> m.id().equals(reader) && m.useEnabled() && m.menuVisible())
                .anyMatch(m -> m.id().equals(auditor) && !m.useEnabled() && !m.menuVisible());
        assertThat(campus.removeMember(reader)).isOne();
        assertThat(campus.removeMember(reader)).isZero();
        var change = call(approver);
        campus.auditMembership(change, "hutb-public", reader, false, LocalDateTime.ofInstant(START, ZoneOffset.UTC));
        var event = send(login(auditor), get("/api/v1/audit-events").param("q", change.requestId().toString()),200)
                .path("items").get(0);
        assertThat(event.path("subjectId").asString()).isEqualTo(reader.toString());
        assertThat(event.path("actorId").asString()).isEqualTo(approver.toString());
        assertThat(event.path("reasonCode").asString()).isEqualTo("HUTB_MEMBER_REVOKED");
    }

    /** 改角色前后即使分享数量相同，也必须核对具体分享集合。再次授予功能不能恢复旧邀请。 */
    @Test
    void requiresFreshRoleImpactWhenLiveSharesAreReplaced() throws Exception {
        when(clock.instant()).thenReturn(START);
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?, 'SUPER_ADMIN')")
                .param(approver.toString()).update();
        // 收件人另有同等功能，收回 EMPLOYEE 时仍然可以独立访问分享入口。
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?, 'COLLABORATOR')")
                .param(reader.toString()).update();
        file = files.upload(call(owner),"业务交接.txt",BODY,"INTERNAL",reader);
        var admin = login(approver);
        var recipient = login(reader);
        String path = "/api/v1/role-policies/EMPLOYEE";
        long version = db.sql("SELECT policy_version FROM roles WHERE id='EMPLOYEE'").query(Long.class).single();
        var draft = new java.util.HashMap<String,Object>();
        draft.put("version",version);
        draft.put("permissions", List.of());
        draft.put("menus",List.of());
        var old = invite("DOWNLOAD");
        var preview = send(admin,post(path+"/preview").contentType("application/json")
                .content(json.writeValueAsBytes(draft)),200);
        assertThat(preview.get("endingShares").asInt()).isOne();
        assertThat(preview.get("lost").get("MANAGE_FILES").asInt()).isOne();
        assertThat(preview.toString()).doesNotContain(file.name(),file.id().toString(),old.id.toString());
        shares.revoke(call(owner),old.id);
        var current = invite("DOWNLOAD");
        current.redeem(recipient);
        draft.put("impactKey",preview.get("impactKey").asString());
        var stale = send(admin,put(path).contentType("application/json").content(json.writeValueAsBytes(draft)),409);
        assertThat(stale.get("code").asString()).isEqualTo("ROLE_IMPACT_CHANGED");
        verify(Route.SHARE_DOWNLOAD, recipient,current,null,200,null,null);
        var refreshed = send(admin,post(path+"/preview").contentType("application/json")
                .content(json.writeValueAsBytes(draft)),200);
        assertThat(refreshed.get("endingShares").asInt()).isOne();
        assertThat(refreshed.get("impactKey")).isNotEqualTo(preview.get("impactKey"));
        draft.put("impactKey",refreshed.get("impactKey").asString());
        send(admin,put(path).contentType("application/json").content(json.writeValueAsBytes(draft)),200);
        assertThat(db.sql("SELECT count(*) FROM file_share_sessions WHERE share_id=?")
                .param(current.id.toString()).query(Long.class).single()).isZero();

        draft.put("version",version+1);
        draft.put("permissions",List.of("MANAGE_FILES"));
        var renew = send(admin,post(path+"/preview").contentType("application/json")
                .content(json.writeValueAsBytes(draft)),200);
        draft.put("impactKey",renew.get("impactKey").asString());
        send(admin,put(path).contentType("application/json").content(json.writeValueAsBytes(draft)),200);
        assertThat(db.sql("SELECT revoked_at IS NOT NULL FROM file_shares WHERE id=?")
                .param(current.id.toString()).query(Boolean.class).single()).isTrue();
    }

    /** 对比权限变化前后的直接访问与分享访问，同时检查响应内容和每次调用的审计结果。 */
    @Test
    void verifiesEachContentRouteAndItsAuditBeforeAndAfterPermissionChanges() throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "合成正文.txt", BODY, "INTERNAL", reader);
        verifyEncryptedObject();
        var recipient = login(reader);
        var observer = login(auditor);
        var preview = invite("PREVIEW");
        var download = invite("DOWNLOAD");

        // 无登录在拦截器即被拒绝，不计入已识别主体的文件业务审计分母。
        for (Route route : Route.values()) {
            verify(route, null, route.name().startsWith("SHARE_") ? preview : null, null,
                    401, "UNAUTHENTICATED", null);
        }
        // 审计职责与正文权限相互独立。被指定可申请、受邀但尚未兑换，也都不能交付正文。
        for (Route route : List.of(Route.FILE_PREVIEW, Route.FILE_DOWNLOAD, Route.FILE_VERSION_DOWNLOAD)) {
            verify(route, observer, null, null, 404, "NOT_FOUND", "NOT_FOUND");
            verify(route, recipient, null, null, 403, "ACCESS_REQUESTABLE", "NO_GRANT");
        }
        for (Route route : List.of(Route.SHARE_PREVIEW, Route.SHARE_DOWNLOAD)) {
            verify(route, observer, download, null, 403, "SHARE_AUDIENCE_DENIED", "SHARE_AUDIENCE_DENIED");
            verify(route, recipient, download, null, 401, "INVALID_SHARE_TICKET", "INVALID_SHARE_TICKET");
        }

        var viewGrant = approve("VIEW");
        verify(Route.FILE_PREVIEW, recipient, null, viewGrant, 200, null, "ACL_ACTIVE");
        verify(Route.FILE_DOWNLOAD, recipient, null, null, 403, "DOWNLOAD_NOT_GRANTED", "DOWNLOAD_NOT_GRANTED");
        verify(Route.FILE_VERSION_DOWNLOAD, recipient, null, null, 403, "DOWNLOAD_NOT_GRANTED", "DOWNLOAD_NOT_GRANTED");
        var downloadGrant = approve("DOWNLOAD");

        // 直接 ACL 已允许下载，分享仍须按仅预览政策返回栅格图，不能借用直接下载权。
        preview.redeem(recipient);
        verify(Route.SHARE_PREVIEW, recipient, preview, null, 200, null, null);
        verify(Route.SHARE_DOWNLOAD, recipient, preview, null, 403, "DOWNLOAD_NOT_GRANTED", "DOWNLOAD_NOT_GRANTED");
        shares.revokeInvitation(call(owner), preview.id, reader);
        for (Route route : List.of(Route.SHARE_PREVIEW, Route.SHARE_DOWNLOAD)) {
            verify(route, recipient, preview, null, 403, "SHARE_INVITATION_REVOKED", "SHARE_INVITATION_REVOKED");
        }
        verify(Route.FILE_PREVIEW, recipient, null, viewGrant, 200, null, "ACL_ACTIVE");
        verify(Route.FILE_DOWNLOAD, recipient, null, downloadGrant, 200, null, "ACL_ACTIVE");
        verify(Route.FILE_VERSION_DOWNLOAD, recipient, null, downloadGrant, 200, null, "ACL_ACTIVE");

        // 撤销查看权时，即使另有下载 ACL 也不能直接读。先前独立领取的下载分享仍然有效。
        download.redeem(recipient);
        approvalService.revoke(call(owner), file.id(), viewGrant.decision().grantId());
        for (Route route : List.of(Route.FILE_PREVIEW, Route.FILE_DOWNLOAD, Route.FILE_VERSION_DOWNLOAD)) {
            verify(route, recipient, null, viewGrant, 403, "ACL_REVOKED", "ACL_REVOKED");
        }
        for (Route route : List.of(Route.SHARE_PREVIEW, Route.SHARE_DOWNLOAD)) {
            verify(route, recipient, download, null, 200, null, null);
        }
        shares.revoke(call(owner), download.id);
        for (Route route : List.of(Route.SHARE_PREVIEW, Route.SHARE_DOWNLOAD)) {
            verify(route, recipient, download, null, 410, "SHARE_UNAVAILABLE", "SHARE_REVOKED");
        }

        // 令新授权创建时间晚于旧授权，精确推进到两条路径共同的截止时间，不靠等待或实际系统时钟。
        when(clock.instant()).thenReturn(START.plusSeconds(1));
        UUID additional = accessRequests.request(call(reader), file.id(), true, false, "补回查看");
        var renewed = new Grant(approvalService.decide(call(approver), additional, true, EXPIRY, null, EXPIRY, Set.of("VIEW")), "VIEW");
        var expiring = invite("DOWNLOAD");
        expiring.redeem(recipient);
        when(clock.instant()).thenReturn(EXPIRY);
        for (Route route : List.of(Route.FILE_PREVIEW, Route.FILE_DOWNLOAD, Route.FILE_VERSION_DOWNLOAD)) {
            verify(route, recipient, null, renewed, 403, "ACL_EXPIRED", "ACL_EXPIRED");
        }
        for (Route route : List.of(Route.SHARE_PREVIEW, Route.SHARE_DOWNLOAD)) {
            verify(route, recipient, expiring, null, 410, "SHARE_UNAVAILABLE", "SHARE_EXPIRED");
        }

        assertThat(allowed).containsExactlyInAnyOrder(Route.values());
        assertThat(denied).containsExactlyInAnyOrder(Route.values());
        assertThat(traces).hasSize(37);
        assertThat(successes).isEqualTo(7);
        assertThat(audited).isEqualTo(32);
    }

    /**
     * 从 HTTP 层串联拆分后的控制器。只通过上一步响应取得文件、申请和授权编号，
     * 避免直接调用服务时漏掉请求绑定、权限范围、返回字段或路由错误。
     */
    @Test
    void followsOneApplicationFromUploadThroughRevocationAndAudit() throws Exception {
        when(clock.instant()).thenReturn(Instant.now());
        var uploader = login(owner);
        var applicant = login(reader);
        var reviewer = login(approver);
        var observer = login(auditor);
        var upload = multipart("/api/v1/files")
                .file(new MockMultipartFile("file", "分层验收.txt", "text/plain", BODY))
                .param("securityLevel", "INTERNAL").param("requestApplicantId", reader.toString());
        var saved = send(uploader, upload, 201);
        String id = saved.get("id").asString();
        assertThat(saved.get("requestApplicantId").asString()).isEqualTo(reader.toString());

        var submitted = send(applicant, post("/api/v1/files/{id}/access-requests", id)
                .contentType("application/json").content("""
                    {"permissions":["VIEW","DOWNLOAD"],"reason":"合成验收"}
                    """), 201);
        assertThat(submitted.get("status").asString()).isEqualTo("PENDING");
        String request = submitted.get("id").asString();
        var mine = send(applicant, get("/api/v1/access-requests").param("fileId", id), 200);
        assertThat(mine.get("items").get(0).get("id").asString()).isEqualTo(request);
        send(applicant, get("/api/v1/access-requests").param("scope", "REVIEW"), 403);
        send(reviewer, get("/api/v1/access-requests").param("scope", "REVIEW").param("fileId", id), 400);

        // 显式 null 应被拒绝且不改申请状态。省略字段后可按默认期限批准同一笔申请。
        String decision = "/api/v1/access-requests/{id}/decisions";
        send(reviewer, post(decision, request).contentType("application/json")
                .content("""
                    {"decision":"APPROVE","expectedGrantPermissions":["VIEW","DOWNLOAD"],"expiresAt":null}
                    """), 422);
        var approved = send(reviewer, post(decision, request).contentType("application/json")
                .content("""
                    {"decision":"APPROVE","expectedGrantPermissions":["VIEW","DOWNLOAD"]}
                    """), 200);
        assertThat(approved.get("status").asString()).isEqualTo("APPROVED");
        String grant = approved.get("aclId").asString();
        assertThat(send(uploader, get("/api/v1/files/{id}/acl", id), 200).get(0).get("id").asString()).isEqualTo(grant);
        var bytes = http.perform(get("/api/v1/files/{id}/download", id).secure(true)
                        .header("Authorization", applicant.authorization()))
                .andExpect(status().is(200)).andReturn().getResponse().getContentAsByteArray();
        assertThat(bytes).containsExactly(BODY);
        http.perform(delete("/api/v1/files/{id}/acl/{grant}", id, grant).secure(true)
                .header("Authorization", uploader.authorization())).andExpect(status().is(204));
        var denied = send(applicant, get("/api/v1/files/{id}/download", id), 403);
        assertThat(denied.get("code").asString()).isEqualTo("ACL_REVOKED");
        var events = send(observer, get("/api/v1/audit-events").param("q", denied.get("requestId").asString()), 200);
        var event = events.get("items").get(0);
        assertThat(event.get("accessRequestId").asString()).isEqualTo(request);
        assertThat(event.get("aclId").asString()).isEqualTo(grant);
        assertThat(event.get("outcome").asString()).isEqualTo("DENIED");
    }

    /** 一次领取对应一笔额度。旧凭证恰好到期时既不能读，也不能通过重复领取延长当前分享。 */
    @Test
    void separatesLastClaimFromTicketExpiryAtTheExactInstant() throws Exception {
        when(clock.instant()).thenReturn(START);
        var member = login(reader);
        var session = sessions.identity(member.authorization(), false).session();
        file = files.upload(call(owner), "限次领取.txt", BODY, "INTERNAL", reader);
        var share = new Invitation(shares.create(call(owner), new ShareService.Input(file.id(),"INVITED",
                List.of(reader), "PREVIEW", START.plusSeconds(600), 1, true, null, files.file(call(owner), file.id()).currentVersionId(), UUID.randomUUID())));
        assertThat(shares.inspect(call(reader), share.link).remainingClaims()).isOne();
        var claimed = shares.redeem(call(reader), session, share.link, null);
        share.ticket = claimed.accessTicket();
        assertThat(claimed.remainingClaims()).isZero();
        assertThat(claimed.validUntil()).isEqualTo(START.plusSeconds(300));
        assertThat(shares.detail(call(owner),share.id).status()).isEqualTo("EXHAUSTED");
        when(clock.instant()).thenReturn(claimed.validUntil().minusNanos(1000));
        verify(Route.SHARE_PREVIEW, member, share, null, 200, null, null);
        when(clock.instant()).thenReturn(claimed.validUntil());
        verify(Route.SHARE_PREVIEW, member, share, null, 401, "INVALID_SHARE_TICKET", "INVALID_SHARE_TICKET");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> shares.redeem(call(reader), session, share.link, null))
                .isInstanceOfSatisfying(com.miyu.backend.exception.FileWorkflowException.class, blocked -> {
                    assertThat(blocked.status()).isEqualTo(410);
                    assertThat(blocked.details().get("status")).isEqualTo("EXHAUSTED");
                });
        assertThat(shares.detail(call(owner),share.id).usedAccessCount()).isOne();
    }

    /** 真实 CSV 响应与查询必须对应。文件名、身份、原始条件和不规范的旧事件代码都不可写进表格。 */
    @Test
    void exportsOnlyPermittedAuditColumnsWithAnIndependentCapability() throws Exception {
        when(clock.instant()).thenReturn(START);
        var observer = login(auditor);
        var manager = login(approver);
        var path = "/api/v1/audit-events/export";
        file = files.upload(call(owner), "合成复核文件.txt", BODY, "INTERNAL", reader);
        String key = file.id().toString();
        http.perform(get(path).secure(true)).andExpect(status().is(401));
        send(manager, get("/api/v1/audit-events").param("q", key), 200);
        send(manager, get(path).param("q", key), 403);
        send(login(reader), get(path), 403);
        send(observer, get(path).param("from",START.toString()).param("to",START.toString()), 400);
        send(observer, get(path).param("action","非法"),400);
        var entries = send(observer, get("/api/v1/audit-events").param("q", key).param("action","FILE_UPLOAD"),200);
        var event = entries.get("items").get(0);
        assertThat(send(observer, get("/api/v1/audit-events").param("q",event.path("id").asString()),200)
                .get("total").asInt()).isOne();
        var response = http.perform(get(path).secure(true).header("Authorization", observer.authorization())
                        .param("q","合成复核文件").param("action", "FILE_UPLOAD").param("actor",owner.toString())
                        .param("outcome","SUCCESS").param("from",START.toString()).param("to",START.plusSeconds(1).toString()))
                .andExpect(status().is(200)).andReturn().getResponse();
        assertThat(response.getContentType()).startsWith("text/csv");
        assertThat(response.getHeader("Content-Disposition")).contains("attachment","miyu-audit.csv");
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        assertThat(response.getHeader("X-Export-Count")).isEqualTo("1");
        String csv = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(csv).startsWith("\ufeff事件编号,发生时间（上海）").endsWith("\r\n")
                .contains(key, "FILE_UPLOAD", event.get("id").asString(), event.get("requestId").asString())
                .doesNotContain("合成复核文件", "合成验收账号", IP, MARKER, password);
        assertThat(csv.lines().count()).isEqualTo(2);
        var trace = send(observer, get("/api/v1/audit-events").param("action","AUDIT_EXPORT").param("outcome","SUCCESS"),200);
        assertThat(trace.path("total").asInt()).isOne();
        assertThat(trace.path("items").get(0).path("exportRows").asInt()).isOne();
        assertThat(trace.path("items").get(0).path("exportFilters").toString())
                .contains("ACTION","Q","FROM","TO","ACTOR","OUTCOME").doesNotContain("合成复核文件",owner.toString());
        var empty = http.perform(get(path).secure(true).header("Authorization",observer.authorization())
                .param("q",key).param("to", START.toString())).andExpect(status().is(200)).andReturn().getResponse();
        assertThat(empty.getHeader("X-Export-Count")).isEqualTo("0");
        assertThat(new String(empty.getContentAsByteArray(),StandardCharsets.UTF_8).lines().count()).isOne();

        // 即使将旧格式的异常代码加入受信数据库，也不得在导出中产生公式或额外的列和行。
        UUID legacy = UUID.randomUUID();
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, reason_code, permissions, occurred_at)
                VALUES (?,?,'FILE',?,'FAILURE',?,JSON_ARRAY('VIEW',?),?)
                """).params(legacy.toString(), UUID.randomUUID().toString(), "=1+1", "A,B\r\nC", "+2",
                        LocalDateTime.ofInstant(START,ZoneOffset.UTC)).update();
        var old = http.perform(get(path).secure(true).header("Authorization", observer.authorization())
                        .param("q",legacy.toString())).andExpect(status().is(200)).andReturn().getResponse();
        String[] lines = new String(old.getContentAsByteArray(), StandardCharsets.UTF_8).split("\r\n");
        assertThat(lines).hasSize(2);
        assertThat(lines[1]).contains("VIEW").doesNotContain("=1+1", "A,B", "+2");
        assertThat(lines[1].split(",",-1)).hasSameSizeAs(lines[0].split(",",-1));
    }

    /** 生成恰好一万条独立的合成事件，核验导出上下界。不把首次导出事件算进同一目标的结果。 */
    @Test
    void limitsAuditExportWithoutSilentlyTruncatingOrReturningAttachmentsOnFailure() throws Exception {
        when(clock.instant()).thenReturn(START);
        var observer = login(auditor);
        var path = "/api/v1/audit-events/export";
        var target = UUID.randomUUID().toString();
        String values = "(SELECT 0 AS n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4"
                + " UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)";
        String insert = """
                INSERT INTO audit_events (id,request_id,category,action,outcome,target_id,permissions,occurred_at)
                SELECT UUID(),UUID(),'FILE','FILE_DETAIL','SUCCESS',?,JSON_ARRAY(),UTC_TIMESTAMP(6)
                """;
        db.sql(insert + " FROM " + values + " a CROSS JOIN " + values + " b CROSS JOIN " + values + " c CROSS JOIN "
                + values + " d").param(target).update();
        var full = http.perform(get(path).secure(true).header("Authorization", observer.authorization())
                .param("q", target)).andExpect(status().is(200)).andReturn().getResponse();
        assertThat(full.getHeader("X-Export-Count")).isEqualTo("10000");
        assertThat(new String(full.getContentAsByteArray(), StandardCharsets.UTF_8).lines().count()).isEqualTo(10001);
        db.sql(insert).param(target).update();
        var denied = http.perform(get(path).secure(true).header("Authorization", observer.authorization())
                .param("q",target)).andExpect(status().is(422)).andReturn().getResponse();
        assertThat(denied.getHeader("Content-Disposition")).isNull();
        assertThat(json.readTree(denied.getContentAsByteArray()).path("code").asString()).isEqualTo("EXPORT_LIMIT_EXCEEDED");
        var events = send(observer, get("/api/v1/audit-events").param("action","AUDIT_EXPORT").param("outcome","DENIED"),200);
        assertThat(events.path("items").get(0).path("reasonCode").asString()).isEqualTo("EXPORT_LIMIT_EXCEEDED");
    }

    /** 筛选使用业务时间和完整授权区间，队列统计、页面和身份限制都必须在服务器成立。 */
    @Test
    void filtersReviewQueueBeforePagingAndHidesInactiveNames() throws Exception {
        when(clock.instant()).thenReturn(START.minusSeconds(72 * 3600));
        var early = files.upload(call(owner), "合成报价_9%.txt", BODY, "INTERNAL", reader);
        var first = accessRequests.request(call(reader), early.id(), true, true, "内部备注不供检索");
        when(clock.instant()).thenReturn(START.minusSeconds(24 * 3600 - 1));
        var recent = files.upload(call(owner), "合成报价09A.txt", BODY, "INTERNAL", reader);
        var second = accessRequests.request(call(reader), recent.id(), true, false, "用途核对");
        when(clock.instant()).thenReturn(START);
        var inspector = login(approver);
        var employee = login(reader);
        var list = "/api/v1/access-requests";
        var review = list + "?scope=REVIEW";
        send(employee, get(review).param("q", "报价"), 403);
        send(employee, get(list).param("q", "报价"), 400);
        send(inspector, get(review).param("waitingHours", "24"), 400);
        send(inspector, get(review).param("status", "PENDING").param("expiresWithinDays", "7"), 400);
        send(inspector, get(review).param("status", "PENDING").param("waitingHours", "1"), 400);
        send(inspector, get(review).param("q", "长".repeat(181)), 400);
        send(inspector, get(review).param("action", "SHARE"), 400);
        send(inspector, get(review).param("sort", "UNKNOWN"), 400);
        var oldest = send(inspector, get(review).param("sort","OLDEST").param("size","1").param("q","合成报价"), 200);
        assertThat(oldest.path("total").asInt()).isEqualTo(2);
        assertThat(oldest.path("items").get(0).path("id").asString()).isEqualTo(first.toString());
        var code = oldest.path("items").get(0).path("applicant").path("memberCode").asString();
        assertThat(code).startsWith("M");
        var latest = send(inspector, get(review).param("q",code).param("size","1"), 200);
        assertThat(latest.path("items").get(0).path("id").asString()).isEqualTo(second.toString());
        for (String q : List.of("_9%", code, first.toString(), "合成验收账号")) {
            var matches = send(inspector, get(review).param("q",q).param("action","VIEW_DOWNLOAD")
                    .param("status","PENDING").param("waitingHours","72"), 200);
            assertThat(matches.path("total").asInt()).isOne();
        }
        assertThat(send(inspector, get(review).param("q","_9%"), 200).path("total").asInt()).isOne();
        assertThat(send(inspector, get(review).param("q","内部备注"), 200).path("total").asInt()).isZero();
        assertThat(send(inspector, get(review).param("status","PENDING").param("waitingHours","24"), 200)
                .path("total").asInt()).isOne();
        assertThat(send(inspector, get(review).param("action","VIEW"), 200).path("total").asInt()).isOne();
        assertThat(send(inspector, get(review).param("action","DOWNLOAD"), 200).path("total").asInt()).isZero();

        // 恰好达到三天上界时入选。撤销后不再显示为即将到期，历史申请仍能检索。
        var grant = approvalService.decide(call(approver), first, true, START.plusSeconds(3 * 86400), null, null, Set.of("VIEW", "DOWNLOAD"));
        var approved = review + "&status=APPROVED";
        assertThat(send(inspector, get(approved).param("expiresWithinDays","1"), 200).path("total").asInt()).isZero();
        assertThat(send(inspector, get(approved).param("expiresWithinDays","3"), 200).path("total").asInt()).isOne();
        approvalService.revoke(call(owner), early.id(), grant.grantId());
        assertThat(send(inspector, get(approved).param("expiresWithinDays","3"), 200).path("total").asInt()).isZero();
        assertThat(send(inspector, get(approved).param("q",first.toString()), 200).path("total").asInt()).isOne();
        // 已回收文件的旧文件名不可通过命中数还原，已结束的申请仍可用编号核对。
        http.perform(delete("/api/v1/files/{id}", recent.id()).secure(true)
                .header("Authorization", login(owner).authorization())).andExpect(status().is(204));
        assertThat(send(inspector, get(review).param("q","合成报价09A"), 200).path("total").asInt()).isZero();
        assertThat(send(inspector, get(review).param("q",second.toString()), 200).path("total").asInt()).isOne();
    }

    /** 只替换当前线程的渲染器，权限、数据库、加密存储和审计仍走原路径。故障解除后可主动重试。 */
    @Test
    void reportsRendererFailureSeparatelyFromAnAccessDenial() throws Exception {
        when(clock.instant()).thenReturn(START);
        var output = new ByteArrayOutputStream();
        try (var document = new PDDocument()) {
            document.addPage(new PDPage());
            document.save(output);
        }
        file = files.upload(call(owner),"合成预览重试.pdf",output.toByteArray(),"INTERNAL",reader);
        var member = login(reader);
        var observer = login(auditor);
        approvalService.grant(call(owner),file.id(),reader,false,EXPIRY,null);
        var invitation = invite("PREVIEW");
        invitation.redeem(member);
        var direct = "/api/v1/files/" + file.id() + "/preview";
        var shared = "/api/v1/public/shares/" + invitation.link + "/preview";
        try (var renderer = Mockito.mockStatic(PdfPreview.class)) {
            renderer.when(() -> PdfPreview.render(Mockito.any(byte[].class),Mockito.eq(1)))
                    .thenThrow(new java.io.UncheckedIOException(new java.io.IOException("合成内部诊断")));
            for (boolean throughShare : List.of(false,true)) {
                var request = throughShare ? get(shared).header("X-Share-Ticket",invitation.ticket) : get(direct);
                var failure = send(member,request,503);
                assertThat(failure.path("code").asString()).isEqualTo("PREVIEW_UNAVAILABLE");
                assertThat(failure.path("message").asString()).doesNotContain("合成内部诊断");
                var events = send(observer,get("/api/v1/audit-events").param("q",failure.path("requestId").asString()),200).path("items");
                assertThat(events.size()).isOne();
                var event = events.get(0);
                assertThat(event.path("action").asString()).isEqualTo(throughShare ? "SHARE_PREVIEW" : "FILE_PREVIEW");
                assertThat(event.path("outcome").asString()).isEqualTo("FAILURE");
                assertThat(event.path("reasonCode").asString()).isEqualTo("PREVIEW_UNAVAILABLE");
                assertThat(event.path("versionId").asString()).isEqualTo(file.versionId().toString());
                assertThat(event.path("previewPage").isNull()).isTrue();
            }
        }
        http.perform(get(direct).secure(true).header("Authorization",member.authorization())).andExpect(status().is(200));
        http.perform(get(shared).secure(true).header("Authorization",member.authorization())
                .header("X-Share-Ticket",invitation.ticket)).andExpect(status().is(200));
    }

    /**
     * 两页合成 PDF 通过普通入口与邀请分别交付。每个 HTTP 请求只能对应一条主要事件。
     * 比对真实预览头与 PNG、原始附件和数据库关联，不用前端按钮的可见性推断结果。
     */
    @Test
    void tracksExactPagesAndVersionForBothReadPaths() throws Exception {
        when(clock.instant()).thenReturn(START);
        var output = new ByteArrayOutputStream();
        try (var document = new PDDocument()) {
            document.addPage(new PDPage());
            document.addPage(new PDPage());
            document.save(output);
        }
        byte[] original = output.toByteArray();
        file = files.upload(call(owner), "分页复核.pdf", original, "INTERNAL", reader);
        var member = login(reader);
        var observer = login(auditor);
        var grant = approvalService.grant(call(owner),file.id(),reader,true,EXPIRY,null);
        var invitation = invite("DOWNLOAD");
        invitation.redeem(member);
        String direct = "/api/v1/files/" + file.id();
        for (boolean shared : List.of(false,true)) {
            String path = shared ? "/api/v1/public/shares/" + invitation.link : direct;
            for (int page = shared ? 1 : 0; page <= 4; page++) {
                boolean download = page == 4;
                boolean invalid = page == 3;
                var request = get(path + (download ? "/download" : page == 0 ? "" : "/preview"))
                        .secure(true).header("Authorization",member.authorization());
                if (shared) request.header("X-Share-Ticket",invitation.ticket);
                if (page > 0 && !download) request.param("page",Integer.toString(page));
                var response = http.perform(request).andExpect(status().is(invalid ? 400 : 200)).andReturn().getResponse();
                String trace = response.getHeader("X-Request-Id");
                assertThat(trace).isNotBlank();
                var events = send(observer,get("/api/v1/audit-events").param("q",trace),200).path("items");
                assertThat(events.size()).isOne();
                var event = events.get(0);
                assertThat(event.path("action").asString()).isEqualTo((shared ? "SHARE_" : "FILE_")
                        + (download ? "DOWNLOAD" : page == 0 ? "DETAIL" : "PREVIEW"));
                assertThat(event.path("versionId").asString()).isEqualTo(file.versionId().toString());
                assertThat(event.path("outcome").asString()).isEqualTo(invalid ? "DENIED" : "SUCCESS");
                if (shared) {
                    assertThat(event.path("shareId").asString()).isEqualTo(invitation.id.toString());
                    assertThat(event.path("aclId").isNull()).isTrue();
                } else assertThat(event.path("viewAclId").asString()).isEqualTo(grant.id().toString());
                if (page == 1 || page == 2) {
                    assertThat(response.getContentType()).isEqualTo("image/png");
                    assertThat(response.getHeader("X-Preview-Page")).isEqualTo(Integer.toString(page));
                    assertThat(response.getHeader("X-Preview-Pages")).isEqualTo("2");
                    assertThat(ImageIO.read(new ByteArrayInputStream(response.getContentAsByteArray()))).isNotNull();
                    assertThat(event.path("previewPage").asInt()).isEqualTo(page);
                } else {
                    assertThat(event.path("previewPage").isNull()).isTrue();
                    assertThat(response.getHeader("X-Preview-Page")).isNull();
                    if (download) assertThat(response.getContentAsByteArray()).containsExactly(original);
                    if (invalid) {
                        assertThat(response.getContentType()).startsWith("application/json");
                        assertThat(event.path("reasonCode").asString()).isEqualTo("INVALID_INPUT");
                    }
                }
            }
        }
        approvalService.revoke(call(owner),file.id(),grant.id());
        var denial = send(member,get(direct + "/preview").param("page","2"),403);
        var events = send(observer,get("/api/v1/audit-events").param("q",denial.path("requestId").asString()),200).path("items");
        assertThat(events.size()).isOne();
        assertThat(events.get(0).path("outcome").asString()).isEqualTo("DENIED");
        assertThat(events.get(0).path("versionId").asString()).isEqualTo(file.versionId().toString());
        assertThat(events.get(0).path("previewPage").isNull()).isTrue();
    }

    /** 分次获得查看和下载后，单撤查看。组合选项、补批提示与审计必须基于同一批有效授权。 */
    @Test
    void restoresOnlyMissingViewAfterSeparateApprovalAndTracksBothSources() throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "权限组合演练.txt", BODY, "INTERNAL", reader);
        var applicant = login(reader);
        var reviewer = login(approver);
        var observer = login(auditor);
        String path = "/api/v1/files/" + file.id();
        var view = approve("VIEW");
        var download = approve("DOWNLOAD");
        for (String suffix : List.of("", "/preview", "/download")) {
            var response = http.perform(get(path + suffix).secure(true).header("Authorization", applicant.authorization()))
                    .andExpect(status().is(200)).andReturn().getResponse();
            var events = send(observer, get("/api/v1/audit-events").param("q", response.getHeader("X-Request-Id")), 200).get("items");
            assertThat(events.size()).isOne();
            var event = events.get(0);
            String expected = switch (suffix) {
                case "" -> "FILE_DETAIL";
                case "/preview" -> "FILE_PREVIEW";
                default -> "FILE_DOWNLOAD";
            };
            assertThat(event.path("action").asString()).isEqualTo(expected);
            assertThat(event.path("versionId").asString()).isEqualTo(file.versionId().toString());
            assertThat(event.path("viewAclId").asString()).isEqualTo(view.decision().grantId().toString());
            if (suffix.equals("/download")) assertThat(event.path("aclId").asString()).isEqualTo(download.decision().grantId().toString());
        }
        approvalService.revoke(call(owner), file.id(), view.decision().grantId());
        var denied = send(applicant, get(path), 403).get("details");
        assertThat(denied.path("requestOptions").toString()).isEqualTo("[[\"VIEW\"]]");
        assertThat(denied.path("downloadRestoresUntil").asString()).isEqualTo(EXPIRY.toString());
        send(applicant, get(path + "/download"), 403);
        send(applicant, post(path + "/access-requests").contentType("application/json")
                .content("{\"permissions\":[\"VIEW\",\"DOWNLOAD\"],\"reason\":\"合成验证\"}"), 409);
        var submitted = send(applicant, post(path + "/access-requests").contentType("application/json")
                .content("{\"permissions\":[\"VIEW\"],\"reason\":\"合成验证\"}"), 201);
        assertThat(send(applicant, get(path), 403).path("details").path("requestOptions").size()).isZero();
        assertThat(submitted.path("downloadRestoresUntil").asString()).isEqualTo(EXPIRY.toString());
        String decision = "/api/v1/access-requests/" + submitted.path("id").asString() + "/decisions";
        assertThat(send(reviewer, post(decision).contentType("application/json").content("{\"decision\":\"APPROVE\",\"expectedGrantPermissions\":[\"VIEW\"]}"), 409)
                .path("code").asString()).isEqualTo("DOWNLOAD_CONFIRMATION_REQUIRED");
        send(reviewer, post(decision).contentType("application/json")
                .content("{\"decision\":\"APPROVE\",\"expectedGrantPermissions\":[\"VIEW\"],\"confirmDownloadUntil\":\"" + EXPIRY + "\"}"), 200);
        assertThat(files.download(call(reader), file.id())).isEqualTo(BODY);
        when(clock.instant()).thenReturn(EXPIRY);
        send(applicant, get(path), 200);
        send(applicant, get(path + "/download"), 403);
    }

    /** 同一部门同名也要能区分，目录只返回必要的核对信息，不公开登录名和邮箱。 */
    @Test
    void directoryDistinguishesDuplicateNamesWithoutContactDetails() throws Exception {
        when(clock.instant()).thenReturn(START);
        var directory = send(login(approver), get("/api/v1/directory/users").param("q", "合成验收账号"), 200);
        assertThat(directory.size()).isGreaterThanOrEqualTo(2);
        var codes = new HashSet<String>();
        for (var item : directory) {
            assertThat(item.path("memberCode").asString()).startsWith("M");
            assertThat(codes.add(item.get("memberCode").asString())).isTrue();
            assertThat(item.has("email") || item.has("username")).isFalse();
        }
    }

    /** 手工给权只满足部分申请时仍待审批。批复只补缺失的下载，不延长早到期的查看。 */
    @Test
    void grantsMissingActionsAndWithdrawsOnlyOwnPendingRequests() throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "授权试用.txt", BODY, "INTERNAL", reader);
        String path = "/api/v1/files/" + file.id();
        var applicant = login(reader);
        var issuer = login(owner);
        var reviewer = login(approver);
        var apply = "{\"permissions\":[\"VIEW\",\"DOWNLOAD\"],\"reason\":\"合成协作\"}";
        var form = "{\"subjectType\":\"USER\",\"subjectId\":\"" + reader + "\",\"permissions\":[\"VIEW\"]";
        String requestPath = "/api/v1/access-requests/" + send(applicant, post(path + "/access-requests")
                .contentType("application/json").content(apply), 201).get("id").asString();
        send(issuer, post(requestPath + "/withdrawal"), 404);
        var withdrawn = send(applicant, post(requestPath + "/withdrawal"), 200);
        assertThat(withdrawn.get("status").asString()).isEqualTo("WITHDRAWN");
        assertThat(withdrawn.path("decidedBy").isNull()).isTrue();
        send(applicant, post(requestPath + "/withdrawal"), 409);
        send(reviewer, post(requestPath + "/decisions").contentType("application/json").content("{\"decision\":\"APPROVE\",\"expectedGrantPermissions\":[\"VIEW\",\"DOWNLOAD\"]}"), 409);
        requestPath = "/api/v1/access-requests/" + send(applicant, post(path + "/access-requests")
                .contentType("application/json").content(apply), 201).get("id").asString();
        send(issuer, post(path + "/acl").contentType("application/json").content(form + ",\"expiresAt\":null}"), 422);
        send(issuer, post(path + "/acl").contentType("application/json").content(form + ",\"inheritable\":true}"), 400);
        send(issuer, post(path + "/acl").contentType("application/json").content(form.replace("VIEW","MANAGE_ACL") + "}"), 400);
        send(applicant, post(path + "/acl").contentType("application/json").content(form + "}"), 403);
        var grant = send(issuer, post(path + "/acl").contentType("application/json")
                .content(form + ",\"expiresAt\":\"" + EXPIRY + "\"}"), 201);
        assertThat(grant.path("accessRequestId").isNull()).isTrue();
        assertThat(grant.path("grantedBy").path("id").asString()).isEqualTo(owner.toString());
        assertThat(grant.path("memberCode").asString()).startsWith("M");
        send(issuer, post(path + "/acl").contentType("application/json").content(form + "}"), 409);
        var partial = send(reviewer, get(requestPath), 200);
        assertThat(partial.path("status").asString()).isEqualTo("PENDING");
        assertThat(partial.path("coveredPermissions").get(0).asString()).isEqualTo("VIEW");
        send(reviewer, post(requestPath + "/decisions").contentType("application/json").content("{\"decision\":\"APPROVE\",\"expectedGrantPermissions\":[\"DOWNLOAD\"]}"), 200);
        assertThat(files.download(call(reader), file.id())).isEqualTo(BODY);
        when(clock.instant()).thenReturn(EXPIRY);
        send(applicant, get(path + "/download"), 403);
        send(issuer, post(path + "/acl").contentType("application/json").content(form + "}"), 409);
        var until = START.plusSeconds(7 * 86400);
        send(issuer, post(path + "/acl").contentType("application/json")
                .content(form + ",\"confirmDownloadUntil\":\"" + until + "\"}"), 201);
        assertThat(files.download(call(reader), file.id())).isEqualTo(BODY);
    }

    /** 完全覆盖时只关闭原单，无虚构的审批人。撤销手工授权不改变独立邀请。 */
    @Test
    void independentGrantClosesOriginalAndKeepsInvitationIndependent() throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "交付范围.txt", BODY, "INTERNAL", reader);
        var subject = login(reader);
        var issuer = login(owner);
        var invitation = invite("PREVIEW");
        invitation.redeem(subject);
        String path = "/api/v1/files/" + file.id();
        String request = send(subject, post(path + "/access-requests").contentType("application/json")
                .content("{\"permissions\":[\"VIEW\"],\"reason\":\"合成协作\"}"), 201).path("id").asString();
        var grant = send(issuer, post(path + "/acl").contentType("application/json")
                .content("{\"subjectType\":\"USER\",\"subjectId\":\"" + reader + "\",\"permissions\":[\"VIEW\"]}"), 201);
        var closed = send(subject, get("/api/v1/access-requests/" + request), 200);
        assertThat(closed.path("status").asString()).isEqualTo("CLOSED");
        assertThat(closed.path("decisionReason").asString()).isEqualTo("已另行授权");
        assertThat(closed.path("decidedBy").isNull()).isTrue();
        send(login(approver), post("/api/v1/access-requests/" + request + "/decisions").contentType("application/json")
                .content("{\"decision\":\"APPROVE\",\"expectedGrantPermissions\":[\"VIEW\",\"DOWNLOAD\"]}"), 409);
        var undo = path + "/acl/" + grant.path("id").asString();
        for (int i = 0; i < 2; i++) {
            http.perform(delete(undo).secure(true).header("Authorization", issuer.authorization())).andExpect(status().is(204));
        }
        send(subject, get(path + "/preview"), 403);
        verify(Route.SHARE_PREVIEW, subject, invitation, null, 200, null, null);
    }

    /** 重复请求复用运行中的任务，确证损坏时直接与邀请两路均停止交付，处置告警不能绕过复检。 */
    @Test
    void checksIntegrityQuarantinesAndRequiresExplicitRecheck() throws Exception {
        when(clock.instant()).thenReturn(START);
        fixtures.sql("INSERT INTO account_roles(account_id,role_id) VALUES (?,'SUPER_ADMIN')").param(approver.toString()).update();
        file = files.upload(call(owner), "校验样本.txt", BODY, "INTERNAL", reader);
        var issuer = login(owner);
        var subject = login(reader);
        var observer = login(auditor);
        var manager = login(approver);
        var invite = invite("DOWNLOAD");
        invite.redeem(subject);
        var path = "/api/v1/files/" + file.id();
        String start = path + "/integrity-checks";
        var quota = send(issuer, get("/api/v1/file-capabilities"), 200);
        assertThat(quota.path("usedBytes").asLong()).isEqualTo(BODY.length);
        assertThat(quota.path("remainingBytes").asLong()).isEqualTo(quota.path("quotaBytes").asLong() - BODY.length);
        send(subject, post(start), 403);
        send(manager, post(start), 403);
        String first = send(issuer, post(start), 202).path("id").asString();
        String taskPath = "/api/v1/integrity-checks/" + first;
        assertThat(send(issuer, post(start), 202).path("id").asString()).isEqualTo(first);
        assertThat(send(issuer, get(path), 200).path("latestCheckId").asString()).isEqualTo(first);
        send(subject, get(taskPath), 404);
        dispatcher.dispatch();
        var verified = send(observer, get(taskPath), 200);
        assertThat(verified.path("status").asString()).isEqualTo("VERIFIED");
        assertThat(verified.path("expectedSha256").asString()).isEqualTo(verified.path("actualSha256").asString());
        var object = storedObject();
        byte[] original = Files.readAllBytes(object);
        byte[] broken = original.clone();
        broken[0] ^= 1;
        Files.write(object, broken);
        String second = send(issuer, post(start), 202).path("id").asString();
        assertThat(send(issuer, get(path), 200).path("integrityStatus").asString()).isEqualTo("VERIFIED");
        dispatcher.dispatch();
        var failed = send(issuer, get("/api/v1/integrity-checks/" + second), 200);
        assertThat(failed.path("status").asString()).isEqualTo("FAILED");
        var repeated = integrity.submit(call(owner), file.id());
        integrity.process(repeated.id());
        String list = "/api/v1/security-alerts";
        send(issuer, get(list), 403);
        var alerts = send(observer, get(list).param("fileId", file.id().toString()), 200);
        assertThat(alerts.path("total").asInt()).isOne();
        assertThat(alerts.path("items").get(0).path("occurrences").asInt()).isEqualTo(2);
        String alert = list + "/" + failed.path("alertId").asString();
        String body = "{\"revision\":2,\"status\":\"RESOLVED\",\"resolution\":\"已核对合成备份\"}";
        send(observer, patch(alert).contentType("application/json").content(body), 403);
        send(manager, patch(alert).contentType("application/json").content(body.replace("2","1")), 409);
        send(manager, patch(alert).contentType("application/json").content(body), 200);
        send(manager, patch(alert).contentType("application/json").content(body.replace("2","3")), 409);
        assertThat(send(observer, get(alert), 200).path("handledBy").asString()).isEqualTo(approver.toString());
        Files.write(object, original);
        send(issuer, get(path + "/preview"), 503);
        verify(Route.SHARE_DOWNLOAD, subject, invite, null, 503, "FILE_INTEGRITY_FAILED", "FILE_INTEGRITY_FAILED");
        send(issuer, post(start), 202);
        dispatcher.dispatch();
        assertThat(files.download(call(owner), file.id())).isEqualTo(BODY);
        verify(Route.SHARE_DOWNLOAD, subject, invite, null, 200, null, null);
        var events = send(observer, get("/api/v1/audit-events").param("q", second), 200);
        assertThat(events.path("total").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(events.toString()).doesNotContain("已核对合成备份", MARKER);
    }

    /** 故障测试只定位当前测试生成的私有密文。 */
    private Path storedObject() {
        return directory.resolve("objects").resolve(db.sql("SELECT storage_key FROM file_versions WHERE id=?")
                .param(file.versionId().toString()).query(String.class).single());
    }

    /** 缺失、暂时不可读和队列超时不能被记成内容损坏。重试使用持久化截止时刻。 */
    @Test
    void separatesMissingTemporaryAndTimedOutChecks() throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "暂不可读.txt", BODY, "INTERNAL", reader);
        var object = storedObject();
        Files.delete(object);
        var missing = integrity.submit(call(owner), file.id());
        dispatcher.dispatch();
        assertThat(integrity.check(call(owner), missing.id()).reasonCode()).isEqualTo("FILE_CONTENT_MISSING");
        Files.createDirectory(object);
        var pending = integrity.submit(call(owner), file.id());
        dispatcher.dispatch();
        dispatcher.dispatch();
        assertThat(integrity.check(call(owner), pending.id()).attempts()).isOne();
        for (int seconds : List.of(2,10)) {
            when(clock.instant()).thenReturn(START.plusSeconds(seconds));
            dispatcher.dispatch();
        }
        var result = integrity.check(call(owner), pending.id());
        assertThat(result.attempts()).isEqualTo(3);
        assertThat(result.status()).isEqualTo("UNAVAILABLE");
        assertThat(result.reasonCode()).isEqualTo("FILE_CONTENT_UNREADABLE");
        var timeout = integrity.submit(call(owner), file.id());
        when(clock.instant()).thenReturn(START.plusSeconds(86412));
        dispatcher.dispatch();
        assertThat(integrity.check(call(owner), timeout.id()).reasonCode()).isEqualTo("CHECK_TIMED_OUT");
        assertThat(files.file(call(owner), file.id()).integrityStatus()).isEqualTo("VERIFIED");
        Files.delete(object);
    }

    /** 目录名和路径仅本人可见。同名、循环、改扩展名均在服务端拒绝，直接授权不随目录扩散。 */
    @Test
    void managesPersonalFoldersWithoutLeakingParentsOrNeighboringFiles() throws Exception {
        when(clock.instant()).thenReturn(START);
        var issuer = login(owner);
        var subject = login(reader);
        String create = "/api/v1/folders";
        String list = "/api/v1/files";
        String root = "{\"name\":\"合成空间\",\"securityLevel\":\"INTERNAL\"}";
        String folder = send(issuer, post(create).contentType("application/json").content(root), 201).path("id").asString();
        send(issuer, post(create).contentType("application/json").content(root), 409);
        send(subject, post(create).contentType("application/json").content(root), 201);
        String child = send(issuer, post(create).contentType("application/json").content(
                "{\"name\":\"子目录\",\"parentId\":\"" + folder + "\",\"securityLevel\":\"INTERNAL\"}"), 201).path("id").asString();
        assertThat(send(issuer, get(create + "/" + child + "/path"), 200).size()).isEqualTo(2);
        send(subject, get(create + "/" + child + "/path"), 404);
        assertThat(send(issuer, get(list).param("scope","PERSONAL"), 200).path("total").asInt()).isOne();
        send(issuer, patch(list + "/" + folder).contentType("application/json").content("{\"parentId\":\"" + child + "\"}"), 409);
        send(issuer, patch(list + "/" + child).contentType("application/json").content("{\"parentId\":\"" + child + "\"}"), 409);
        var saved = send(issuer, multipart(list).file(new MockMultipartFile("file","合成.txt","text/plain",BODY))
                .param("parentId",child).param("securityLevel","INTERNAL"), 201);
        String item = list + "/" + saved.path("id").asString();
        assertThat(saved.path("parentId").asString()).isEqualTo(child);
        send(subject, multipart(list).file(new MockMultipartFile("file","合成.txt","text/plain",BODY))
                .param("parentId",child).param("securityLevel","INTERNAL"), 404);
        send(subject, patch(item).contentType("application/json").content("{\"name\":\"误改.txt\"}"), 404);
        send(issuer, patch(item).contentType("application/json").content("{\"name\":\"伪装.pdf\"}"), 422);
        send(issuer, patch(item).contentType("application/json").content("{\"parentId\":\"\"}"), 400);
        var rename = send(issuer, patch(item).contentType("application/json").content("{\"name\":\"协作.txt\"}"), 200);
        assertThat(rename.path("parentId").asString()).isEqualTo(child);
        send(issuer, post(item + "/acl").contentType("application/json").content(
                "{\"subjectType\":\"USER\",\"subjectId\":\"" + reader + "\",\"permissions\":[\"VIEW\"]}"), 201);
        assertThat(send(subject, get(item), 200).path("parentId").isNull()).isTrue();
        send(subject, get(list).param("parentId",child), 404);
        when(clock.instant()).thenReturn(START.plusSeconds(1));
        var moved = send(issuer, patch(item).contentType("application/json").content("{\"parentId\":null}"), 200);
        assertThat(moved.path("parentId").isNull()).isTrue();
        send(issuer, patch(item).contentType("application/json").content(
                "{\"name\":\"过期尝试.txt\",\"expectedUpdatedAt\":\"" + START + "\"}"), 409);
        assertThat(send(subject, get(item), 200).path("name").asString()).isEqualTo("协作.txt");
    }

    /** 成员只可读取自己的收藏和最近正文记录，撤权后重新过滤数据和总数。 */
    @Test
    void recentAndFavoritesRecheckAccessOnEveryPage() throws Exception {
        when(clock.instant()).thenReturn(START);
        var issuer = login(owner);
        var subject = login(reader);
        file = files.upload(call(owner), "快捷入口.txt", BODY, "INTERNAL", reader);
        var grant = approve("VIEW");
        String list = "/api/v1/files";
        String item = list + "/" + file.id();
        send(subject, get(item), 200);
        send(subject, get(item + "/download"), 403);
        for (int i = 0; i < 2; i++) {
            http.perform(put(item + "/favorite").secure(true).header("Authorization", subject.authorization())
                    .contentType("application/json").content("{\"favorite\":true}")).andExpect(status().is(204));
        }
        assertThat(send(subject, get(list).param("scope","RECENT"), 200).path("total").asInt()).isZero();
        assertThat(send(subject, get(list).param("scope","FAVORITES"), 200).path("total").asInt()).isOne();
        assertThat(send(issuer, get(list).param("scope","FAVORITES"), 200).path("total").asInt()).isZero();
        files.readContent(call(reader), file.id(), false);
        var recent = send(subject, get(list).param("scope","RECENT").param("sort","ACCESSED_DESC"), 200);
        assertThat(recent.path("items").get(0).path("favorite").asBoolean()).isTrue();
        assertThat(recent.path("items").get(0).path("lastAccessedAt").asString()).isEqualTo(START.toString());
        approvalService.revoke(call(owner), file.id(), grant.decision().grantId());
        for (String scope : List.of("FAVORITES","RECENT")) {
            var hidden = send(subject, get(list).param("scope",scope), 200);
            assertThat(hidden.path("total").asInt()).isZero();
            assertThat(hidden.toString()).doesNotContain("快捷入口");
        }
    }

    /** 两次换版后历史仍可按权限查验。旧邀请、凭证、待审单、校验任务均不能指向新内容。 */
    @Test
    void versionsKeepDirectRightsButRetireInvitationsAndPendingWork() throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "交付.txt", BODY, "INTERNAL", reader);
        String path = "/api/v1/files/" + file.id();
        String history = path + "/versions";
        var issuer = login(owner);
        var subject = login(reader);
        var old = invite("DOWNLOAD");
        old.redeem(subject);
        var waiting = integrity.submit(call(owner), file.id());
        send(subject, get(history), 403);
        approve("VIEW");
        send(subject, get(history + "/" + file.versionId() + "/download"), 403);
        var pending = accessRequests.request(call(reader), file.id(), false, true, "申请交付");
        byte[] next = "合成第二版".getBytes(StandardCharsets.UTF_8);
        send(subject, multipart(history).file(new MockMultipartFile("file", "更新.txt", "text/plain", next))
                .param("expectedCurrentVersionId", file.versionId().toString()), 404);
        var created = send(issuer, multipart(history).file(new MockMultipartFile("file", "更新.txt", "text/plain", next))
                .param("expectedCurrentVersionId", file.versionId().toString()).param("note","调整版式"), 201);
        var second = created.path("id").asString();
        assertThat(created.path("number").asInt()).isEqualTo(2);
        send(issuer, multipart(history).file(new MockMultipartFile("file", "更新.txt", "text/plain", next))
                .param("expectedCurrentVersionId",file.versionId().toString()),409);
        assertThat(send(subject, get(path), 200).path("currentVersionId").asString()).isEqualTo(second);
        assertThat(send(subject, get(history), 200).size()).isEqualTo(2);
        assertThat(accessRequests.detail(call(reader), pending).status()).isEqualTo("CLOSED");
        dispatcher.dispatch();
        assertThat(integrity.check(call(owner), waiting.id()).status()).isEqualTo("SUPERSEDED");
        verify(Route.SHARE_DOWNLOAD, subject, old, null, 410, "SHARE_UNAVAILABLE", "VERSION_CHANGED");
        var grant = approve("DOWNLOAD");
        assertThat(files.download(call(reader), file.id())).isEqualTo(next);
        var response = http.perform(get(history + "/" + file.versionId() + "/download").secure(true)
                .header("Authorization",subject.authorization())).andExpect(status().is(200)).andReturn().getResponse();
        assertThat(response.getContentAsByteArray()).isEqualTo(BODY);
        var audit = send(login(auditor), get("/api/v1/audit-events").param("q",response.getHeader("X-Request-Id")),200);
        assertThat(audit.path("items").get(0).path("versionId").asString()).isEqualTo(file.versionId().toString());
        send(subject, get(history + "/" + UUID.randomUUID() + "/download"), 404);
        String restoring = history + "/" + file.versionId() + "/restorations";
        String input = "{\"expectedCurrentVersionId\":\"" + second + "\"}";
        send(subject, post(restoring).contentType("application/json").content(input), 404);
        var restored = send(issuer, post(restoring).contentType("application/json").content(input), 201);
        assertThat(restored.path("number").asInt()).isEqualTo(3);
        assertThat(restored.path("restoreFromId").asString()).isEqualTo(file.versionId().toString());
        assertThat(restored.path("id").asString()).isNotIn(file.versionId().toString(), second);
        assertThat(files.download(call(reader), file.id())).isEqualTo(BODY);
        assertThat(files.usedBytes(call(owner))).isEqualTo(2L * BODY.length + next.length);
        approvalService.revoke(call(owner), file.id(), grant.decision().grantId());
        send(subject, get(history + "/" + second + "/download"),403);
        verify(Route.SHARE_DOWNLOAD, subject, old, null, 410, "SHARE_UNAVAILABLE", "VERSION_CHANGED");
    }

    /** 回收时撤销授权和申请资格。目录已失效或名称冲突都必须显式选择其他位置或名称。 */
    @Test
    void trashRestoresOnlyTheObjectWithoutReopeningAccess() throws Exception {
        when(clock.instant()).thenReturn(START);
        var issuer = login(owner);
        var subject = login(reader);
        var folder = send(issuer, post("/api/v1/folders").contentType("application/json")
                .content("{\"name\":\"临时空间\",\"securityLevel\":\"INTERNAL\"}"), 201).path("id").asString();
        file = files.upload(call(owner), "备份.txt", BODY, "INTERNAL", reader, null, UUID.fromString(folder));
        String item = "/api/v1/files/" + file.id();
        String restore = "/api/v1/trash/" + file.id() + "/restorations";
        String parent = "/api/v1/files/" + folder;
        var invite = invite("DOWNLOAD");
        invite.redeem(subject);
        approve("VIEW");
        send(subject, get(item), 200);
        var pending = accessRequests.request(call(reader), file.id(), false, true, "计划使用");
        send(issuer, delete(parent),409);
        send(subject, delete(item),404);
        for (int i = 0; i < 2; i++) {
            http.perform(delete(item).secure(true).header("Authorization",issuer.authorization())).andExpect(status().is(204));
        }
        assertThat(accessRequests.detail(call(reader), pending).status()).isEqualTo("CLOSED");
        verify(Route.SHARE_DOWNLOAD, subject, invite, null, 410, "SHARE_UNAVAILABLE","FILE_TRASHED");
        send(subject, get(item),404);
        send(issuer, get(item + "/versions"),404);
        assertThat(send(subject,get("/api/v1/trash"),200).path("total").asInt()).isZero();
        var trash = send(issuer,get("/api/v1/trash").param("q","备份"),200).path("items").get(0);
        assertThat(trash.path("originalPath").asString()).contains("临时空间");
        assertThat(trash.path("purgeAt").isNull()).isTrue();
        http.perform(delete(parent).secure(true).header("Authorization",issuer.authorization())).andExpect(status().is(204));
        send(subject,post(restore).contentType("application/json").content("{}"),404);
        send(issuer,post(restore).contentType("application/json").content("{}"),409);
        files.upload(call(owner),"备份.txt",BODY,"INTERNAL",null);
        send(issuer,post(restore).contentType("application/json").content("{\"parentId\":null}"),409);
        var saved = send(issuer,post(restore).contentType("application/json")
                .content("{\"name\":\"已恢复.txt\",\"parentId\":null}"),200);
        assertThat(saved.path("requestApplicantId").isNull()).isTrue();
        assertThat(files.download(call(owner), file.id())).isEqualTo(BODY);
        send(issuer, get(item).param("fromKnowledge","true").param("expectedVersionId",file.versionId().toString()),404);
        send(subject,get(item),404);
        send(subject,get(item + "/download"),404);
        verify(Route.SHARE_DOWNLOAD,subject,invite,null,410,"SHARE_UNAVAILABLE","FILE_TRASHED");
        assertThat(approvalService.acl(call(owner),file.id()).getFirst().status()).isEqualTo("REVOKED");
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE target_id=? AND action='FILE_TRASHED' AND outcome='SUCCESS'")
                .param(file.id().toString()).query(Integer.class).single()).isOne();
    }

    /** 确认依据来自页面读取的待补动作。无论先前授权消失还是新增，都不能自动改按最新范围批准。 */
    @ParameterizedTest
    @ValueSource(strings = {"EXPIRED", "REVOKED", "NEW_GRANT"})
    void approvalReconfirmsChangedScope(String change) throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "合成审批范围.txt", BODY, "INTERNAL", reader);
        UUID id = accessRequests.request(call(reader), file.id(), true, true, "核对并领取合成材料");
        var reviewer = login(approver);
        String path = "/api/v1/access-requests/" + id;
        boolean added = "NEW_GRANT".equals(change);
        var existing = added ? null : approvalService.grant(call(owner), file.id(), reader, false, EXPIRY, null);
        JsonNode old = send(reviewer, get(path), 200).path("proposedPermissions");
        assertThat(old.toString()).isEqualTo(added ? "[\"VIEW\",\"DOWNLOAD\"]" : "[\"DOWNLOAD\"]");
        if (added) approvalService.grant(call(owner), file.id(), reader, false, EXPIRY, null);
        else if ("EXPIRED".equals(change)) when(clock.instant()).thenReturn(EXPIRY);
        else approvalService.revoke(call(owner), file.id(), existing.id());

        String decision = path + "/decisions";
        String input = "{\"decision\":\"APPROVE\",\"expectedGrantPermissions\":%s}";
        var denied = send(reviewer, post(decision).contentType("application/json").content(input.formatted(old)), 409);
        assertThat(denied.path("code").asString()).isEqualTo("GRANT_SCOPE_CHANGED");
        var updated = send(reviewer, get(path), 200);
        assertThat(updated.path("status").asString()).isEqualTo("PENDING");
        var actual = added ? "[\"DOWNLOAD\"]" : "[\"VIEW\",\"DOWNLOAD\"]";
        assertThat(updated.path("proposedPermissions").toString()).isEqualTo(actual);
        assertThat(db.sql("SELECT COUNT(*) FROM file_acl WHERE source_access_request_id=?")
                .param(id.toString()).query(Integer.class).single()).isZero();
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE target_id=? AND action='ACCESS_REQUEST_APPROVED' AND outcome='SUCCESS'")
                .param(file.id().toString()).query(Integer.class).single()).isZero();

        // 重读后人工确认，允许相同动作集合的不同顺序。撤权后原回执仍应反映本笔确切的增量。
        var receipt = send(reviewer, post(decision).contentType("application/json")
                .content(input.formatted(added ? actual : "[\"DOWNLOAD\",\"VIEW\"]")), 200);
        assertThat(receipt.path("permissions").size()).isEqualTo(2);
        assertThat(receipt.path("grantedPermissions").toString()).isEqualTo(actual);
        assertThat(receipt.path("proposedPermissions").isEmpty()).isTrue();
        approvalService.revoke(call(owner), file.id(), UUID.fromString(receipt.path("aclId").asString()));
        var history = send(reviewer, get(path), 200);
        assertThat(history.path("grantedPermissions").toString()).isEqualTo(actual);
        assertThat(history.path("grantStatus").asString()).isEqualTo("REVOKED");
    }

    /** 旧页面和格式错误的确认值不能授权，驳回仍只需有效理由。 */
    @Test
    void approvalRequiresExplicitValidScopeButRejectionDoesNot() throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "合成审批确认.txt", BODY, "INTERNAL", reader);
        UUID id = accessRequests.request(call(reader), file.id(), true, false, "核对材料");
        String path = "/api/v1/access-requests/" + id + "/decisions";
        var reviewer = login(approver);
        send(reviewer, post(path).contentType("application/json").content("{\"decision\":\"APPROVE\"}"), 400);
        for (var value : List.of("null", "[]", "\"VIEW\"", "[\"VIEW\",\"VIEW\"]", "[\"EDIT\"]")) {
            send(reviewer, post(path).contentType("application/json")
                    .content("{\"decision\":\"APPROVE\",\"expectedGrantPermissions\":" + value + "}"), 400);
        }
        var receipt = send(reviewer, post(path).contentType("application/json")
                .content("{\"decision\":\"REJECT\",\"reason\":\"材料不全\"}"), 200);
        assertThat(receipt.path("status").asString()).isEqualTo("REJECTED");
        assertThat(receipt.path("grantedPermissions").isEmpty()).isTrue();
    }

    /** 旧版本与缺字段均不能创建，重试只能使用内部业务编号核对本人结果。 */
    @Test
    void shareConfirmationAndReceiptUseOnlyOwnOperation() throws Exception {
        when(clock.instant()).thenReturn(START);
        file = files.upload(call(owner), "合成分享确认.txt", BODY, "INTERNAL", reader);
        var creator = login(owner);
        var other = login(reader);
        String path = "/api/v1/shares";
        String operation = UUID.randomUUID().toString();
        var fields = new java.util.HashMap<String, Object>();
        fields.put("fileId", file.id());
        fields.put("inviteeIds", List.of(reader));
        fields.put("permission", "PREVIEW");
        fields.put("audience", "INVITED");
        fields.put("expiresAt", EXPIRY.toString());
        fields.put("operationId", operation);
        send(creator, post(path).contentType("application/json").content(json.writeValueAsBytes(fields)), 400);
        fields.remove("operationId");
        fields.put("expectedCurrentVersionId", UUID.randomUUID());
        send(creator, post(path).contentType("application/json").content(json.writeValueAsBytes(fields)), 400);
        fields.put("operationId", operation);
        byte[] stale = json.writeValueAsBytes(fields);
        send(other, post(path).contentType("application/json").content(stale), 403);
        assertThat(send(creator, post(path).contentType("application/json").content(stale), 409)
                .path("code").asString()).isEqualTo("VERSION_CHANGED");
        assertThat(db.sql("SELECT COUNT(*) FROM file_shares WHERE file_id=?")
                .param(file.id().toString()).query(Integer.class).single()).isZero();
        fields.put("expectedCurrentVersionId", file.versionId());
        byte[] confirmed = json.writeValueAsBytes(fields);
        var created = send(creator, post(path).contentType("application/json").content(confirmed), 201);
        assertThat(created.has("url")).isTrue();
        var duplicate = send(creator, post(path).contentType("application/json").content(confirmed), 409);
        assertThat(duplicate.path("code").asString()).isEqualTo("SHARE_ALREADY_CREATED");
        assertThat(duplicate.at("/details/shareId").asString()).isEqualTo(created.path("id").asString());
        var mine = send(creator, get(path).param("operationId", operation), 200);
        assertThat(mine.path("total").asInt()).isOne();
        assertThat(mine.at("/items/0/id").asString()).isEqualTo(created.path("id").asString());
        assertThat(mine.at("/items/0").has("url") || duplicate.has("url")).isFalse();
        assertThat(send(other, get(path).param("operationId", operation), 200).path("total").asInt()).isZero();
        send(creator, get(path).param("operationId", ""), 400);
        assertThat(db.sql("SELECT COUNT(*) FROM audit_events WHERE target_id=? AND action='SHARE_CREATED' AND outcome='SUCCESS'")
                .param(file.id().toString()).query(Integer.class).single()).isOne();
    }

    /** 以当前合成身份发起请求，仅读取 JSON 响应，避免输出携带认证信息的请求对象。 */
    private JsonNode send(Client client, AbstractMockHttpServletRequestBuilder<?> request, int expected) throws Exception {
        var response = http.perform(request.secure(true).header("Authorization", client.authorization()))
                .andExpect(status().is(expected)).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray());
    }

    private static RequestContext call(UUID account) {
        return new RequestContext(account, UUID.randomUUID(), IP);
    }

    /** 从真实会话服务取得签名身份，仅在内存中交给请求构造器。验证码另有登录接口测试。 */
    private Client login(UUID account) {
        var issued = sessions.login(null, account + "@example.invalid", password, false, UUID.randomUUID(), IP);
        return new Client(account, "Bearer " + issued.body().accessToken());
    }

    /** 把测试身份与本次会话绑定，审计断言只对照账号编号。 */
    private record Client(
            UUID account,         // 测试账号 ID
            String authorization  // 仅在请求中传递的认证头内容
    ) {
        @Override public String toString() { return "合成会话"; }
    }

    /** 对照审批结果和后续请求中的权限。 */
    private record Grant(
            Decision decision, // 批准申请得到的授权和期限
            String permission  // 当前用例关注的文件动作
    ) {}

    /** 将申请提交和审批串起来，供后续用例按授权编号验证撤权行为。 */
    private Grant approve(String permission) {
        UUID request = accessRequests.request(call(reader), file.id(), "VIEW".equals(permission), "DOWNLOAD".equals(permission), "合成访问申请");
        return new Grant(approvalService.decide(call(approver), request, true, EXPIRY, null, null, Set.of(permission)), permission);
    }

    /** 按指定动作创建仅供本轮测试领取的收件人分享。 */
    private Invitation invite(String permission) {
        return new Invitation(shares.create(call(owner), new ShareService.Input(file.id(), "INVITED",
                List.of(reader), permission, EXPIRY, null, true, null, files.file(call(owner), file.id()).currentVersionId(), UUID.randomUUID())));
    }

    /** 分享链接、访问票据只用于业务调用，断言和审计关联都使用内部编号。 */
    private class Invitation {
        final UUID id;
        final String link;
        final Instant expiresAt;
        final List<String> permissions;
        String ticket;

        Invitation(ShareService.Created created) {
            id = created.share().id();
            link = created.linkToken();
            expiresAt = created.share().expiresAt();
            permissions = "DOWNLOAD".equals(created.share().permission()) ? List.of("VIEW", "DOWNLOAD") : List.of("VIEW");
        }

        void redeem(Client recipient) {
            UUID session = sessions.identity(recipient.authorization(), false).session();
            ticket = shares.redeem(call(recipient.account()), session, link, null).accessTicket();
        }
    }

    /** 对每次请求单独检查返回类型、正文和追踪号；拒绝时验证错误信封及正文标记，排除原件和预览交付。 */
    private void verify(Route route, Client client, Invitation invitation, Grant grant,
                        int expected, String code, String reason) throws Exception {
        var request = get("/api/v1" + route.path.replace("{version}", file.versionId().toString()), invitation == null ? file.id() : invitation.link).secure(true);
        if (client != null) request.header("Authorization", client.authorization());
        if (invitation != null && invitation.ticket != null) request.header("X-Share-Ticket", invitation.ticket);
        var response = http.perform(request).andExpect(status().is(expected)).andReturn().getResponse();
        String trace = response.getHeader("X-Request-Id");
        assertThat(trace).isNotBlank();
        assertThat(traces.add(trace)).as("每次读取应有独立追踪号").isTrue();
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        if (expected == 200) {
            verifyPayload(route, response);
            allowed.add(route);
            successes++;
        } else {
            assertThat(response.getContentType()).startsWith("application/json");
            assertThat(response.getHeader("Content-Disposition")).isNull();
            byte[] bytes = response.getContentAsByteArray();
            String text = new String(bytes, StandardCharsets.UTF_8);
            assertThat(text.contains(MARKER) || text.contains(Base64.getEncoder().encodeToString(BODY))).isFalse();
            var error = json.readTree(bytes);
            assertThat(error.propertyNames()).containsExactlyInAnyOrder("code", "message", "details", "requestId");
            assertThat(error.get("details").isObject()).isTrue();
            assertThat(error.get("details").propertyNames()).isSubsetOf("reasonCode", "requestablePermissions", "status",
                    "requestOptions", "downloadRestoresUntil", "previewAvailable");
            assertThat(error.get("code").asString()).isEqualTo(code);
            assertThat(error.get("requestId").asString()).isEqualTo(trace);
            if (client != null) denied.add(route);
        }
        if (client == null) return;
        verifyAudit(trace, route, client, invitation, grant, expected, reason);
        audited++;
    }

    /** 同一追踪号必须恰好有一个可关联的正文事件。成功的分享读取允许原因为空，拒绝原因逐例匹配。 */
    private void verifyAudit(String trace, Route route, Client client, Invitation invitation, Grant grant,
                             int expected, String reason) throws Exception {
        var event = db.sql("""
                SELECT category, action, outcome, actor_id, subject_id, target_id, reason_code, share_id,
                       access_request_id, acl_id, source_ip, occurred_at, expires_at, permissions
                FROM audit_events WHERE request_id = ?
                """).param(trace).query().singleRow();
        // 明确区分授权本身允许的动作与本次实际请求动作，例如仅预览的邀请被拒下载时仍只记录 VIEW。
        // 受邀凭证通常短于邀请本身。这里核对业务事件的邀请截止时间，不能替换为当前凭证有效期。
        Instant deadline = invitation != null ? invitation.expiresAt : grant == null ? null : grant.decision().expiresAt();
        var permissions = invitation != null ? invitation.permissions : grant == null ? List.of() : List.of(grant.permission());
        assertThat(json.readTree((String) event.get("permissions"))).isEqualTo(json.valueToTree(permissions));
        assertThat(event).containsEntry("category", invitation == null ? "FILE" : "SHARE")
                .containsEntry("action", route.name()).containsEntry("outcome", expected == 200 ? "SUCCESS" : expected >= 500 ? "FAILURE" : "DENIED")
                .containsEntry("actor_id", client.account().toString()).containsEntry("subject_id", client.account().toString())
                .containsEntry("target_id", file.id().toString()).containsEntry("reason_code", reason)
                .containsEntry("share_id", invitation == null ? null : invitation.id.toString())
                .containsEntry("access_request_id", grant == null ? null : grant.decision().requestId().toString())
                .containsEntry("acl_id", grant == null ? null : grant.decision().grantId().toString())
                .containsEntry("source_ip", IP)
                .containsEntry("occurred_at", LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .containsEntry("expires_at", deadline == null ? null : LocalDateTime.ofInstant(deadline, ZoneOffset.UTC));
    }

    private void verifyPayload(Route route, MockHttpServletResponse response) throws Exception {
        assertThat(response.getContentType()).startsWith(route.mediaType);
        boolean download = route == Route.FILE_DOWNLOAD || route == Route.FILE_VERSION_DOWNLOAD || route == Route.SHARE_DOWNLOAD;
        assertThat(response.getHeader("Content-Disposition")).startsWith(download ? "attachment" : "inline");
        byte[] bytes = response.getContentAsByteArray();
        if (route == Route.SHARE_PREVIEW) {
            assertThat(ImageIO.read(new ByteArrayInputStream(bytes))).isNotNull();
            assertThat(new String(bytes, StandardCharsets.ISO_8859_1)).doesNotContain(MARKER);
        } else {
            assertThat(bytes).containsExactly(BODY);
        }
    }

    /** 仅对本次合成版本独立复核密文、认证标签、关联数据与摘要，不据此推断其他字段或备份的加密范围。 */
    private void verifyEncryptedObject() throws Exception {
        var version = db.sql("""
                SELECT storage_key, cipher_nonce, sha256, size_bytes FROM file_versions WHERE id = ? AND file_id = ?
                """).params(file.versionId().toString(), file.id().toString()).query().singleRow();
        String key = (String) version.get("storage_key");
        byte[] ciphertext = Files.readAllBytes(directory.resolve("objects").resolve(UUID.fromString(key).toString()));
        assertThat(ciphertext).hasSize(BODY.length + 16);
        assertThat(new String(ciphertext, StandardCharsets.ISO_8859_1)).doesNotContain(MARKER);
        byte[] nonce = (byte[]) version.get("cipher_nonce");
        assertThat(nonce).hasSize(12);
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(FILE_KEY, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(key.getBytes(StandardCharsets.US_ASCII));
        assertThat(cipher.doFinal(ciphertext)).containsExactly(BODY);
        assertThat(version.get("size_bytes")).isEqualTo((long) BODY.length);
        assertThat((byte[]) version.get("sha256")).containsExactly(MessageDigest.getInstance("SHA-256").digest(BODY));
    }
}
