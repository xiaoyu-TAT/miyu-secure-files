package com.miyu.backend.config;

import com.miyu.backend.search.SearchWorker;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 全文解析和外发各自串行，相互隔离。没有无限增长的内存任务队列，未完成的工作由数据库恢复。
 * 业务调度器的完整性检查、归档和告警无需等待模型请求。
 */
@Component
@Profile("mysql & https")
public final class SearchDispatcher {
    private static final Logger LOG=LoggerFactory.getLogger(SearchDispatcher.class);
    private final SearchWorker service;
    private final long interval;
    private final ScheduledExecutorService pool=Executors.newScheduledThreadPool(2,
            Thread.ofPlatform().daemon().name("miyu-search-",0).factory());

    public SearchDispatcher(SearchWorker service,@Value("${miyu.search.delay-ms:2000}") long interval) {
        this.service=service;
        this.interval=Math.max(250,interval);
    }

    @PostConstruct
    void start() {
        pool.scheduleWithFixedDelay(() -> run(service::pendingLocal,service::local),interval,interval,TimeUnit.MILLISECONDS);
        pool.scheduleWithFixedDelay(() -> run(service::pendingVectors,service::vectorize),interval,interval,TimeUnit.MILLISECONDS);
    }

    private void run(Supplier<List<UUID>> next, Consumer<UUID> step) {
        try {
            for (UUID file:next.get()) {
                if (Thread.currentThread().isInterrupted()) return;
                try { step.accept(file); }
                catch (RuntimeException failure) { LOG.warn("检索处理已中断，请检查本地服务状态"); }
            }
        } catch (RuntimeException failure) {
            // 调度异常不能永久停止发现任务，也不记录原件定位符、地址、模型响应或驱动错误详情。
            LOG.warn("检索队列暂不可读，稍后重查");
        }
    }

    @PreDestroy
    void stop() {
        pool.shutdownNow();
        try { pool.awaitTermination(3,TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
