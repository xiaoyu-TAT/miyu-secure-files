package com.miyu.backend.config;

import com.miyu.backend.repository.RetentionRepository;
import com.miyu.backend.repository.FileReviewRepository;
import com.miyu.backend.service.FileReviewService;
import com.miyu.backend.service.RetentionService;
import com.miyu.backend.utils.BusinessTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 每次最多处理 100 个到期文件。逐项开启独立事务，某项失败由下一轮重查，不能阻止其他文件归档。 */
@Component
@Profile("mysql & https")
public class RetentionDispatcher {
    private static final Logger LOG=LoggerFactory.getLogger(RetentionDispatcher.class);
    private final RetentionRepository plans;
    private final RetentionService service;
    private final BusinessTime time;

    private final FileReviewRepository reviews;
    private final FileReviewService decisions;

    public RetentionDispatcher(RetentionRepository plans, RetentionService service, BusinessTime time,
                               FileReviewRepository reviews, FileReviewService decisions) {
        this.reviews = reviews;
        this.decisions = decisions;
        this.plans=plans;
        this.service=service;
        this.time=time;
    }

    @Scheduled(fixedDelayString="${miyu.retention.delay-ms:10000}",initialDelayString="${miyu.retention.delay-ms:10000}")
    public void dispatch() {
        for (var candidate:plans.due(time.now())) {
            try { service.archive(candidate); }
            catch (RuntimeException problem) {
                // 仅记录固定提示与业务编号，数据库异常可能夹带用户资料，禁止原样输出。
                LOG.warn("本轮归档未完成，将重试。文件编号 {}",candidate.file());
            }
        }
        // 独立清理尚未审批便已到期的机密分享，原件本身无须同时到达归档时间。
        for (var entry : reviews.due(time.now())) {
            try { decisions.expire(entry); }
            catch (RuntimeException problem) {
                LOG.warn("本轮到期处理未完成，将重试。文件审批编号 {}", entry.review());
            }
        }
    }
}
