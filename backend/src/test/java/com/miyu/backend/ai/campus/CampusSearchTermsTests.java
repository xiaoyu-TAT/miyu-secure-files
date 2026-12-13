package com.miyu.backend.ai.campus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用合成问题验证公开联网查询的关键词清洗与长度。 */
class CampusSearchTermsTests {
    @ParameterizedTest
    @CsvSource(value = {
            "校园网|校园网",
            "校园网怎么连接？|怎么连接"
    }, delimiter = '|')
    /** 未指明学校的校园问题使用当前学校补全上下文。 */
    void addsCampusContextToAnUnqualifiedCampusQuestion(String question, String detail) {
        assertThat(CampusSearchTerms.from(question, null).orElseThrow().text()).contains("湖南工商大学", detail);
    }

    /** 清洗招生问题时保留年份和查询对象，避免混淆不同批次。 */
    @Test
    void retainsTheYearAndSubjectOfAnAdmissionsQuestion() {
        assertThat(CampusSearchTerms.from("２０２６年本科招生章程", null).orElseThrow().text())
                .contains("2026年", "本科招生章程");
    }

    /** 从混合问题保留可公开检索的词，移除私人信息。 */
    @Test
    void keepsUsableTermsFromAnOpenQuestionAndRemovesPrivateValues() {
        String question = "欧洲铁路通票如何使用？学号：0000123456 邮箱 demo-person@example.invalid 密码是Synthetic-Example "
                + "https://invalid.example/private?code=SyntheticSecret";
        String query = CampusSearchTerms.from(question, null).orElseThrow().text();

        assertThat(query).contains("欧洲铁路通票").doesNotContain("0000123456", "demo-person@example.invalid",
                "Synthetic-Example", "synthetic-example", "invalid.example", "SyntheticSecret", "syntheticsecret");
    }

    /** 用户明确指定其他高校时，保留问题中的学校。 */
    @Test
    void explicitlyNamedOtherUniversitiesAreNotReplacedByTheCurrentWorkspace() {
        assertThat(CampusSearchTerms.from("北京大学哪年建校", null).orElseThrow().text())
                .contains("北京大学", "建校").doesNotContain("湖南工商大学");
    }

    /** 普通开放问题无需先命中某个内置专题。 */
    @Test
    void anUnrecognizedTopicCanSearch() {
        assertThat(CampusSearchTerms.from("土星环为什么出现？", null).orElseThrow().text())
                .contains("土星环").doesNotContain("湖南工商大学");
    }

    /** 清洗后无有效关键词就停止，避免发送空查询。 */
    @ParameterizedTest
    @ValueSource(strings = {"https://www.invalid.example/校园网", "demo-person@example.invalid", "学号：0000123456", "？！"})
    void providesNoQueryWhenCleaningRemovesAllUsefulTerms(String question) {
        assertThat(CampusSearchTerms.from(question, null)).isEmpty();
    }

    /** 按 Unicode 码点检查长度边界，避免截断成半个字符。 */
    @Test
    void limitsTheQueryInUnicodeCodePointsWithoutBreakingCharacters() {
        String longQuestion = "土星环" + "𠀋".repeat(150);
        String query = CampusSearchTerms.from(longQuestion, null).orElseThrow().text();

        assertThat(query).startsWith("土星环");
        assertThat(query.codePointCount(0, query.length())).isLessThanOrEqualTo(128);
        assertThat(query.codePoints().noneMatch(codePoint -> codePoint >= 0xd800 && codePoint <= 0xdfff)).isTrue();
    }
}
