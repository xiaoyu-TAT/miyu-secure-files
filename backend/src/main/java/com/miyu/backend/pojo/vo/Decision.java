package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/** 审批写入结果。只有批准的申请才包含授权编号及截止时间。 */
public record Decision(
        UUID requestId,    // 本次审批的申请单 ID，对应审计里的 accessRequestId
        String status,     // 审批结论，APPROVED 已批准、REJECTED 已驳回
        UUID grantId,      // 批准后新建的直接授权 ID，驳回时为空
        Instant expiresAt  // 本次授权的到期时刻，驳回时为空
) {}
