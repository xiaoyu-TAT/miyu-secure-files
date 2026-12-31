package com.miyu.backend.security;

import com.miyu.backend.storage.SharedPreview;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * SecurityJourneyDrill 专用的串行客户端。请求和响应原文只用于内存校验。
 * 先读 send 看真实 HTTPS 调用，再读 event 看如何根据响应头的追踪号验证同一条业务审计。
 * 后台索引通过 indexEvent 单独按文件和版本核对，不能为它构造客户端请求或借用上传人的身份。
 * 交付证据只从允许字段构造，不序列化 URL、请求体、响应体、HTTP 头或用户资料。
 */
final class JourneyExchange implements AutoCloseable {
    enum Role { EMPLOYEE, COLLABORATOR, ADMIN, AUDITOR, SUPER_ADMIN, ANONYMOUS }
    private static final String HOST = "127.0.0.1";
    private final String origin;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final Clock clock;
    private final HttpClient client;
    private final Map<Role, String> sessions = new EnumMap<>(Role.class);
    private final Map<Role, String> accounts = new EnumMap<>(Role.class);
    private final Set<String> traces = new HashSet<>();
    private final byte[][] samples;
    final List<Map<String, Object>> calls = new ArrayList<>();
    final List<Map<String, Object>> events = new ArrayList<>();
    private Instant start;
    private Instant finish;

