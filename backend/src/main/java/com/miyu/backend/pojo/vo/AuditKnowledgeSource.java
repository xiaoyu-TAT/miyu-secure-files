package com.miyu.backend.pojo.vo;

import java.util.UUID;

/** 审计时使用的文件与版本编号，不携带原文。 */
public record AuditKnowledgeSource(UUID fileId, UUID versionId) {}
