package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 文件管理者可见的员工访问途径。范围始终相同，不能据此推断是否有人另发过邀请。 */
public record FileAccessSummary(
        UUID subjectId,              // 此次核对的员工
        String scope,                // OWN_INVITATIONS_ONLY，仅列出当前操作者发出的邀请
        List<AclView> directGrants,  // 授权列表中对此人仍生效的直接授权
        List<Invitation> invitations // 可撤销的个人邀请，仅含管理所需信息
) {
    /** 分享额度用尽后，个人已经领取的资格仍可能在有效期内。仅返回截止时刻。 */
    public record Invitation(UUID shareId, String permission, Instant expiresAt, boolean canRedeem,
                             Instant ticketUntil) {}
}
