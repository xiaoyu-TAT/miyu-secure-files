package com.miyu.backend.search;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.function.BooleanSupplier;
import tools.jackson.databind.json.JsonMapper;

/**
 * Dify 只决定何时执行受限的模型步骤。工作流回调只带一次性随机许可，不接受原始问题、模型、端点或密钥。
 * 问题和候选保存在当前调用的闭包中。执行前还要向业务库复核范围，完成或超时立即删除许可。
 */
final class DifyRelay implements AutoCloseable {
    private static final SecureRandom RANDOM=new SecureRandom();
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final long LIFETIME=Duration.ofSeconds(18).toNanos();
    private final Map<String,Job> jobs=new ConcurrentHashMap<>();
    private final Semaphore capacity=new Semaphore(4);
    private final HttpServer server;
    private final ExecutorService executor;

    private static final class Job {
        final long started=System.nanoTime();
        final Function<BooleanSupplier,List<Integer>> select;
        volatile boolean cancelled;
        volatile List<Integer> selection;
        Job(Function<BooleanSupplier,List<Integer>> select) { this.select=select; }
        // 回调已取走许可时，单从映射移除不能停止等待数据库复核的请求。外发前须再次看本次工作流是否存活。
        boolean live() { return !cancelled && System.nanoTime()-started<LIFETIME; }
    }

    DifyRelay(int port) throws IOException {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",port),8);
        executor=Executors.newFixedThreadPool(4,Thread.ofPlatform().name("miyu-selection-",0).daemon().factory());
        server.setExecutor(executor);
        server.createContext("/choose",this::choose);
        server.start();
    }

    int port() { return server.getAddress().getPort(); }

    /** 只接受本次回调实际产生的序号。编排服务提前返回、替换结果、重复触发或引用旧许可一律降级。 */
    List<Integer> run(Function<BooleanSupplier,List<Integer>> selection, Function<String,List<Integer>> workflow) {
        if (!capacity.tryAcquire()) throw new ModelTransport.Unavailable();
        byte[] nonce=new byte[32];
        RANDOM.nextBytes(nonce);
        String permit=Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        Job job=new Job(selection);
        jobs.put(permit,job);
        try {
            var result=workflow.apply(permit);
            if (job.selection==null || !job.selection.equals(result) || System.nanoTime()-job.started>=LIFETIME)
                throw new ModelTransport.Unavailable();
            return job.selection;
        } finally {
            job.cancelled=true;
            jobs.remove(permit,job);
            capacity.release();
        }
    }

    private void choose(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers=exchange.getRequestHeaders();
            String type=headers.getFirst("Content-Type");
            if (!exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                    || !"POST".equals(exchange.getRequestMethod()) || !"/choose".equals(exchange.getRequestURI().toString())
                    || headers.containsKey("Origin") || type==null || !"text/plain".equalsIgnoreCase(type.split(";",2)[0].strip())) {
                exchange.sendResponseHeaders(404,-1);
                return;
            }
            byte[] token=exchange.getRequestBody().readNBytes(44);
            Job job=token.length==43 ? jobs.remove(new String(token,StandardCharsets.US_ASCII)) : null;
            if (job==null || !job.live()) {
                exchange.sendResponseHeaders(404,-1);
                return;
            }
            byte[] body;
            try {
                job.selection=List.copyOf(job.select.apply(job::live));
                if (!job.live()) throw new ModelTransport.Unavailable();
                body=JSON.writeValueAsBytes(Map.of("matches",job.selection));
            } catch (RuntimeException ignored) {
                exchange.sendResponseHeaders(503,-1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.getResponseHeaders().set("Cache-Control","no-store");
            exchange.sendResponseHeaders(200,body.length);
            exchange.getResponseBody().write(body);
        }
    }

    @Override public void close() {
        jobs.clear();
        server.stop(0);
        executor.shutdownNow();
    }
}
