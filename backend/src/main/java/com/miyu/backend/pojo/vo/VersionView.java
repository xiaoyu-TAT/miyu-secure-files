package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/** 版本历史只包含可公开的登记信息。历史恢复建立新编号，restoreFromId 保留原版关联。 */
public record VersionView(UUID id, int number, User uploadedBy, Instant createdAt, long sizeBytes, String note,
                          String sha256, boolean current, UUID restoreFromId, String integrityStatus) {}
