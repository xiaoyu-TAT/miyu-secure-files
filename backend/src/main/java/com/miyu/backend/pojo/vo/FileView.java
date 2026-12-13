package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 文件列表及详情。权限来自当前账号，指定申请人只对所有者可见。 */
public record FileView(UUID id, UUID parentId, String name, String kind, Long sizeBytes, String mediaType,
                UUID departmentId, String departmentName, User owner, String securityLevel, boolean encrypted,
                UUID currentVersionId, boolean favorite, List<String> permissions, Instant createdAt, Instant updatedAt,
                String sha256, String integrityStatus, boolean previewAvailable, UUID requestApplicantId) {}
