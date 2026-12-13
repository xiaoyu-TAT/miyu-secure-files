package com.miyu.backend.pojo.entity;

import java.time.LocalDateTime;
import java.util.UUID;

/** 一条直接授权。撤权或到期后不再有效，仍可用于解释历史拒绝原因。 */
public record Grant(
        UUID id,                 // 直接授权记录 ID，对应 file_acl 表的主键
        UUID request,            // 产生这条授权的申请单 ID，用于追溯审批
        boolean view,            // 该授权是否允许查看文件
        boolean download,        // 该授权是否包含下载动作，交付时还需有效查看权
        boolean manage,          // 是否允许管理该文件的访问权限（MANAGE_ACL）
        LocalDateTime expiry,    // 授权失效时刻（UTC），恰好到达此刻也算过期
        LocalDateTime revokedAt  // 主动撤权时间（UTC），为空表示没有撤销记录
) {
    /** 用同一次操作的 UTC 时间判断有效性。截止时刻不计入有效期，撤销后也不能因期限尚未到达而放行。 */
    public boolean activeAt(LocalDateTime now) {
        return revokedAt == null && expiry.isAfter(now);
    }

    /** 仅在已确认授权失效后调用。即使原期限已过，也优先告诉调用方该授权曾被主动撤销。 */
    public String deniedReason() {
        return revokedAt == null ? "ACL_EXPIRED" : "ACL_REVOKED";
    }
}
