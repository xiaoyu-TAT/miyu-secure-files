package com.miyu.backend.ai.classification;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.miyu.backend.ai.classification.ContentClassifier.Assessment;
import java.util.List;

/**
 * 只供待上传文件的建议接口返回。前五项沿用原始评估，写入时仍由 LevelPolicy
 * 根据文件重新计算 Assessment，不允许接收或持久化本响应中的试用结果。
 */
public record FileLevelAdvice(
        String status, String suggestedSecurityLevel, List<String> reasonCodes,
        Integer confidence, String modelVersion,
        @JsonInclude(JsonInclude.Include.NON_NULL) ResearchPreview researchPreview) {

    /** 关闭试用或文件不符合条件时省略附加项，旧客户端仍收到原来的五项。 */
    FileLevelAdvice(Assessment original, ResearchPreview preview) {
        this(original.status(), original.suggestedSecurityLevel(), original.reasonCodes(),
                original.confidence(), original.modelVersion(), preview);
    }

    /** 试用版只返回校验过的固定类别。未能判断时保留版本，密级为空且不提供依据。 */
    public record ResearchPreview(String status, String suggestedSecurityLevel,
                                  List<String> reasonCodes, String modelVersion) {
        public ResearchPreview {
            reasonCodes = List.copyOf(reasonCodes);
        }
    }
}
