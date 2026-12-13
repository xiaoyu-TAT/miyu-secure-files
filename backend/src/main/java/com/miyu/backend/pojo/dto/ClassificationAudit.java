package com.miyu.backend.pojo.dto;

import com.miyu.backend.ai.classification.LocalTextClassification;
import java.time.LocalDateTime;
import java.util.UUID;

/** 文件分级审计的补充字段。最终密级由上传者确认，关联编号只用于追溯。 */
public record ClassificationAudit(String status, String confirmedLevel, UUID suggestionRequest,
                                   LocalTextClassification.Fixture fixture, LocalDateTime expiresAt) {}
