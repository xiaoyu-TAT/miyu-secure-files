package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 一次观察所得的协作提醒。计数按完整范围计算，摘要不填充任何文件标识和名称。
 * availableRequests 只统计未办理的交接。明细由本人在申请页另行分页读取，不能混入已有的授权结果。
 * 明细按组各取最需要关注的五个文件，不建立收件箱副本。
 */
public record Dashboard(Instant asOf, long pendingReviews, long availableRequests,
                        long pendingFileReviews, long pendingAiReviews, long pendingDestructions,
                        long reviewUpdates, long receivedShares, long expiringFiles, long recentUpdates,
                        List<Notice> expiring, List<Notice> updates) {
    /** 仅审批结果带申请号。at 对到期项是有效截止，对更新项是结果发生时间。 */
    public record Notice(String kind, UUID fileId, String name, UUID requestId, Instant at) {}
}
