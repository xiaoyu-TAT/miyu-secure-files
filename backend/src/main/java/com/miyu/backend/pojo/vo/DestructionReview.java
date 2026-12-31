package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/**
 * 一张归档处置单。列表与单次提交共用回执，服务返回前必须按本次办理人的身份投影。
 * 审批时间与实际清理完成时间必须分开。批准后若停在 FAILED，清理进度会保留，原件仍不可取回。
 * 文件对象定位符、存储路径或异常详情不进入回执。
 */
public record DestructionReview(
        UUID id, UUID fileId, UUID versionId, String name, String securityLevel,
        int versionNumber, int versionCount, long totalBytes, Instant archivedAt,
        UUID applicantId, String applicantName, String reason, String status,
        Instant requestedAt, int attempt, int clearedCount, Instant decidedAt,
        String rejectionReason, Instant completedAt, UUID operationId, UUID decidedBy) {

    /**
     * 核对本人申请要能对应原操作，核对本人决定要能对应实际审批人。
     * 即使兼任两个岗位，也不根据当前角色推断本人作过决定，更不能把对方的操作号交给审批人。
     */
    public DestructionReview forViewer(UUID actor) {
        return new DestructionReview(id,fileId,versionId,name,securityLevel,versionNumber,versionCount,totalBytes,
                archivedAt,applicantId,applicantName,reason,status,requestedAt,attempt,clearedCount,decidedAt,
                rejectionReason,completedAt,applicantId.equals(actor) ? operationId : null,
                actor!=null && actor.equals(decidedBy) && !"PENDING".equals(status) ? decidedBy : null);
    }
}
