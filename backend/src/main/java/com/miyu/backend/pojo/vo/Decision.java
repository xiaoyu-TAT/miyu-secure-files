package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/** 审批写入结果。只有批准的申请才包含授权编号及截止时间。 */
public record Decision(UUID requestId, String status, UUID grantId, Instant expiresAt) {}
