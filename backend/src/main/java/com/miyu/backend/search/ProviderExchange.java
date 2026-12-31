package com.miyu.backend.search;

import com.miyu.backend.ai.DeepSeekKeyFile;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 三条固定出站路径。Dify 只收自己的临时应用令牌，两个提供商各用各自的独立凭据。
 * 不跟随重定向、代理或模型返回的地址。关闭时不读取任何凭据、不启动回调端口。
 */
@Component
@Profile("mysql")
class ProviderExchange implements AutoCloseable {
    enum Target {
        VECTOR("https://api.siliconflow.cn/v1/embeddings","SILICONFLOW_API_KEY",12),
        CHOOSE("https://api.deepseek.com/chat/completions","DEEPSEEK_API_KEY",12),
        WORKFLOW("http://127.0.0.1:18981/v1/workflows/run","DIFY_APP_KEY",18);
        final URI url;
        final String file;
        final Duration timeout;
        Target(String url,String file,int seconds) {
            this.url=URI.create(url);
            this.file=file;
            this.timeout=Duration.ofSeconds(seconds);
        }
    }

    private final boolean optedIn;
    private final Path home;
    private final Path project;
    private final HttpClient client;
    private final BooleanSupplier supervisorAlive;
    static final JsonMapper JSON=JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();

    @org.springframework.beans.factory.annotation.Autowired
    ProviderExchange(@Value("${miyu.search.cloud:false}") boolean optedIn,
                     @Value("${miyu.search.private-directory:${user.home}/.config/miyu/enterprise}") Path home) {
        this(optedIn,home,Path.of("").toAbsolutePath());
    }

