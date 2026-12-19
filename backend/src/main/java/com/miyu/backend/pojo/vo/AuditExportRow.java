package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 仅供导出使用的列集合。与屏幕明细分离，避免将显示名、IP、文件名或任何自由文本带进附件。
 * 申请和授权编号各有两组，因为下载和查看可能分别来自不同批复。
 */
public record AuditExportRow(
        UUID id, Instant occurredAt, String category, String action, String outcome, String risk, String reasonCode,
        UUID actorId, UUID subjectId, UUID targetId, UUID requestId, UUID accessRequestId, UUID aclId,
        UUID viewAccessRequestId, UUID viewAclId, UUID versionId, UUID sourceVersionId, Integer previewPage,
        UUID shareId, UUID checkId, UUID alertId, List<String> permissions, Instant expiresAt,
        String policyRoleId, Long policyVersion, UUID classificationRequestId, Integer exportRows
) {}
