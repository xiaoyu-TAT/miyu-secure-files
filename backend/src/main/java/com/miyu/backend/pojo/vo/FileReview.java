package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 发起人和可处理该申请的负责人共用的审批视图。展示的是提交时的版本与动作，审批后不能追加成员。
 * 只说明是否设置口令。审批人拿不到口令校验值、可领取链接或文件正文。
 */
public record FileReview(UUID id, String kind, String status, UUID fileId, String fileName, UUID versionId,
        int versionNumber, User applicant, String reason, String securityLevel, String targetLevel,
        String permission, List<User> invitees, Instant expiresAt, Integer maxAccessCount, boolean watermark,
        boolean passwordRequired, Instant createdAt, Instant decidedAt, String comment, UUID shareId) {

    /** 成员按本页的申请编号批量查询后再组装，不允许多成员联接改变分页数量。 */
    public FileReview withMembers(List<User> members) {
        return withMembers(members,true);
    }

    /** 保留申请快照，当前文件名只给仍有资格查看的人。 */
    public FileReview withMembers(List<User> members, boolean showName) {
        return new FileReview(id,kind,status,fileId,showName ? fileName : "文件已不可见",versionId,versionNumber,applicant,reason,securityLevel,
                targetLevel,permission,List.copyOf(members),expiresAt,maxAccessCount,watermark,passwordRequired,
                createdAt,decidedAt,comment,shareId);
    }
}
