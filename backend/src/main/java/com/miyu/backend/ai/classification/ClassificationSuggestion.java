package com.miyu.backend.ai.classification;

import java.time.Instant;
import java.util.UUID;

/** 用户可见的分级建议。说明来自固定文案，模型只提供允许列表内的密级。 */
public record ClassificationSuggestion(UUID requestId, String source, String status, String suggestedSecurityLevel,
                                       String reason, String modelVersion, Instant expiresAt) {}
