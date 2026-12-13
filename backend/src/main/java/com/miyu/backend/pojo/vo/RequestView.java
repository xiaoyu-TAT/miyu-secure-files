package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 申请进度和授权状态，文件名称按当前可见范围回传。 */
public record RequestView(UUID id, UUID fileId, String fileName, User applicant, List<String> permissions, String reason,
                   String status, Instant createdAt, Instant decidedAt, String decisionReason, Instant expiresAt,
                   User decidedBy, UUID aclId, String grantStatus) {}
