package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 文件直接授权明细，保留授权来源与生效时间。 */
public record AclView(UUID id, String subjectType, UUID subjectId, String subjectName, List<String> permissions,
               String source, UUID sourceFileId, boolean inheritable, String status, UUID accessRequestId,
               Instant createdAt, Instant revokedAt, Instant expiresAt) {}
