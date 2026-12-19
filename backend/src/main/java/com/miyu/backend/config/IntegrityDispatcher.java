package com.miyu.backend.config;

import com.miyu.backend.repository.IntegrityRepository;
import com.miyu.backend.service.IntegrityService;
import com.miyu.backend.utils.BusinessTime;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** HTTPS 工作台从数据库取到期任务，逐条跨 Bean 调用业务服务以保证每个任务有独立事务。 */
@Component
@Profile("mysql & https")
@EnableScheduling
public class IntegrityDispatcher {
    private final IntegrityRepository tasks;
    private final IntegrityService service;
    private final BusinessTime time;

    public IntegrityDispatcher(IntegrityRepository tasks, IntegrityService service, BusinessTime time) {
        this.tasks = tasks;
        this.service = service;
        this.time = time;
    }

    /** 扫描间隔可在隔离测试中放宽。进程重启后无需加载本地队列文件。 */
    @Scheduled(fixedDelayString = "${miyu.integrity.delay-ms:2000}", initialDelayString = "${miyu.integrity.delay-ms:2000}")
    public void dispatch() {
        for (var id : tasks.due(time.now())) service.process(id);
    }
}
