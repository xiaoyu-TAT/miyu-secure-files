package com.miyu.backend.ai.classification;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LocalClassificationDemoTests {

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

    @Test
    void unavailableScenarioReturnsNoClassification() {
        var unavailable = LocalClassificationDemo.advise(UUID.randomUUID(), LocalClassificationDemo.Sample.UNAVAILABLE);
        assertThat(unavailable.status()).isEqualTo("UNAVAILABLE");
        assertThat(unavailable.suggestedSecurityLevel()).isNull();
        assertThat(unavailable.reason()).contains("手动选择");
    }
}
