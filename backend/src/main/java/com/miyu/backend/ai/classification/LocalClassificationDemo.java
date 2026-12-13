package com.miyu.backend.ai.classification;

import java.util.UUID;

/**
 * 本地分级模拟器。输入是有限的合成场景，输出完全由固定映射决定。
 * 此类型没有文件、抽取器、模型或网络客户端依赖。
 */
public final class LocalClassificationDemo {
    private LocalClassificationDemo() {}

    /** 上传页可选的四种合成场景和一个不可用场景，后者用于演示手动选级。 */
    public enum Sample {
        PUBLIC_NOTICE, INTERNAL_GUIDE, CONFIDENTIAL_RECORD, RESTRICTED_POLICY, UNAVAILABLE
    }

    /** 由分级服务传入本次请求号和用户所选场景。每次返回相同的密级映射，演示失败时保留请求号供审计关联。 */
    public static ClassificationSuggestion advise(UUID requestId, Sample sample) {
        return switch (sample) {
            case PUBLIC_NOTICE -> available(requestId, "PUBLIC", "合成场景标记为面向公众的公告。");
            case INTERNAL_GUIDE -> available(requestId, "INTERNAL", "合成场景标记为企业内部使用的指南。");
            case CONFIDENTIAL_RECORD -> available(requestId, "CONFIDENTIAL", "合成场景标记为仅限获准成员查阅的业务记录。");
            case RESTRICTED_POLICY -> available(requestId, "RESTRICTED", "合成场景标记为访问范围严格受限的材料。");
            case UNAVAILABLE -> new ClassificationSuggestion(requestId, "LOCAL_MOCK", "UNAVAILABLE", null,
                    "暂时无法给出建议，请手动选择文件密级。", null, null);
        };
    }

    private static ClassificationSuggestion available(UUID requestId, String level, String reason) {
        return new ClassificationSuggestion(requestId, "LOCAL_MOCK", "AVAILABLE", level, reason, null, null);
    }
}
