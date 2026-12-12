package com.miyu.backend.web;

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
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import com.miyu.backend.files.FileWorkflow;
import com.miyu.backend.files.ShareWorkflow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-02 只由 local/security_check.py 在一次性环境显式执行。真实 Tomcat 和证书均限定本机，
 * 不依赖 8443 或系统信任库。服务层建立合成夹具，四项交付均经 HTTPS 和正常身份拦截。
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
    @Autowired FileWorkflow files;
    @Autowired ShareWorkflow shares;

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

    private static FileWorkflow.Call call(LocalSessions.Identity user) {
        return new FileWorkflow.Call(user.account(), UUID.randomUUID(), IP);
    }

    @Test
    void deliversOnlyThroughTrustedHttps() throws Exception {
        String ownerHeader = login("jw", "OWNER"), readerHeader = login("js", "APPLICANT");
        var owner = sessions.identity(ownerHeader, false);
        var reader = sessions.identity(readerHeader, false);
        var file = files.upload(call(owner), "合成传输.txt", BODY, "INTERNAL", reader.account());
        var invite = shares.create(call(owner), new ShareWorkflow.Input(file.id(), "INVITED", List.of(reader.account()),
                "DOWNLOAD", Instant.now().plusSeconds(600), null, true, null));
        String ticket = shares.redeem(call(reader), reader.session(), invite.linkToken(), null).accessTicket();
        try (var client = client()) {
            for (String action : List.of("preview", "download")) {
                verifyDelivery(client, "/files/" + file.id() + "/" + action, ownerHeader, null, false);
                verifyDelivery(client, "/public/shares/" + invite.linkToken() + "/" + action,
                        readerHeader, ticket, action.equals("preview"));
                verifyPlainRejection(client, "/files/" + UUID.randomUUID() + "/" + action);
                verifyPlainRejection(client, "/public/shares/synthetic-placeholder/" + action);
            }
        }
    }

    private HttpRequest.Builder request(String protocol, String path) {
        return HttpRequest.newBuilder(URI.create(protocol + "://" + IP + ":" + port + "/api/v1" + path))
                .timeout(Duration.ofSeconds(10));
    }

    /** 校验每个响应实际协商的协议与内容，分享预览必须是可解码的 PNG，其他三项逐字节比对。 */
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
