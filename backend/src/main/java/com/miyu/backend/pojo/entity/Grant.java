package com.miyu.backend.pojo.entity;

import java.time.LocalDateTime;
import java.util.UUID;

/** 一条直接授权。撤权或到期后不再有效，仍可用于解释历史拒绝原因。 */
public record Grant(UUID id, UUID request, boolean view, boolean download, boolean manage,
                     LocalDateTime expiry, LocalDateTime revokedAt) {
    public boolean activeAt(LocalDateTime now) {
        return revokedAt == null && expiry.isAfter(now);
    }

    public String deniedReason() {
        return revokedAt == null ? "ACL_EXPIRED" : "ACL_REVOKED";
    }
}
