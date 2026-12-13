package com.miyu.backend.ai.classification;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 用合成场景检查建议结果，演示服务不可用时不能替用户确认密级。 */
class LocalClassificationDemoTests {

    /** 逐个核对合成场景的预定密级，避免把演示结果当成通用分类能力。 */
    @Test
    void returnsOnlyTheFixedRecommendationOfEachSyntheticScenario() {
        UUID request = UUID.randomUUID();
        var expected = Map.of(
                LocalClassificationDemo.Sample.PUBLIC_NOTICE, "PUBLIC",
                LocalClassificationDemo.Sample.INTERNAL_GUIDE, "INTERNAL",
                LocalClassificationDemo.Sample.CONFIDENTIAL_RECORD, "CONFIDENTIAL",
                LocalClassificationDemo.Sample.RESTRICTED_POLICY, "RESTRICTED");
        expected.forEach((sample, level) -> {
            var first = LocalClassificationDemo.advise(request, sample);
            assertThat(first).isEqualTo(LocalClassificationDemo.advise(request, sample));
            assertThat(first.requestId()).isEqualTo(request);
            assertThat(first.source()).isEqualTo("LOCAL_MOCK");
            assertThat(first.status()).isEqualTo("AVAILABLE");
            assertThat(first.suggestedSecurityLevel()).isEqualTo(level);
        });
    }

    /** 服务不可用时保持建议为空，由上传者确认密级。 */
    @Test
    void unavailableScenarioReturnsNoClassification() {
        var unavailable = LocalClassificationDemo.advise(UUID.randomUUID(), LocalClassificationDemo.Sample.UNAVAILABLE);
        assertThat(unavailable.status()).isEqualTo("UNAVAILABLE");
        assertThat(unavailable.suggestedSecurityLevel()).isNull();
        assertThat(unavailable.reason()).contains("手动选择");
    }
}
