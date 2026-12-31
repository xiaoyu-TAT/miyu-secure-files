package com.miyu.backend.ai.classification;

import com.miyu.backend.ai.DeepSeekKeyFile;
import com.miyu.backend.ai.classification.ContentClassifier.Assessment;
import com.miyu.backend.ai.classification.FileLevelAdvice.ResearchPreview;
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
 * 按 advise、assess、query、infer、authenticate、parse 阅读。正式补充与第二轮试用互斥，
 * 服务端点固定在本机。试用结果单独展示，即使高于原建议也不能改变原建议。
 * 写入、版本恢复和外发资格仍直接调用 ContentClassifier，绝不触发千问或采纳其结果。
 */
@Component
@Profile("mysql")
public final class LocalQwenAdvice {
    private static final String MODEL = "miyu-qwen-v1";
    private static final String PREVIEW_MODEL = "miyu-qwen-r2-preview";
    private static final int MAX_RESPONSE = 4_096;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final OkHttpClient client;
    private final boolean preview;
    private final String model;
    private final String endpoint;
    private final Path project;
    private final String keyFile;
    private final Semaphore slot = new Semaphore(1);

    @Autowired
    LocalQwenAdvice(@Value("${miyu.qwen.enabled:false}") boolean enabled,
                    @Value("${miyu.qwen.preview:false}") boolean preview,
                    @Value("${miyu.qwen.key-file:}") String keyFile) {
        this(enabled, preview, keyFile, Path.of("").toAbsolutePath(), preview ? 8089 : 8088, 10_000);
    }

    /** 仅供同包测试传入临时项目和随机回环端口。关闭时不读文件，不创建客户端。 */
    LocalQwenAdvice(boolean enabled, String keyFile, Path project, int port, int timeoutMillis) {
        this(enabled, false, keyFile, project, port, timeoutMillis);
    }

    /** 试用服务单独使用模型标识和回环端口。避免一份文件重复提交及研究权重进入正式建议。 */
    LocalQwenAdvice(boolean enabled, boolean preview, String keyFile, Path project, int port, int timeoutMillis) {
        if (enabled && preview) throw new IllegalArgumentException("千问正式建议与第二轮试用不能同时开启");
        this.preview = preview;
        this.model = preview ? PREVIEW_MODEL : MODEL;
        this.project = project;
        this.keyFile = keyFile;
        this.endpoint = "http://127.0.0.1:" + port;
        client = enabled || preview ? new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .protocols(List.of(Protocol.HTTP_1_1)).connectTimeout(500, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS).build() : null;
    }

    /**
     * 只在上传者请求检查后走此入口。试用时原建议完整保留，包括原有的最高档或未判断结果。
     * 允许对同一份有效 TXT 比较两者的差异。回环失败时显式告知试用不可用，不能冒充模型命中。
     */
    public FileLevelAdvice advise(String media, byte[] body) {
        var original = assess(media, body);
        if (!preview || !eligible(original)) return new FileLevelAdvice(original, null);
        var topic = query(body);
        var result = topic == null
                ? new ResearchPreview("UNAVAILABLE", null, List.of(), PREVIEW_MODEL)
                : new ResearchPreview("AVAILABLE", topic.level.name(), List.of(topic.name()), PREVIEW_MODEL);
        return new FileLevelAdvice(original, result);
    }

    /** 保留旧的正式补充入口。试用模式只能返回原始评估，不能从这里取得研究权重的建议。 */
    public Assessment assess(String media, byte[] body) {
        var base = ContentClassifier.assess(media, body);
        if (preview || client == null || "RESTRICTED".equals(base.suggestedSecurityLevel()) || !eligible(base)) {
            return base;
        }
        Topic topic = query(body);
        String current = base.suggestedSecurityLevel();
        if (topic == null || current != null && topic.level.compareTo(Level.valueOf(current)) <= 0) return base;

        // 保留所有已命中的号码依据，替换旧的语境码。最近邻得分不能用来描述千问。
        var reasons = new ArrayList<String>();
        for (String code : base.reasonCodes()) {
            if (code.equals("MOBILE_PATTERN") || code.equals("ID_CARD_PATTERN")) reasons.add(code);
        }
        reasons.add(topic.name());
        return new Assessment("AVAILABLE", topic.level.name(), reasons, null, MODEL);
    }

    /** 只允许完整有效的 UTF-8 TXT。未判断时仅这两种情形通过了正文校验。 */
    private static boolean eligible(Assessment base) {
        return "AVAILABLE".equals(base.status()) || base.reasonCodes().equals(List.of("LOW_CONFIDENCE"))
                || base.reasonCodes().equals(List.of("MODEL_UNAVAILABLE"));
    }

    /** 忙碌、配置错误或模型故障时不回显异常或原始响应，交给各模式决定如何向用户反馈。 */
    private Topic query(byte[] body) {
        if (!slot.tryAcquire()) return null;
        try {
            // 复用仓库外、无符号链接文件、仅本人可读的路径校验。此处只使用专用的本机随机密钥。
            String key = DeepSeekKeyFile.readPrivateKey(project, Path.of(keyFile));
            if (!key.matches("[0-9a-f]{64}")) return null;
            return infer(key, new String(body, UTF_8));
        } catch (IOException | GeneralSecurityException | RuntimeException unavailable) {
            return null;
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
        var fields = Map.of("model", model, "stream", false, "messages", List.of(Map.of("role", "user", "content", text)));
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
    private Topic parse(byte[] bytes) {
        var response = JSON.readTree(bytes);
        var choices = response.path("choices");
        if (response.size() != 2 || !model.equals(response.path("model").stringValue())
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
