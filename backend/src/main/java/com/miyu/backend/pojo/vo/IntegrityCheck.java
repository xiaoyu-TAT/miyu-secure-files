package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/** 仅返回任务元数据。通过验证后才可将实际摘要标为与登记摘要一致，不返回未受信任的内容。 */
public record IntegrityCheck(UUID id, UUID fileId, UUID versionId, UUID requestedBy, String status,
                             int attempts, String reasonCode, UUID alertId, String expectedSha256,
                             String actualSha256, Instant createdAt, Instant finishedAt) {}
