package com.miyu.backend.pojo.dto;

import com.miyu.backend.ai.classification.LocalTextClassification;
import java.time.LocalDateTime;
import java.util.UUID;

/** 文件分级审计的补充字段。最终密级由上传者确认，关联编号只用于追溯。 */
public record ClassificationAudit(
        String status,                           // 建议状态，AVAILABLE 可用、UNAVAILABLE 不可用、NOT_REQUESTED 未请求
        String confirmedLevel,                   // 上传者确认的最终密级，仅请求建议时尚未确定
        UUID suggestionRequest,                  // 上传引用的那次分级建议请求号，未采用建议流程时为空
        LocalTextClassification.Fixture fixture, // 生成本机建议所用的内置样例，供上传时比对文件内容
        LocalDateTime expiresAt                  // 本机样例建议的失效时间（UTC），到时不能再关联上传
) {}
