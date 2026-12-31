package com.miyu.backend.search;

import com.miyu.backend.search.ModelTransport.Unavailable;
import com.miyu.backend.search.ProviderExchange.Target;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import static com.miyu.backend.search.ProviderExchange.JSON;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 真实回环回调与固定格式验证。替身在发出任何公网请求以前接管两个提供商，完全不读取密钥。
 * 不捕获或打印许可，也不使用持续登录、真实文件或历史问答。
 */
class CloudProvidersTests {
    private static final String QUESTION="部门例会如何安排";
    private static final List<String> PIECES=List.of("例会在周二举行。","应提前备好材料。");
    private static final String ANSWER="{\"matches\":[2,1]}";

    /** 专用工作目录与临时凭据分开。只校验应用能否启用，不构造模型请求。 */
    private static Path isolatedHome(Path root) throws Exception {
        Files.createFile(Files.createDirectory(root.resolve("project")).resolve("start.sh"));
        Path home=Files.createDirectory(root.resolve("private"));
        for (Target target:Target.values()) {
            var value=UUID.randomUUID().toString();
            Files.writeString(home.resolve(target.file),target==Target.WORKFLOW?"app-"+value:value);
            Files.setPosixFilePermissions(home.resolve(target.file),PosixFilePermissions.fromString("rw-------"));
        }
        return home;
    }

    /** 独立 Java 子进程走正式构造入口，只向父进程报告三个开关值，不回传任何编号或配置。 */
    public static final class SupervisorProbe {
        public static void main(String[] args) throws Exception {
            Path home=Path.of(args[0]);
            try (var running=new ProviderExchange(true,home)) {
                System.out.println(running.configured());
                if (System.in.read()<0) return;
                try (var late=new ProviderExchange(true,home)) {
                    System.out.println(running.configured()+" "+late.configured());
                }
            }
        }
    }