    /** 只加载脚本在私有目录签发的临时 CA。保留 JDK 主机名检查和证书链验证，禁止重定向。 */
    JourneyExchange(int port, Path ca, JdbcClient db, ObjectMapper json, Clock clock, byte[]... samples) throws Exception {
        this.db = db;
        this.json = json;
        this.clock = clock;
        this.samples = samples;
        origin = "https://" + HOST + ":" + port;
        var trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, null);
        try (var certificate = Files.newInputStream(ca)) {
            trustStore.setCertificateEntry("journey", CertificateFactory.getInstance("X.509").generateCertificate(certificate));
        }
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trustStore);
        var tls = SSLContext.getInstance("TLS");
        tls.init(null, trust.getTrustManagers(), null);
        check(!Boolean.getBoolean("jdk.internal.httpclient.disableHostnameVerification"));
        client = HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        for (Role role : Role.values()) {
            if (role != Role.ANONYMOUS) {
                accounts.put(role, db.sql("SELECT account_id FROM account_roles WHERE role_id = ?")
                        .param(role.name()).query(String.class).single());
            }
        }
    }

    /** 即使断言失败，也不把预期值、实测字节或异常携带的请求信息交给 Maven 日志。 */
    static void check(boolean matches) {
        if (!matches) throw new AssertionError("本机业务验收断言未通过");
    }

    static String uuid(String value) {
        check(UUID.fromString(value).toString().equals(value));
        return value;
    }

    String account(Role role) { return accounts.get(role); }
    Map<String, Object> last() { return calls.getLast(); }

    /** Cookie 仅核对保护属性，不保留内容。业务调用仅携带本角色刚获得的 Bearer。 */
    void remember(Role role, HttpResponse<byte[]> response) {
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        check(cookie.startsWith("refreshToken=") && cookie.contains("HttpOnly") && cookie.contains("Secure")
                && cookie.contains("SameSite=Lax") && cookie.contains("Path=/api/v1/auth"));
        var login = json.readTree(response.body());
        check(!login.has("refreshToken") && !login.path("mustChangePassword").asBoolean()
                && "Bearer".equals(login.path("tokenType").asString()) && login.path("expiresIn").asInt() == 900);
        sessions.put(role, "Bearer " + login.get("accessToken").asString());
        last().put("cookieProtected", true);
    }

    JsonNode get(Role role, String action, String path) throws Exception {
        return json.readTree(send(role, action, path, "GET", null, null, 200, null).body());
    }

    JsonNode post(Role role, String action, String path, Map<String, ?> data, int status, String code) throws Exception {
        var reply = json.readTree(send(role, action, path, "POST", data, null, status, code).body());
        if (reply.hasNonNull("status")) {
            String state = reply.get("status").asString();
            check(Set.of("PENDING", "APPROVED", "ACTIVE", "AVAILABLE", "UNAVAILABLE").contains(state));
            last().put("business", state);
        }
        return reply;
    }

    void delete(Role role, String action, String path) throws Exception {
        check(send(role, action, path, "DELETE", null, null, 204, null).body().length == 0);
        last().put("business", action);
    }

    /** 手工组装标准 multipart，上传内置 TXT 的原始字节。边界及测试文件名均在当前测试内生成。 */
    JsonNode upload(String action, String path, byte[] body, Map<String, String> fields) throws Exception {
        String boundary = "journey-" + UUID.randomUUID();
        var out = new ByteArrayOutputStream();
        String prefix = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"";
        for (var field : fields.entrySet()) {
            out.writeBytes((prefix + field.getKey() + "\"\r\n\r\n" + field.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        out.writeBytes((prefix + "file\"; filename=\"sample.txt\"\r\nContent-Type: text/plain\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(body);
        out.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII));
        var request = request(Role.EMPLOYEE, path).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray())).build();
        return json.readTree(send(Role.EMPLOYEE, action, request, 201, null).body());
    }

    private HttpRequest.Builder request(Role role, String path) {
        var builder = HttpRequest.newBuilder(URI.create(origin + "/api/v1" + path))
                .header("Origin", origin).timeout(Duration.ofSeconds(20));
        if (sessions.containsKey(role) && !path.startsWith("/auth/")) builder.header("Authorization", sessions.get(role));
        return builder;
    }

    HttpResponse<byte[]> send(Role role, String action, String path, String method, Map<String, ?> data,
                              String ticket, int status, String code) throws Exception {
        var builder = request(role, path);
        if (ticket != null) builder.header("X-Share-Ticket", ticket);
        if (data != null) builder.header("Content-Type", "application/json");
        builder.method(method, data == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(data)));
        return send(role, action, builder.build(), status, code);
    }

    /** 每次请求检查 TLS 会话、证书 SAN、独立追踪号和禁缓存。错误体仅允许契约中的固定字段。 */
    private HttpResponse<byte[]> send(Role role, String action, HttpRequest request, int status, String code) throws Exception {
        start = clock.instant();
        long begin = System.nanoTime();
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        long elapsed = System.nanoTime() - begin;
        finish = clock.instant();
        check(response.statusCode() == status);
        var ssl = response.sslSession().orElseThrow();
        check("TLSv1.3".equals(ssl.getProtocol()) && HOST.equals(ssl.getPeerHost()));
        var leaf = (X509Certificate) ssl.getPeerCertificates()[0];
        leaf.checkValidity();
        check(leaf.getSubjectAlternativeNames().stream().anyMatch(n -> n.equals(List.of(7, HOST))));
        String trace = uuid(response.headers().firstValue("X-Request-Id").orElseThrow());
        check(traces.add(trace) && response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        if (status >= 400) {
            check(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json")
                    && response.headers().firstValue("Content-Disposition").isEmpty());
            var error = json.readTree(response.body());
            check(error.propertyNames().equals(Set.of("code", "message", "requestId", "details"))
                    && code.equals(error.get("code").asString()) && trace.equals(error.get("requestId").asString())
                    && error.get("details").isObject());
            check(Set.of("reasonCode", "requestablePermissions", "requestOptions", "downloadRestoresUntil", "previewAvailable",
                    "status").containsAll(error.get("details").propertyNames()));
            checkNoContent(response.body());
        }
        var call = new LinkedHashMap<String, Object>();
        call.put("role", role.name());
        call.put("operation", action);
        // 仅记录允许的四种分组。真实路径可能含分享凭证，不进入证据。
        String path = request.uri().getPath();
        call.put("group", path.startsWith("/api/v1/auth/") ? "AUTH" : path.startsWith("/api/v1/public/shares/")
                ? "SHARE" : path.startsWith("/api/v1/files") ? "FILE" : "OTHER");
        call.put("method", request.method());
        call.put("requestId", trace);
        call.put("http", response.statusCode());
        call.put("business", code == null ? "SUCCESS" : code);
        call.put("tls", ssl.getProtocol());
        call.put("cipherSuite", ssl.getCipherSuite());
        call.put("elapsedMs", elapsed / 1_000_000.0);
        calls.add(call);
        return response;
    }

    /** 明文只发送五条没有有效业务标识、认证头或领取凭证的占位请求。由 TLS 端口在身份识别前拒绝。 */
    void plain(String operation, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(origin.replace("https:", "http:") + "/api/v1" + path))
                .timeout(Duration.ofSeconds(10)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        check(response.statusCode() == 400 && response.sslSession().isEmpty()
                && response.headers().firstValue("Set-Cookie").isEmpty()
                && response.headers().firstValue("Content-Disposition").isEmpty());
        checkNoContent(response.body());
        calls.add(Map.of("role", Role.ANONYMOUS.name(), "operation", operation, "method", "GET",
                "http", response.statusCode(), "business", "PLAINTEXT_REFUSED", "body", "NONE"));
    }

    /** TXT 预览和各下载按字节比对。分享预览是按页生成的 PNG，需要实际解码，并核对页码。 */
    void content(Role role, String action, String path, String ticket, int status, String code,
                 byte[] expected) throws Exception {
        var response = send(role, action, path, "GET", null, ticket, status, code);
        if (status != 200) {
            if (status == 410) check("REVOKED".equals(json.readTree(response.body()).path("details").path("status").asString()));
            last().put("body", "NONE");
            return;
        }
        boolean png = action.equals("SHARE_PREVIEW");
        boolean download = action.endsWith("DOWNLOAD");
        check(response.headers().allValues("Content-Security-Policy").stream()
                .anyMatch(value -> value.contains("sandbox") && value.contains("default-src 'none'")));
        check(response.headers().firstValue("Content-Type").orElse("")
                .startsWith(download ? "application/octet-stream" : png ? "image/png" : "text/plain"));
        check(response.headers().firstValue("Content-Disposition").orElse("").startsWith(download ? "attachment" : "inline"));
        if (png) {
            var image = ImageIO.read(new ByteArrayInputStream(response.body()));
            check(image != null && image.getWidth() > 0 && image.getHeight() > 0
                    && "1".equals(response.headers().firstValue("X-Preview-Page").orElse("")));
            // 用测试持有的第二版与收件人身份独立调用同一渲染器，排除返回空白、旧版或漏水印的 PNG。
            var reference = SharedPreview.render(expected, "text/plain", 1, "Miyu  |  " + account(role));
            check(Arrays.equals(reference.png(), response.body())
                    && !Arrays.equals(SharedPreview.render(expected, "text/plain", 1, null).png(), response.body()));
        } else {
            check(Arrays.equals(response.body(), expected));
        }
        last().put("body", png ? "PNG_DECODED_WATERMARK_MATCH" : "BYTE_EQUAL");
    }

    private void checkNoContent(byte[] body) {
        String value = new String(body, StandardCharsets.UTF_8);
        check(!value.contains("accessToken") && !value.contains("accessTicket") && !value.contains("data:image"));
        for (byte[] sample : samples) {
            String text = new String(sample, StandardCharsets.UTF_8).strip();
            check(!value.contains(text) && !value.contains(json.writeValueAsString(text))
                    && !value.contains(text.substring(0, Math.min(12, text.length())))
                    && !value.contains(Base64.getEncoder().encodeToString(sample)));
        }
    }

    /**
     * 同一请求在本演练中应只有一条业务事件。逐个核对操作者、目标、结果、原因和时间窗口。
     * 关联编号在具体步骤对照接口回执。事件时间按数据库 UTC 微秒校验，冻结时钟时必须精确相等。
     */
    Map<String, Object> event(String outcome, String reason, String file, String subject) {
        var call = last();
        String trace = (String) call.get("requestId");
        Role actor = Role.valueOf((String) call.get("role"));
        var row = db.sql("""
                SELECT id, category, action, outcome, risk, actor_id, target_id, subject_id, reason_code, occurred_at, source_ip,
                       access_request_id, acl_id, view_request_id, view_acl_id, share_id, version_id, source_version_id,
                       preview_page, classification_request_id, classification_status, confirmed_security_level,
                       expires_at, permissions, export_rows
                FROM audit_events WHERE request_id = ?
                """).param(trace).query().singleRow();
        check(account(actor).equals(row.get("actor_id")) && Objects.equals(subject, row.get("subject_id"))
                && Objects.equals(file, row.get("target_id")) && call.get("operation").equals(row.get("action"))
                && outcome.equals(row.get("outcome")) && Objects.equals(reason, row.get("reason_code"))
                && HOST.equals(row.get("source_ip")));
        Instant time = ((LocalDateTime) row.get("occurred_at")).toInstant(ZoneOffset.UTC);
        check(start.equals(finish) ? time.equals(start)
                : !time.isBefore(start.truncatedTo(java.time.temporal.ChronoUnit.MICROS)) && !time.isAfter(finish.plusNanos(1000)));
        var event = new LinkedHashMap<String, Object>();
        event.put("id", uuid((String) row.get("id")));
        event.put("requestId", trace);
        event.put("actorId", account(actor));
        check(Set.of("LOGIN", "FILE", "PERMISSION", "SHARE", "ADMIN").contains(row.get("category"))
                && Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL").contains(row.get("risk")));
        event.put("category", row.get("category"));
        event.put("risk", row.get("risk"));
        event.put("action", call.get("operation"));
        event.put("outcome", outcome);
        event.put("occurredAt", time.toString());
        if (reason != null) event.put("reasonCode", reason);
        if (file != null) event.put("targetId", file);
        if (subject != null) event.put("subjectId", subject);
        Map.of("access_request_id","accessRequestId", "acl_id","aclId", "view_request_id","viewAccessRequestId",
                "view_acl_id","viewAclId", "share_id","shareId", "version_id","versionId",
                "source_version_id","sourceVersionId", "classification_request_id","classificationRequestId")
                .forEach((column, field) -> {
                    if (row.get(column) != null) event.put(field, uuid((String) row.get(column)));
                });
        if (row.get("expires_at") instanceof LocalDateTime expiry) {
            event.put("expiresAt", expiry.toInstant(ZoneOffset.UTC).toString());
        }
        if (row.get("preview_page") != null) event.put("previewPage", ((Number) row.get("preview_page")).intValue());
        if (row.get("export_rows") != null) event.put("exportRows", ((Number) row.get("export_rows")).intValue());
        var permissions = json.readTree((String) row.get("permissions")).valueStream().map(JsonNode::asString).toList();
        check(Set.of("VIEW", "DOWNLOAD").containsAll(permissions));
        event.put("permissions", permissions);
        if (row.get("classification_status") instanceof String state) {
            check(Set.of("AVAILABLE", "UNAVAILABLE", "NOT_REQUESTED").contains(state));
            event.put("classificationStatus", state);
        }
        if (row.get("confirmed_security_level") instanceof String level) {
            check(Set.of("INTERNAL", "CONFIDENTIAL").contains(level));
            event.put("confirmedSecurityLevel", level);
        }
        events.add(event);
        call.put("audit", event);
        return event;
    }

    /**
     * 索引由服务端自动调度。以刚上传的确定版本为预期，只允许一笔独立成功事件。
     * 事件必须晚于或等于上传动作、早于本轮核对，并且没有操作者、源地址、授权或外发审批。
     * 将追踪号纳入去重集，可同时发现它与已完成或后续 HTTP 请求重号。这里不写入 calls 或 events。
     */
    Map<String, Object> indexEvent(String file, String version, String reason, Instant uploadedAt) {
        check(Set.of("ELIGIBLE", "UNCONFIRMED", "SENSITIVE_CONTENT", "LOCAL_LEVEL").contains(reason));
        var row = db.sql("""
                SELECT id, request_id, occurred_at FROM audit_events
                WHERE target_id=? AND version_id=? AND action='FILE_INDEX_LOCAL'
                    AND category='FILE' AND outcome='SUCCESS' AND risk='LOW' AND reason_code=?
                    AND actor_id IS NULL AND source_ip IS NULL AND subject_id=? AND JSON_LENGTH(permissions)=0
                    AND ai_review_id IS NULL AND share_id IS NULL AND acl_id IS NULL AND access_request_id IS NULL
                """).params(file, version, reason, account(Role.EMPLOYEE)).query().singleRow();
        var time = ((LocalDateTime) row.get("occurred_at")).toInstant(ZoneOffset.UTC);
        String trace = uuid((String) row.get("request_id"));
        check(traces.add(trace) && !time.isBefore(uploadedAt) && !time.isAfter(clock.instant()));
        return Map.ofEntries(Map.entry("id", uuid((String) row.get("id"))), Map.entry("requestId", trace),
                Map.entry("category", "FILE"), Map.entry("action", "FILE_INDEX_LOCAL"), Map.entry("outcome", "SUCCESS"),
                Map.entry("risk", "LOW"), Map.entry("reasonCode", reason), Map.entry("occurredAt", time.toString()),
                Map.entry("targetId", file), Map.entry("versionId", version), Map.entry("subjectId", account(Role.EMPLOYEE)),
                Map.entry("permissions", List.of()));
    }

    @Override public void close() {
        sessions.clear();
        client.close();
    }
}