    /** 独立演练显式传入合成工作区，避免借用真实项目的配置或凭据。网络目标仍由枚举固定。 */
    ProviderExchange(boolean optedIn,Path home,Path project) {
        this(optedIn,home,project,supervisor(System.getenv("MIYU_ENTERPRISE_DIFY_PID"),
                System.getenv("MIYU_ENTERPRISE_COORDINATOR_PID")),
                HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                        .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(3)).build());
    }

    /** 进程退出与业务复核的交错测试会传入完全不联网的客户端。实际入口只使用上方固定配置。 */
    ProviderExchange(boolean optedIn,Path home,Path project,BooleanSupplier supervisorAlive,HttpClient client) {
        this.project=project;
        this.optedIn=optedIn;
        this.home=home;
        this.client=client;
        this.supervisorAlive=supervisorAlive;
    }

    /**
     * 手工启动没有协调器，继续走原有开关、凭据和单次许可检查。一体启动只认协调器亲自启动的
     * 两个不同子进程：一边是网关（当前 JVM 的父进程），另一边是已就绪的 serve。
     * 构建途中退出、只传一个编号或无法核实归属时，本 JVM 永远保持本机检索，不等待同号进程。
     */
    static BooleanSupplier supervisor(String serverPid,String ownerPid) {
        if (serverPid==null && ownerPid==null) return ()->true;
        if (serverPid==null || ownerPid==null || !serverPid.matches("[1-9][0-9]{0,18}")) return ()->false;
        try {
            var gateway=ProcessHandle.current().parent().orElseThrow();
            var owner=gateway.parent().orElseThrow();
            if (!Long.toString(owner.pid()).equals(ownerPid)) return ()->false;
            var server=ProcessHandle.of(Long.parseLong(serverPid)).orElseThrow();
            if (server.equals(gateway) || !server.parent().filter(owner::equals).isPresent()) return ()->false;
            // 始终保存首次核对的句柄。JDK 允许系统回收进程号，不能只检查同一数字当前是否存在。
            // 部分系统不提供 startInstant，仍需原句柄存活、身份一致、仍归本次协调器看管。
            var started=server.info().startInstant();
            return ()->{
                try {
                    return server.isAlive() && owner.isAlive() && server.parent().filter(owner::equals).isPresent()
                            && ProcessHandle.of(server.pid()).filter(server::equals).isPresent()
                            && (started.isEmpty() || started.equals(server.info().startInstant()));
                } catch (RuntimeException unavailable) { return false; }
            };
        } catch (RuntimeException unavailable) { return ()->false; }
    }

    /** 只接受受控启动脚本的单次请求配置。缺任一服务时本机检索仍可运行。 */
    boolean configured() {
        if (!optedIn || !supervisorAlive.getAsBoolean() || !"1".equals(System.getProperty("jdk.httpclient.redirects.retrylimit"))
                || !Boolean.getBoolean("jdk.httpclient.disableRetryConnect")
                || !System.getProperty("jdk.httpclient.HttpClient.log","").isEmpty()) return false;
        try {
            for (var target : Target.values()) if (key(target).isBlank()) return false;
            return supervisorAlive.getAsBoolean();
        } catch (IOException | RuntimeException invalid) { return false; }
    }

    private String key(Target target) throws IOException {
        String value=DeepSeekKeyFile.readPrivateKey(project,home.resolve(target.file));
        if (target==Target.WORKFLOW && !value.matches("app-[A-Za-z0-9_-]{24,64}")) return "";
        return value;
    }

    JsonNode post(Target target,Map<String,Object> fields,BooleanSupplier authorized) {
        if (!configured()) throw new ModelTransport.Unavailable();
        try {
            String key=key(target);
            byte[] body=JSON.writeValueAsBytes(fields);
            if (key.isBlank() || body.length>65536) throw new ModelTransport.Unavailable();
            var request=HttpRequest.newBuilder(target.url).timeout(target.timeout)
                    .header("Authorization","Bearer "+key).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            // 锁只用于从业务库复核请求，不在网络等待期间占用文件行。核对失败绝不继续发送。
            if (!authorized.getAsBoolean()) throw new ModelTransport.Unavailable();
            // 权限复核可能等待数据库锁。等待期间即使临时密钥仍在，失去本轮监护也不得开始发送。
            if (!supervisorAlive.getAsBoolean()) throw new ModelTransport.Unavailable();
            var exchange=client.sendAsync(request,ProviderExchange::boundedBody);
            try {
                var response=exchange.get(target.timeout.toMillis(),TimeUnit.MILLISECONDS);
                // 已出站的请求无法追回。若等待回执时监护已结束，不采用这次迟到的结果。
                if (response.statusCode()!=200 || !supervisorAlive.getAsBoolean()) throw new ModelTransport.Unavailable();
                return JSON.readTree(response.body());
            } finally {
                if (!exchange.isDone()) exchange.cancel(true);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException | ExecutionException | TimeoutException ignored) {
            // 不打印正文、密钥、上游错误或触发请求的用户输入。由业务层记录本次降级。
        }
        throw new ModelTransport.Unavailable();
    }

    /** 16 个 1024 维向量的 JSON 响应在这个上限内。只信实际字节数，不依赖可选的长度头。 */
    private static HttpResponse.BodySubscriber<byte[]> boundedBody(HttpResponse.ResponseInfo info) {
        var body=HttpResponse.BodySubscribers.ofByteArray();
        return new HttpResponse.BodySubscriber<>() {
            private Flow.Subscription subscription;
            private long length;
            @Override public CompletionStage<byte[]> getBody() { return body.getBody(); }
            @Override public void onSubscribe(Flow.Subscription input) { subscription=input; body.onSubscribe(input); }
            @Override public void onNext(List<ByteBuffer> block) {
                for (var buffer : block) length+=buffer.remaining();
                if (length>1_048_576) {
                    subscription.cancel();
                    body.onError(new IOException("辅助服务回执超出限制"));
                } else body.onNext(block);
            }
            @Override public void onError(Throwable failure) { body.onError(failure); }
            @Override public void onComplete() { body.onComplete(); }
        };
    }

    @PreDestroy
    @Override public void close() { client.shutdownNow(); }
}
