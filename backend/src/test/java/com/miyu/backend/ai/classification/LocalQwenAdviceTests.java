package com.miyu.backend.ai.classification;

import com.miyu.backend.ai.classification.ContentClassifier.Assessment;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.Account;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.service.impl.ClassificationServiceImpl;
import com.miyu.backend.storage.UploadInspection;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 只用临时目录、一次性随机密钥与回环替身。默认回归不会读取日常配置或加载任何模型。 */
class LocalQwenAdviceTests {
    private static final String MODEL = "miyu-qwen-v1";
    private static final String PREVIEW = "miyu-qwen-r2-preview";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final byte[] UNKNOWN = "只有合成测试内容".getBytes(UTF_8);
    private static final String BID = "{\"level\":\"RESTRICTED\",\"reason\":\"BID_FLOOR\"}";
    private static final String PUBLIC = "{\"level\":\"PUBLIC\",\"reason\":\"PUBLIC_NOTICE\"}";
    @TempDir Path directory;
    private Path project;
    private Path keyFile;
    private String key;
    private HttpServer service;
    private LocalQwenAdvice client;
    private final AtomicInteger checks = new AtomicInteger();
    private final AtomicInteger submissions = new AtomicInteger();
    private volatile boolean wrongProof;
    private volatile boolean closeAfterProof;
    private volatile String expectedModel = MODEL;
    private volatile String reply = response(BID);
    private volatile String received;
    private final CountDownLatch submitted = new CountDownLatch(1);
    private volatile CountDownLatch pause = new CountDownLatch(0);

    @BeforeEach
    void start() throws IOException {
        project = Files.createDirectory(directory.resolve("application"));
        Files.createFile(project.resolve("start.sh"));
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        key = HexFormat.of().formatHex(random);
        keyFile = Files.writeString(directory.resolve("local"), key);
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
        service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContext("/health", this::challenge);
        service.createContext("/v1/chat/completions", this::completion);
        service.start();
        client = client(true, keyFile, 2_000);
    }

    private LocalQwenAdvice client(boolean enabled, Path file, int timeout) {
        return new LocalQwenAdvice(enabled, file.toString(), project, service.getAddress().getPort(), timeout);
    }

    /** 试用请求也必须发往独立模型。回环替身逐次校验请求中的标识。 */
    private LocalQwenAdvice preview() {
        expectedModel = PREVIEW;
        return new LocalQwenAdvice(false, true, keyFile.toString(), project, service.getAddress().getPort(), 2_000);
    }

    @AfterEach
    void stop() {
        pause.countDown();
        service.stop(0);
    }