    @Test void managedProviderStopsWhenSupervisorDiesEvenWithKeysPresent(@TempDir Path root) throws Exception {
        // 按企业入口的真实关系创建 Python 协调器、监护子进程、网关子进程与其下的 Java 进程。
        // 同一个 JVM 先确认已就绪，再等协调器回收异常退出的监护进程；密钥文件保持原样。
        Path home=isolatedHome(root);
        String supervisor="""
                import os,subprocess as sp,sys
                server=sp.Popen([sys.executable,'-IB','-c','import sys;sys.stdin.read()'],stdin=sp.PIPE)
                try:
                    env=dict(os.environ,MIYU_ENTERPRISE_DIFY_PID=str(server.pid),MIYU_ENTERPRISE_COORDINATOR_PID=str(os.getpid()))
                    gateway=[sys.executable,'-IB','-c','import subprocess,sys;sys.exit(subprocess.call(sys.argv[1:]))']
                    with sp.Popen(gateway+sys.argv[1:],env=env,stdin=sp.PIPE,stdout=sp.PIPE,text=True) as app:
                        first=app.stdout.readline().strip()
                        server.kill()
                        server.wait(timeout=4)
                        last=app.communicate('x',timeout=8)[0].strip()
                        print(first,last)
                        sys.exit(app.returncode)
                finally:
                    if server.poll() is None: server.kill()
                    server.wait(timeout=4)
                """;
        var command=new ProcessBuilder("python3","-IB","-c",supervisor,
                Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Djdk.httpclient.redirects.retrylimit=1","-Djdk.httpclient.disableRetryConnect=true",
                "-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
                SupervisorProbe.class.getName(),home.toString()).directory(root.resolve("project").toFile());
        command.environment().clear();
        command.environment().putAll(Map.of("PATH",System.getenv("PATH"),"HOME",root.toString(),"TMPDIR",root.toString()));
        var process=command.start();
        try {
            assertThat(process.waitFor(20,TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
            assertThat(process.inputReader().readLine()).isEqualTo("true false false");
            assertThat(home.resolve(Target.WORKFLOW.file)).isRegularFile();
        } finally { if (process.isAlive()) process.destroyForcibly(); }
    }

    @Test void supervisorExitDuringAuthorizationBlocksEveryTransport(@TempDir Path root) throws Exception {
        // 显式分开启动时没有任何绑定。传错、漏传、借用网关自己的编号都不能退化成手动模式。
        assertThat(ProviderExchange.supervisor(null,null).getAsBoolean()).isTrue();
        var gateway=ProcessHandle.current().parent().orElseThrow();
        String parent=Long.toString(gateway.pid());
        assertThat(ProviderExchange.supervisor(parent,null).getAsBoolean()).isFalse();
        assertThat(ProviderExchange.supervisor(null,parent).getAsBoolean()).isFalse();
        assertThat(ProviderExchange.supervisor("invalid",parent).getAsBoolean()).isFalse();
        assertThat(ProviderExchange.supervisor(parent,Long.toString(gateway.parent().orElseThrow().pid()))
                .getAsBoolean()).isFalse();
        Path home=isolatedHome(root);
        for (var target:Target.values()) {
            var running=new AtomicBoolean(true);
            var client=mock(HttpClient.class);
            // 第一次检查模拟为已就绪，让退出时间精确落在业务授权复核和 sendAsync 之间。
            // 客户端是空替身，即使回归也不会联网；必须确认授权回调被执行且任何发送都没发生。
            try (var exchange=new ProviderExchange(true,home,root.resolve("project"),running::get,client) {
                @Override boolean configured() { return true; }
            }) {
                assertThatThrownBy(()->exchange.post(target,Map.of(),()->running.getAndSet(false)))
                        .isInstanceOf(Unavailable.class);
                assertThat(running).isFalse();
                verifyNoInteractions(client);
            }
        }
    }

    /** 用单一的测试占位实现覆盖所有网络目标。有任何未登记请求立即失败。 */
    private static final class StandIn extends ProviderExchange {
        final AtomicInteger vectors=new AtomicInteger();
        final AtomicInteger workflow=new AtomicInteger();
        final AtomicInteger choices=new AtomicInteger();
        final CloudProviders service=new CloudProviders(this,0);
        final HttpClient loopback=HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(2)).build();
        JsonNode vectorReply;
        String selection=ANSWER;
        boolean replace;
        boolean skip;
        // 异步回调用来模拟 Dify 放弃请求时，另一个线程还在等数据库授权的确定次序。
        CountDownLatch entered;
        CompletableFuture<HttpResponse<String>> outstanding;

        StandIn() { super(false,Path.of(".")); }
        @Override boolean configured() { return true; }

        @Override JsonNode post(Target target, Map<String,Object> fields, BooleanSupplier allowed) {
            if (!allowed.getAsBoolean()) throw new Unavailable();
            if (target==Target.VECTOR) {
                assertThat(fields.keySet()).containsExactlyInAnyOrder("model","input","encoding_format");
                assertThat(fields.get("model")).isEqualTo("BAAI/bge-m3");
                vectors.incrementAndGet();
                return vectorReply;
            }
            if (target==Target.CHOOSE) {
                // 最终交给模型的数据只能是本轮批准的内容，Dify 不能追加其他文本。
                var incoming=JSON.valueToTree(fields);
                var content=JSON.readTree(incoming.path("messages").path(1).path("content").asString());
                assertThat(content).isEqualTo(JSON.valueToTree(Map.of("question",QUESTION,"evidence",PIECES)));
                choices.incrementAndGet();
                return JSON.valueToTree(Map.of("choices",List.of(Map.of("finish_reason","stop",
                        "message",Map.of("content",selection)))));
            }
            assertThat(target).isEqualTo(Target.WORKFLOW);
            workflow.incrementAndGet();
            var inputs=JSON.valueToTree(fields.get("inputs"));
            assertThat(inputs.propertyNames()).containsExactlyInAnyOrder("question","evidence","permit");
            assertThat(inputs.path("question").asString()).isEqualTo(QUESTION);
            assertThat(JSON.readTree(inputs.path("evidence").asString())).isEqualTo(JSON.valueToTree(PIECES));
            if (!skip) {
                String permit=inputs.path("permit").asString();
                outstanding=callback(permit);
                if (entered!=null) {
                    await(entered);
                    throw new Unavailable();
                }
                var response=outstanding.orTimeout(5,TimeUnit.SECONDS).join();
                assertThat(callback(permit).orTimeout(5,TimeUnit.SECONDS).join().statusCode()).isEqualTo(404);
                if (response.statusCode()!=200) throw new Unavailable();
                assertThat(JSON.readTree(response.body())).isEqualTo(JSON.readTree(selection));
            }
            String out=replace?"{\"matches\":[2]}":selection;
            return JSON.valueToTree(Map.of("data",Map.of("status","succeeded","outputs",Map.of("selection",out))));
        }

        private CompletableFuture<HttpResponse<String>> callback(String permit) {
            HttpRequest request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+service.localPort()+"/choose"))
                    .timeout(Duration.ofSeconds(6)).header("Content-Type","text/plain")
                    .POST(HttpRequest.BodyPublishers.ofString(permit)).build();
            return loopback.sendAsync(request,HttpResponse.BodyHandlers.ofString());
        }

