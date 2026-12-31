package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/** 所有者核对当前取回版本及整份销毁范围。只含业务编号，不暴露原件定位符或存储位置。 */
public record ArchivedFile(UUID fileId, String name, String securityLevel, int versionNumber,
                           Instant retentionUntil, Instant archivedAt, UUID versionId,
                           int versionCount, long totalBytes, String destructionStatus) {}
