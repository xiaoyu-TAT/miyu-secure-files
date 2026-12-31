package com.miyu.backend.ai.classification;

import com.miyu.backend.ai.DeepSeekKeyFile;
import com.miyu.backend.ai.classification.ContentClassifier.Assessment;
import com.miyu.backend.ai.classification.TextLevelModel.Level;
import com.miyu.backend.ai.classification.TextLevelModel.Topic;
import java.io.IOException;
import java.net.Proxy;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import okhttp3.Connection;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 普通上传建议的可选补充。仅由 ClassificationServiceImpl 在身份、文件和配额检查后调用。
 * 按 assess、infer、authenticate、parse 阅读。服务端点固定在本机，部署时仅指定开关与私有凭据路径。
 * 写入、版本恢复和外发资格仍直接调用 ContentClassifier，绝不触发千问或采纳其结果。
 */
@Component
@Profile("mysql")
public final class LocalQwenAdvice {
    private static final String MODEL = "miyu-qwen-v1";
    private static final int MAX_RESPONSE = 4_096;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final OkHttpClient client;
    private final String endpoint;
    private final Path project;
    private final String keyFile;
    private final Semaphore slot = new Semaphore(1);

    @Autowired
    LocalQwenAdvice(@Value("${miyu.qwen.enabled:false}") boolean enabled,
                    @Value("${miyu.qwen.key-file:}") String keyFile) {
        this(enabled, keyFile, Path.of("").toAbsolutePath(), 8088, 10_000);
    }

    /** 仅供同包测试传入临时项目和随机回环端口。关闭时不读文件，不创建客户端。 */
    LocalQwenAdvice(boolean enabled, String keyFile, Path project, int port, int timeoutMillis) {
        this.project = project;
        this.keyFile = keyFile;
        this.endpoint = "http://127.0.0.1:" + port;
        client = enabled ? new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .protocols(List.of(Protocol.HTTP_1_1)).connectTimeout(500, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS).build() : null;
    }

    /**
     * 只有已完整解码的 TXT 才允许补充推理。最高档无需再发正文。忙碌、配置错误或模型故障时
     * 原样返回基线，包括原有未判断原因，不把失败降为公开，也不回显异常或原始响应。
     */
    public Assessment assess(String media, byte[] body) {
        var base = ContentClassifier.assess(media, body);
        if (client == null || "RESTRICTED".equals(base.suggestedSecurityLevel())) return base;
        if (!"AVAILABLE".equals(base.status()) && !base.reasonCodes().equals(List.of("LOW_CONFIDENCE"))
                && !base.reasonCodes().equals(List.of("MODEL_UNAVAILABLE"))) return base;
        if (!slot.tryAcquire()) return base;
        try {
            // 复用仓库外、无符号链接文件、仅本人可读的路径校验。此处只使用专用的本机随机密钥。
            String key = DeepSeekKeyFile.readPrivateKey(project, Path.of(keyFile));
            if (!key.matches("[0-9a-f]{64}")) return base;
            Topic topic = infer(key, new String(body, UTF_8));
            String current = base.suggestedSecurityLevel();
            if (topic == null || current != null && topic.level.compareTo(Level.valueOf(current)) <= 0) return base;

            // 保留所有已命中的号码依据，替换旧的语境码。最近邻得分不能用来描述千问。
            var reasons = new ArrayList<String>();
            for (String code : base.reasonCodes()) {
                if (code.equals("MOBILE_PATTERN") || code.equals("ID_CARD_PATTERN")) reasons.add(code);
            }
            reasons.add(topic.name());
            return new Assessment("AVAILABLE", topic.level.name(), reasons, null, MODEL);
        } catch (IOException | GeneralSecurityException | RuntimeException unavailable) {
            return base;
        } finally {
            slot.release();
        }
    }

    /**
     * 先用不含文件和凭据的挑战验证本机进程。网络拦截器在实际发送请求头之前检查连接，
     * 即使健康检查后原服务退出、端口被重新占用，也不可在新连接上传送凭据和正文。
     */
    private Topic infer(String key, String text) throws IOException, GeneralSecurityException {
        var pinned = new Connection[1];
        var session = client.newBuilder().addNetworkInterceptor(chain -> {
            var connection = chain.connection();
            if (connection == null || (pinned[0] != null && pinned[0] != connection)) {
                throw new IOException("本机推理连接已变化");
            }
            pinned[0] = connection;
            return chain.proceed(chain.request());
        }).build();
        if (!authenticate(session, key)) return null;
        var fields = Map.of("model", MODEL, "stream", false, "messages", List.of(Map.of("role", "user", "content", text)));
        var request = new Request.Builder().url(endpoint + "/v1/chat/completions")
                .header("Authorization", "Bearer " + key)
                .post(RequestBody.create(JSON.writeValueAsBytes(fields), MediaType.get("application/json"))).build();
        try (var response = session.newCall(request).execute()) {
            if (response.code() != 200 || response.body().contentLength() > MAX_RESPONSE) return null;
            // 流式读取也检查实际字节数，未提供 Content-Length 的响应同样受限。
            byte[] bytes = response.body().byteStream().readNBytes(MAX_RESPONSE + 1);
            return bytes.length <= MAX_RESPONSE ? parse(bytes) : null;
        }
    }

    /** 挑战一次一换，签名覆盖小写十六进制挑战串。握手不携带 Authorization。 */
    private boolean authenticate(OkHttpClient session, String key) throws IOException, GeneralSecurityException {
        var nonce = new byte[32];
        RANDOM.nextBytes(nonce);
        String challenge = HexFormat.of().formatHex(nonce);
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(US_ASCII), "HmacSHA256"));
        byte[] expected = mac.doFinal(challenge.getBytes(US_ASCII));
        var request = new Request.Builder().url(endpoint + "/health").header("X-Miyu-Challenge", challenge).build();
        var call = session.newCall(request);
        call.timeout().timeout(1, TimeUnit.SECONDS);
        try (var response = call.execute()) {
            var proof = response.headers("X-Miyu-Proof");
            return response.code() == 200 && response.body().contentLength() == 0
                    && proof.size() == 1 && proof.getFirst().matches("[0-9a-f]{64}")
                    && MessageDigest.isEqual(expected, HexFormat.of().parseHex(proof.getFirst()));
        }
    }

    /** 仅接受预期服务返回的单个完整答案。内外层都拒绝重复字段、尾随内容及额外字段。 */
    private static Topic parse(byte[] bytes) {
        var response = JSON.readTree(bytes);
        var choices = response.path("choices");
        if (response.size() != 2 || !MODEL.equals(response.path("model").stringValue())
                || !choices.isArray() || choices.size() != 1) return null;
        var choice = choices.get(0);
        var message = choice.path("message");
        if (choice.size() != 2 || !"stop".equals(choice.path("finish_reason").stringValue())
                || message.size() != 2 || !"assistant".equals(message.path("role").stringValue())
                || !message.path("content").isString()) return null;
        var answer = JSON.readTree(message.get("content").stringValue());
        if (answer.size() != 2 || !answer.path("reason").isString()) return null;
        var topic = Topic.valueOf(answer.get("reason").stringValue());
        return topic.level.name().equals(answer.path("level").stringValue()) ? topic : null;
    }
}