        @Override public void close() {
            service.close();
            loopback.close();
            super.close();
        }
    }

    private static void await(CountDownLatch latch) {
        try { assertThat(latch.await(5,TimeUnit.SECONDS)).isTrue(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(); }
    }

    private static Map<String,Object> row(int index,int length,double value) {
        var components=new double[length];
        components[0]=value;
        return Map.of("index",index,"embedding",components);
    }

    @Test void vectorsMustBeCompleteFiniteAndOrderedByTheirOriginalPositions() {
        try (var fake=new StandIn()) {
            var first=row(0,1024,.3);
            var second=row(1,1024,.7);
            fake.vectorReply=JSON.valueToTree(Map.of("data",List.of(second,first)));
            var result=fake.service.embed(PIECES,()->true);
            assertThat(result.get(0)[0]).isEqualTo(.3f);
            assertThat(result.get(1)[0]).isEqualTo(.7f);
            for (var bad: List.of(List.of(first),List.of(first,first),List.of(first,row(9,1024,1)),
                    List.of(first,row(1,1023,1)),List.of(first,row(1,1024,0)),List.of(first,row(1,1024,Double.MAX_VALUE)))) {
                fake.vectorReply=JSON.valueToTree(Map.of("data",bad));
                assertThatThrownBy(()->fake.service.embed(PIECES,()->true)).isInstanceOf(Unavailable.class);
            }
        }
    }

    @Test void unsafeTextAndStaleAuthorizationNeverReachAnyModel() {
        try (var fake=new StandIn()) {
            var privateText="参会人员的个人手机号码是什么";
            assertThatThrownBy(()->fake.service.embed(List.of(privateText),()->true)).isInstanceOf(Unavailable.class);
            assertThatThrownBy(()->fake.service.select(privateText,PIECES,()->true)).isInstanceOf(Unavailable.class);
            assertThatThrownBy(()->fake.service.select(QUESTION,List.of(privateText),()->true)).isInstanceOf(Unavailable.class);
            assertThatThrownBy(()->fake.service.embed(PIECES,()->false)).isInstanceOf(Unavailable.class);
            assertThatThrownBy(()->fake.service.select(QUESTION,PIECES,()->false)).isInstanceOf(Unavailable.class);
            assertThat(fake.vectors.get()+fake.workflow.get()+fake.choices.get()).isZero();
        }
    }

    @Test void onlyTheOneTimeCallbackCanSupplyTheExactCitationList() {
        try (var fake=new StandIn()) {
            assertThat(fake.service.select(QUESTION,PIECES,()->true)).containsExactly(2,1);
            fake.replace=true;
            assertThatThrownBy(()->fake.service.select(QUESTION,PIECES,()->true)).isInstanceOf(Unavailable.class);
            fake.skip=true;
            assertThatThrownBy(()->fake.service.select(QUESTION,PIECES,()->true)).isInstanceOf(Unavailable.class);
            assertThat(fake.workflow.get()).isEqualTo(3);
            assertThat(fake.choices.get()).isEqualTo(2);
        }
    }

    @Test void malformedOrUnsubstantiatedModelOutputCannotBecomeAnAnswer() {
        try (var fake=new StandIn()) {
            for (String invalid:List.of("not json","{\"matches\":[0]}","{\"matches\":[3]}","{\"matches\":[1,1]}",
                    "{\"matches\":[1],\"matches\":[2]}","{\"matches\":[1.0]}","{\"matches\":[\"1\"]}",
                    "{\"matches\":[1],\"answer\":\"合成回答\"}",ANSWER+"{}")) {
                fake.selection=invalid;
                assertThatThrownBy(()->fake.service.select(QUESTION,PIECES,()->true))
                        .isInstanceOf(Unavailable.class).hasMessage("本次未取得可用的辅助结果");
            }
        }
    }

    @Test void callbackWaitingForPermissionCannotSendAfterWorkflowAbandonsIt() throws Exception {
        try (var fake=new StandIn()) {
            var release=new CountDownLatch(1);
            fake.entered=new CountDownLatch(1);
            var calls=new AtomicInteger();
            try {
                assertThatThrownBy(()->fake.service.select(QUESTION,PIECES,()-> {
                    if (calls.incrementAndGet()==2) {
                        fake.entered.countDown();
                        await(release);
                    }
                    return true;
                })).isInstanceOf(Unavailable.class);
            } finally { release.countDown(); }
            assertThat(fake.outstanding.get(5,TimeUnit.SECONDS).statusCode()).isEqualTo(503);
            assertThat(fake.choices.get()).isZero();
        }
    }

    @Test void encryptedVectorsRequireTheOriginalVersionGenerationKeyAndExactLength() {
        var random=new SecureRandom();
        var key=new byte[32];
        random.nextBytes(key);
        var store=new VectorArchive(Base64.getEncoder().encodeToString(key));
        var version=UUID.randomUUID();
        var generation=UUID.randomUUID();
        var numbers=new float[1024];
        numbers[0]=.75f;
        var blob=store.seal(version,generation,List.of(numbers));
        assertThat(blob).hasSize(4124);
        assertThat(store.open(version,generation,1,blob).getFirst()).containsExactly(numbers);
        assertThat(store.seal(version,generation,List.of(numbers))).isNotEqualTo(blob);
        assertThatThrownBy(()->store.open(UUID.randomUUID(),generation,1,blob)).isInstanceOf(Unavailable.class);
        assertThatThrownBy(()->store.open(version,UUID.randomUUID(),1,blob)).isInstanceOf(Unavailable.class);
        assertThatThrownBy(()->store.open(version,generation,2,blob)).isInstanceOf(Unavailable.class);
        random.nextBytes(key);
        var wrong=new VectorArchive(Base64.getEncoder().encodeToString(key));
        assertThatThrownBy(()->wrong.open(version,generation,1,blob)).isInstanceOf(Unavailable.class);
        blob[26]^=1;
        assertThatThrownBy(()->store.open(version,generation,1,blob)).isInstanceOf(Unavailable.class);
    }
}
