package com.miyu.backend.ai.classification;

import java.time.Instant;
import java.util.UUID;

/** 用户可见的分级建议。说明来自固定文案，模型只提供允许列表内的密级。 */
public record ClassificationSuggestion(
        // 建议的来源和执行结果
        UUID requestId, // 本次建议请求的追踪号，上传时据此关联原审计记录
        String source, // 建议来源，LOCAL_MOCK 为固定场景，LOCAL_MODEL 为本机推理
        String status, // AVAILABLE 表示可供参考，UNAVAILABLE 提示用户手动选择
        String suggestedSecurityLevel, // 建议的文件密级，不可用时为空，上传者另行确认最终密级
        String reason, // 页面展示的固定说明，避免直接展示模型输出

        // 本机模型专用的版本和有效期
        String modelVersion, // 本机分类器版本，固定场景没有模型版本
        Instant expiresAt // 允许上传关联本机建议的截止时间，固定场景为空
) {}