    /** 握手只能包含随机挑战，若此时已传凭据或文件，则不给出正确响应。 */
    private void challenge(HttpExchange exchange) throws IOException {
        try (exchange) {
            checks.incrementAndGet();
            var headers = exchange.getRequestHeaders();
            String challenge = headers.getFirst("X-Miyu-Challenge");
            if (!"GET".equals(exchange.getRequestMethod()) || headers.containsKey("Authorization")
                    || challenge == null || !challenge.matches("[0-9a-f]{64}") || exchange.getRequestBody().read() != -1) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(US_ASCII), "HmacSHA256"));
            String proof = HexFormat.of().formatHex(mac.doFinal(challenge.getBytes(US_ASCII)));
            exchange.getResponseHeaders().set("X-Miyu-Proof", wrongProof ? challenge : proof);
            if (closeAfterProof) exchange.getResponseHeaders().set("Connection", "close");
            exchange.sendResponseHeaders(200, -1);
        } catch (GeneralSecurityException invalid) {
            throw new IOException(invalid);
        }
    }

    /** 记录到达本机服务的请求次数。只在结构及鉴权都正确时返回结果。 */
    private void completion(HttpExchange exchange) throws IOException {
        try (exchange) {
            submissions.incrementAndGet();
            var request = JSON.readTree(exchange.getRequestBody());
            if (!"POST".equals(exchange.getRequestMethod()) ||
                    !("Bearer " + key).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                    || request.size() != 3 || !expectedModel.equals(request.path("model").stringValue())
                    || !request.path("stream").isBoolean() || request.get("stream").asBoolean()
                    || request.path("messages").size() != 1 || request.at("/messages/0").size() != 2
                    || !"user".equals(request.at("/messages/0/role").stringValue())) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            received = request.at("/messages/0/content").stringValue();
            submitted.countDown();
            if (!pause.await(3, TimeUnit.SECONDS)) return;
            byte[] body = reply.getBytes(UTF_8);
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(body);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String response(String content) {
        return JSON.writeValueAsString(Map.of("model", MODEL, "choices", List.of(Map.of("finish_reason", "stop",
                "message", Map.of("role", "assistant", "content", content)))));
    }

    @Test
    void previewKeepsOriginalBothForHigherAndLowerAdvice() {
        var experiment = preview();
        reply = response(BID).replace(MODEL, PREVIEW);
        var unknown = ContentClassifier.assess("text/plain", UNKNOWN);
        var result = experiment.advise("text/plain", UNKNOWN);
        assertThat(result).isEqualTo(new FileLevelAdvice(unknown,
                new FileLevelAdvice.ResearchPreview("AVAILABLE", "RESTRICTED", List.of("BID_FLOOR"), PREVIEW)));
        assertThat(experiment.assess("text/plain", UNKNOWN)).isEqualTo(unknown);
        byte[] strict = "本轮投标尚未开标，内部核定的投标底价为 362 万元。".getBytes(UTF_8);
        var highest = ContentClassifier.assess("text/plain", strict);
        assertThat(highest.suggestedSecurityLevel()).isEqualTo("RESTRICTED");
        reply = response(PUBLIC).replace(MODEL, PREVIEW);
        var lower = experiment.advise("text/plain", strict);
        assertThat(lower).isEqualTo(new FileLevelAdvice(highest,
                new FileLevelAdvice.ResearchPreview("AVAILABLE", "PUBLIC", List.of("PUBLIC_NOTICE"), PREVIEW)));
        var json = JSON.readTree(JSON.writeValueAsBytes(lower));
        assertThat(json.size()).isEqualTo(6);
        assertThat(json.path("researchPreview").size()).isEqualTo(4);
        assertThat(json.path("researchPreview").path("modelVersion").stringValue()).isEqualTo(PREVIEW);
        assertThat(submissions).hasValue(2);
    }

    @Test
    void previewAndFormalAreMutuallyExclusiveAndInvalidFilesNeverReachPreview() {
        assertThatThrownBy(() -> new LocalQwenAdvice(true, true, keyFile.toString()))
                .isInstanceOf(IllegalArgumentException.class);
        var disabled = client(false, keyFile, 1000).advise("text/plain", UNKNOWN);
        assertThat(JSON.writeValueAsString(disabled))
                .isEqualTo(JSON.writeValueAsString(ContentClassifier.assess("text/plain", UNKNOWN)));
        var experiment = preview();
        assertThat(experiment.advise("application/pdf", UNKNOWN).researchPreview()).isNull();
        assertThat(experiment.advise("text/plain", new byte[65537]).researchPreview()).isNull();
        assertThat(experiment.advise("text/plain", new byte[]{(byte) 0xff}).researchPreview()).isNull();
        assertThat(checks).hasValue(0);
    }

    @Test
    void wrongModelInvalidReasonAndFailedHandshakeLeaveOriginalAndReportUnavailable() {
        var experiment = preview();
        var original = ContentClassifier.assess("text/plain", UNKNOWN);
        var unavailable = new FileLevelAdvice(original,
                new FileLevelAdvice.ResearchPreview("UNAVAILABLE", null, List.of(), PREVIEW));
        // 默认替身误回正式模型的标识，即使正文合法也不能冒充第二轮结果。
        assertThat(experiment.advise("text/plain", UNKNOWN)).isEqualTo(unavailable);
        reply = response(BID.replace("RESTRICTED", "PUBLIC")).replace(MODEL, PREVIEW);
        assertThat(experiment.advise("text/plain", UNKNOWN)).isEqualTo(unavailable);
        wrongProof = true;
        var failed = experiment.advise("text/plain", UNKNOWN);
        assertThat(failed).isEqualTo(unavailable);
        var json = JSON.readTree(JSON.writeValueAsBytes(failed)).path("researchPreview");
        assertThat(json.size()).isEqualTo(4);
        assertThat(json.path("suggestedSecurityLevel").isNull()).isTrue();
        assertThat(checks).hasValue(3);
        assertThat(submissions).hasValue(2);
    }

    @Test
    void onlyFillsUnknownOrRaisesAdviceAndRetainsRuleEvidence() {
        var baseline = ContentClassifier.assess("text/plain", UNKNOWN);
        assertThat(baseline.reasonCodes()).containsExactly("LOW_CONFIDENCE");
        reply = response(PUBLIC);
        assertThat(client.assess("text/plain", UNKNOWN)).isEqualTo(
                new Assessment("AVAILABLE", "PUBLIC", List.of("PUBLIC_NOTICE"), null, MODEL));
        byte[] number = "合成联系号码 13800000000\n".getBytes(UTF_8);
        assertThat(client.assess("text/plain", number)).isEqualTo(ContentClassifier.assess("text/plain", number));
        reply = response(BID);
        assertThat(client.assess("text/plain", number)).isEqualTo(
                new Assessment("AVAILABLE", "RESTRICTED", List.of("MOBILE_PATTERN", "BID_FLOOR"), null, MODEL));
        assertThat(received).isEqualTo(new String(number, UTF_8));
        assertThat(submissions).hasValue(3);
    }

    @Test
    void skipsDisabledUntrustedOrIncompleteInputBeforeHandshake() throws IOException {
        var baseline = ContentClassifier.assess("text/plain", UNKNOWN);
        assertThat(client(false, keyFile, 1000).assess("text/plain", UNKNOWN)).isEqualTo(baseline);
        assertThat(client.assess("application/pdf", UNKNOWN).reasonCodes()).containsExactly("UNSUPPORTED_MEDIA");
        assertThat(client.assess("text/plain", new byte[65537]).reasonCodes()).containsExactly("TEXT_TOO_LARGE");
        assertThat(client.assess("text/plain", new byte[]{(byte) 0xFF}).reasonCodes()).containsExactly("INVALID_TEXT");
        assertThat(client.assess("text/plain", "本轮投标尚未开标，内部核定的投标底价为 362 万元。".getBytes(UTF_8))
                .suggestedSecurityLevel()).isEqualTo("RESTRICTED");
        Path inside = Files.copy(keyFile, project.resolve("misplaced"));
        assertThat(client(true, inside, 1000).assess("text/plain", UNKNOWN)).isEqualTo(baseline);
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-r-----"));
        assertThat(client.assess("text/plain", UNKNOWN)).isEqualTo(baseline);
        assertThat(checks).hasValue(0);
    }

    @Test
    void rejectsWrongProofAndReconnectedSocketBeforeSendingContent() {
        var baseline = ContentClassifier.assess("text/plain", UNKNOWN);
        wrongProof = true;
        assertThat(client.assess("text/plain", UNKNOWN)).isEqualTo(baseline);
        wrongProof = false;
        closeAfterProof = true;
        assertThat(client.assess("text/plain", UNKNOWN)).isEqualTo(baseline);
        assertThat(checks).hasValue(2);
        assertThat(submissions).hasValue(0);
    }

    @Test
    void fallsBackOnMalformedMismatchedIncompleteOrOversizedResponses() {
        byte[] text = "发工资通知".getBytes(UTF_8);
        var baseline = ContentClassifier.assess("text/plain", text);
        assertThat(baseline.suggestedSecurityLevel()).isEqualTo("INTERNAL");
        var invalid = List.of(response(BID.replace("RESTRICTED", "CONFIDENTIAL")),
                response(BID.replace("BID_FLOOR", "OTHER")), response(BID + "{}"), response(BID) + "{}",
                response(BID.replace("{", "{\"reason\":\"PUBLIC_NOTICE\",")), response(BID).replace("stop", "length"),
                response(BID).replace(MODEL, "other"), response(BID).replace("assistant", "user"),
                response(BID + " ".repeat(5000)), response(PUBLIC));
        for (String body : invalid) {
            reply = body;
            assertThat(client.assess("text/plain", text)).isEqualTo(baseline);
        }
        assertThat(submissions).hasValue(invalid.size());
    }

    @Test
    void busyAndTimeoutReturnOriginalAssessmentWithoutQueueing() throws Exception {
        client = client(true, keyFile, 750);
        pause = new CountDownLatch(1);
        var baseline = ContentClassifier.assess("text/plain", UNKNOWN);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> client.assess("text/plain", UNKNOWN));
            assertThat(submitted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(client.assess("text/plain", UNKNOWN)).isEqualTo(baseline);
            assertThat(first.get(2, TimeUnit.SECONDS)).isEqualTo(baseline);
            assertThat(checks).hasValue(1);
            assertThat(submissions).hasValue(1);
        } finally {
            pause.countDown();
        }
    }

    /** 服务级验证。未通过上传资格、扫描、配额的正文不能启动握手，推理后失去资格也不能交付。 */
    @Test
    void enforcesAdmissionBeforeInferenceAndRechecksBeforeDelivery() {
        var access = mock(FileAccessPolicy.class);
        var inspection = mock(UploadInspection.class);
        var files = mock(FileRepository.class);
        var app = new ClassificationServiceImpl(null, access, null, inspection, files, client);
        var owner = new Account(UUID.randomUUID(), UUID.randomUUID(), List.of("MANAGE_FILES", "UPLOAD_FILES"));
        var call = new RequestContext(owner.id(), UUID.randomUUID(), "127.0.0.1");
        var denied = new FileWorkflowException(403, "FORBIDDEN");
        when(access.requireUploadActor(call, "FILE_LEVEL_ADVICE"))
                .thenThrow(denied).thenReturn(owner, owner, owner).thenThrow(denied);
        when(inspection.check(call, "FILE_LEVEL_ADVICE", null, "sample.txt", UNKNOWN))
                .thenThrow(new FileWorkflowException(422, "FILE_THREAT_DETECTED")).thenReturn("text/plain");
        when(inspection.quotaBytes()).thenReturn(0L, 0L, 65536L);
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> app.assess(call, "sample.txt", UNKNOWN)).isInstanceOf(FileWorkflowException.class);
        }
        assertThat(checks).hasValue(0);
        assertThatThrownBy(() -> app.assess(call, "sample.txt", UNKNOWN)).isSameAs(denied);
        assertThat(submissions).hasValue(1);
    }
}

/** 显式选择本类才连接实际服务。仅发送合成文本，必须收到有效千问建议，回退结果不能算通过。 */
class LocalQwenLoopbackProbe {
    @Test
    void liveLoopback() {
        var project = Path.of("").toAbsolutePath().getParent();
        var qwen = new LocalQwenAdvice(true, System.getProperty("miyu.test.qwen.key-file"), project, 8088, 10_000);
        byte[] text = "此文现已向全社会刊登，可自由转载。".getBytes(UTF_8);
        assertThat(ContentClassifier.assess("text/plain", text).status()).isEqualTo("UNAVAILABLE");
        assertThat(qwen.assess("text/plain", text).modelVersion()).isEqualTo("miyu-qwen-v1");
    }
}
