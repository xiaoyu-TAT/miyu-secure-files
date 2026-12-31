package com.miyu.backend.security;

import com.miyu.backend.config.LocalDemoAccounts;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.service.AccessRequestService;
import com.miyu.backend.service.ApprovalService;
import com.miyu.backend.service.FileService;
import com.miyu.backend.service.ShareService;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-02 只由 local/security_check.py 在一次性环境显式执行。真实 Tomcat 和证书均限定本机，
 * 不依赖 8443 或系统信任库。服务层建立合成夹具，五个正文入口均经 HTTPS 和正常身份拦截。
 * 密码、链接和领取票据不得进入断言消息，明文检查只使用无效占位符且永不携带凭据。
 */
@EnabledIfEnvironmentVariable(named = "MIYU_ISOLATED_HTTPS", matches = "true")
@ActiveProfiles({"mysql", "https"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"miyu.https.demo=true", "miyu.classification.local-enabled=true"})
class SecurityTransportDrill {
    private static final String IP = "127.0.0.1";
    private static final byte[] BODY = "合成传输复核正文".getBytes(StandardCharsets.UTF_8);
    @LocalServerPort int port;
    @Autowired Environment env;
    @Autowired LocalSessions sessions;
    @Autowired FileService files;
    @Autowired private AccessRequestService accessRequests;
    @Autowired private ApprovalService approvalService;
    @Autowired ShareService shares;
    @Autowired JdbcClient db;
    @Autowired ObjectMapper json;

