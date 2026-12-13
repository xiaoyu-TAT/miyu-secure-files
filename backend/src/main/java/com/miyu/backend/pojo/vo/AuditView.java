package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 审计事件查询结果。按业务编号关联申请、授权、分享、分级和知识库来源。 */
public record AuditView(UUID id, String category, String action, String actorName, String targetName, String sourceIp,
                 Instant occurredAt, String outcome, String risk, UUID requestId, String detail, UUID actorId,
                 UUID targetId, UUID accessRequestId, UUID aclId, UUID shareId, UUID subjectId, String reasonCode,
                 List<String> permissions, Instant expiresAt, String classificationStatus,
                 String confirmedSecurityLevel, UUID classificationRequestId, String knowledgeScope,
                 List<AuditKnowledgeSource> knowledgeSources, String policyRoleId, Long policyVersion, List<String> policyMenus) {}
