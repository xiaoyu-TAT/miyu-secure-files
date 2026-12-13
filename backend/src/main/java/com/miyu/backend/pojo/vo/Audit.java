package com.miyu.backend.pojo.vo;

import java.util.UUID;

/** 按单个文件追溯的审计摘要，只返回请求与授权的关联字段。 */
public record Audit(UUID requestId, String action, String outcome, String reasonCode, UUID accessRequestId, UUID grantId) {}