    /** 只信任本轮新建 CA。客户端保留主机名检查和默认 TLS 协商，禁止跟随重定向。 */
    private HttpClient client() throws Exception {
        var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        try (var certificate = Files.newInputStream(Path.of(env.getRequiredProperty("MIYU_HTTPS_DIRECTORY"), "ca.pem"))) {
            store.setCertificateEntry("local", CertificateFactory.getInstance("X.509").generateCertificate(certificate));
        }
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        var tls = SSLContext.getInstance("TLS");
        tls.init(null, trust.getTrustManagers(), null);
        return HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    private String login(String account, String role) {
        String password = env.getRequiredProperty("MIYU_DEMO_" + role);
        return "Bearer " + sessions.login(account, null, password, false, UUID.randomUUID(), IP).body().accessToken();
    }

    private static RequestContext call(LocalSessions.Identity user) {
        return new RequestContext(user.account(), UUID.randomUUID(), IP);
    }

    /** 用本次签发的证书访问本机服务，对照正常交付和明文请求的拒绝结果。 */
    @Test
    void deliversOnlyThroughTrustedHttps() throws Exception {
        String ownerHeader = login("jw", "OWNER"), readerHeader = login("js", "APPLICANT");
        var owner = sessions.identity(ownerHeader, false);
        var reader = sessions.identity(readerHeader, false);
        var file = files.upload(call(owner), "合成传输.txt", BODY, "INTERNAL", reader.account());
        var invite = shares.create(call(owner), new ShareService.Input(file.id(), "INVITED", List.of(reader.account()),
                "DOWNLOAD", Instant.now().plusSeconds(600), null, true, null, file.versionId(), UUID.randomUUID()));
        String ticket = shares.redeem(call(reader), reader.session(), invite.linkToken(), null).accessTicket();
        try (var client = client()) {
            for (String action : List.of("preview", "download")) {
                verifyDelivery(client, "/files/" + file.id() + "/" + action, ownerHeader, null, false);
                verifyDelivery(client, "/public/shares/" + invite.linkToken() + "/" + action,
                        readerHeader, ticket, action.equals("preview"));
                verifyPlainRejection(client, "/files/" + UUID.randomUUID() + "/" + action);
                verifyPlainRejection(client, "/public/shares/synthetic-placeholder/" + action);
            }
            verifyDelivery(client, "/files/" + file.id() + "/versions/" + file.versionId() + "/download",
                    ownerHeader, null, false);
            verifyPlainRejection(client, "/files/" + UUID.randomUUID() + "/versions/" + UUID.randomUUID() + "/download");
        }
    }

    private HttpRequest.Builder request(String protocol, String path) {
        return HttpRequest.newBuilder(URI.create(protocol + "://" + IP + ":" + port + "/api/v1" + path))
                .timeout(Duration.ofSeconds(10));
    }

    /** 通过真实请求逐次核对同一个下载动作。权限改变在业务层完成，未自动提交验证码。 */
    @Test
    void matchesDownloadResultsToBusinessAuditAcrossRevocation() throws Exception {
        var owner = sessions.identity(login("jw", "OWNER"), false);
        var admin = sessions.identity(login("sp", "ADMIN"), false);
        String auth = login("js", "APPLICANT");
        var reader = sessions.identity(auth, false);
        var file = files.upload(call(owner), "合成授权.txt", BODY, "INTERNAL", reader.account());
        try (var client = client()) {
            checkDownload(client, file.id(), null, 401, "UNAUTHENTICATED");
            checkDownload(client, file.id(), auth, 403, "ACCESS_REQUESTABLE");
            checkDownload(client, file.id(), file.versionId(), null, 401, "UNAUTHENTICATED");
            checkDownload(client, file.id(), file.versionId(), auth, 403, "ACCESS_REQUESTABLE");
            UUID id = accessRequests.request(call(reader), file.id(), true, true, "合成复验");
            var grant = approvalService.decide(call(admin), id, true, Instant.now().plusSeconds(600), null, null, Set.of("VIEW", "DOWNLOAD"));
            checkDownload(client, file.id(), auth, 200, null);
            checkDownload(client, file.id(), file.versionId(), auth, 200, null);
            approvalService.revoke(call(owner), file.id(), grant.grantId());
            checkDownload(client, file.id(), auth, 403, "ACL_REVOKED");
            checkDownload(client, file.id(), file.versionId(), auth, 403, "ACL_REVOKED");
        }
    }

    private void checkDownload(HttpClient client, UUID id, String auth, int status, String code) throws Exception {
        checkDownload(client, id, null, auth, status, code);
    }

    /** 同时覆盖当前原件和绑定版本的原件交付。 */
    private void checkDownload(HttpClient client, UUID id, UUID version, String auth, int status, String code) throws Exception {
        var builder = request("https", "/files/" + id + (version == null ? "" : "/versions/" + version) + "/download");
        if (auth != null) builder.header("Authorization", auth);
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.sslSession().orElseThrow().getProtocol()).isEqualTo("TLSv1.3");
        String trace = UUID.fromString(response.headers().firstValue("X-Request-Id").orElseThrow()).toString();
        if (status == 200) {
            assertThat(Arrays.equals(response.body(), BODY)).isTrue();
        } else {
            assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();
            var error = json.readTree(response.body());
            assertThat(error.get("code").asString()).isEqualTo(code);
            assertThat(error.get("requestId").asString()).isEqualTo(trace);
            assertThat(new String(response.body(), StandardCharsets.UTF_8).contains(new String(BODY, StandardCharsets.UTF_8))).isFalse();
        }
        var outcomes = db.sql("SELECT outcome FROM audit_events WHERE request_id = ? AND action = ? AND target_id = ?")
                .params(trace, version == null ? "FILE_DOWNLOAD" : "FILE_VERSION_DOWNLOAD", id.toString()).query(String.class).list();
        if (auth == null) assertThat(outcomes).isEmpty();
        else assertThat(outcomes).containsExactly(status == 200 ? "SUCCESS" : "DENIED");
        // 请求体可能先于服务端过滤器收尾到达客户端。只等待本次编号，不假设目录中只有一条记录。
        var directory = Path.of(env.getRequiredProperty("MIYU_HTTPS_EVENTS"));
        String expected = "\t" + trace + "\tFILE\tGET\t" + status;
        for (int retry = 0; retry < 100; retry++) {
            int count = 0;
            try (var archives = Files.list(directory)) {
                for (Path archive : archives.toList()) {
                    for (String row : Files.readAllLines(archive)) if (row.endsWith(expected)) count++;
                }
            }
            if (count > 0) {
                assertThat(count).isOne();
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("未找到与请求编号及状态匹配的精简记录");
    }

    /**
     * 只获取聚合数量，避免断言失败时把账号摘要或会话凭证输出到测试报告。
     * 本轮五个演示账号应分别产生独立的 BCrypt 摘要，普通会话保留八小时且只存刷新凭证摘要。
     */
    @Test
    void demoAccountsAndSessionsKeepOnlyProtectedValues() {
        assertThat(db.sql("""
                SELECT COUNT(DISTINCT password_hash) FROM accounts
                 WHERE username IN ('jw','js','sp','sj','gl') AND CHAR_LENGTH(password_hash)=60
                   AND LEFT(password_hash,7) IN ('$2a$12$', '$2b$12$', '$2y$12$')
                """).query(Integer.class).single()).isEqualTo(5);
        var identity = sessions.identity(login("jw", "OWNER"), false);
        assertThat(db.sql("""
                SELECT COUNT(*) FROM account_sessions WHERE id=? AND account_id=?
                    AND OCTET_LENGTH(refresh_token_hash)=32 AND expires_at=created_at + INTERVAL 8 HOUR
                """).params(identity.session().toString(), identity.account().toString())
                .query(Integer.class).single()).isOne();
    }

    /** 两个选择器都只给出业务编号、显示名和同名核对所需的成员号，不包含邮箱或密码信息。 */
    @Test
    void peopleProjectionExposesOnlyThreeRequiredFields() throws Exception {
        String auth = login("jw", "OWNER");
        try (var client = client()) {
            for (String purpose : List.of("SHARE_RECIPIENT", "REQUEST_APPLICANT")) {
                var builder = request("https", "/directory/users?purpose=" + purpose).header("Authorization", auth);
                var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
                assertThat(response.statusCode()).isEqualTo(200);
                var users = json.readTree(response.body());
                assertThat(users.isArray() && !users.isEmpty()).isTrue();
                for (var user : users) {
                    assertThat(user.propertyNames()).containsExactlyInAnyOrder("id", "name", "memberCode");
                    assertThat(user.get("id").asString()).isNotEqualTo(LocalDemoAccounts.UPLOAD_EMPLOYEE);
                }
            }
        }
    }

    /** 校验每个响应实际协商的协议与内容，分享预览必须是可解码的 PNG，其余四项逐字节比对。 */
    private void verifyDelivery(HttpClient client, String path, String auth, String ticket, boolean png) throws Exception {
        var builder = request("https", path).header("Authorization", auth);
        if (ticket != null) builder.header("X-Share-Ticket", ticket);
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.sslSession().orElseThrow().getProtocol()).isEqualTo("TLSv1.3");
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        assertThat(response.headers().allValues("Content-Security-Policy").stream()
                .anyMatch(policy -> policy.contains("sandbox") && policy.contains("default-src 'none'"))).isTrue();
        if (png) {
            assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("image/png");
            assertThat(ImageIO.read(new ByteArrayInputStream(response.body()))).isNotNull();
        } else {
            assertThat(Arrays.equals(response.body(), BODY)).isTrue();
        }
    }

    private void verifyPlainRejection(HttpClient client, String path) throws Exception {
        var response = client.send(request("http", path).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.headers().firstValue("Set-Cookie")).isEmpty();
        assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();
        assertThat(response.body()).doesNotContain(new String(BODY, StandardCharsets.UTF_8), "accessToken");
    }

    /** 模型目录为空。已登记的样本允许载入，未知名称和多余参数由接口拒绝，测试不启动任何模型。 */
    @Test
    void onlyConfiguredFixtureIdentifiersAreAccepted() throws Exception {
        String auth = login("jw", "OWNER");
        try (var client = client()) {
            for (var sample : List.of("PUBLIC_NOTICE", "UNLISTED")) {
                var request = request("https", "/file-classification-fixtures/" + sample).header("Authorization", auth);
                int status = client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
                assertThat(status).isEqualTo(sample.equals("PUBLIC_NOTICE") ? 200 : 400);
            }
            for (String input : List.of("{\"fixtureId\":\"UNLISTED\"}",
                    "{\"fixtureId\":\"PUBLIC_NOTICE\",\"other\":\"合成字段\"}")) {
                var request = request("https", "/file-classification-suggestions").header("Authorization", auth)
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(input));
                assertThat(client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(400);
            }
        }
    }
}
