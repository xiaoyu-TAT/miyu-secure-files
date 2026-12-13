package com.miyu.backend.ai.campus;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 测试数据使用合成教师资料。 */
class HutbFacultyProfileTests {
    private static final String PROFILE = "https://example.hutb.edu.cn/szdw/yjsds/content_12345";

    /** 从合成归属问题中识别与已核验资料一致的姓名。 */
    @ParameterizedTest
    @ValueSource(strings = {"示例甲老师是什么学院的？", "示例甲是哪个学院的老师", "示例甲老师在哪个学院任教",
            "请问，湖南工商大学的示例甲教授属于哪个院系？", "示例甲的所属学院是哪里？"})
    void recognizesTheVerifiedPersonInAnAffiliationQuestion(String question) {
        assertThat(HutbFacultyProfile.matchedName(question, profile("示例甲（公开师资）", "示例甲_师资队伍", PROFILE)))
                .hasValue("示例甲");
    }

    /** 不同姓名或不同意图不能复用同一条归属结论。 */
    @ParameterizedTest
    @ValueSource(strings = {"示例乙老师是什么学院的？", "示例甲乙老师是什么学院的？", "另一所大学的示例甲是哪个学院的？",
            "示例甲老师的邮箱是哪个？", "示例甲老师住在哪里？", "示例甲老师是哪个学院的？顺便查他的邮箱。",
            "示例甲和示例乙是哪个学院的？", "介绍一下示例甲老师的履历"})
    void refusesDifferentPeopleAndOtherIntents(String question) {
        assertThat(HutbFacultyProfile.matchedName(question, profile("示例甲（公开师资）", "示例甲_师资队伍", PROFILE)))
                .isEmpty();
    }

    /** 主题与两处标题中的姓名都必须匹配，避免只凭词语重合认定身份。 */
    @Test
    void requiresTheProfileTopicAndTheSameNameInBothTitles() {
        assertThat(HutbFacultyProfile.name(profile("示例甲(公开师资)", "示例甲 教师简介", PROFILE))).hasValue("示例甲");
        assertThat(HutbFacultyProfile.name(profile("示例甲（公开师资）", "示例甲乙_师资队伍", PROFILE))).isEmpty();
        assertThat(HutbFacultyProfile.name(profile("示例甲（公开师资）", "示例乙_师资队伍", PROFILE))).isEmpty();
        assertThat(HutbFacultyProfile.name(profile("示例甲（普通资料）", "示例甲_师资队伍", PROFILE))).isEmpty();
        assertThat(HutbFacultyProfile.name(profile("示例甲（公开师资）", "示例甲_公示", "https://hutb.edu.cn/xw/content_123")))
                .isEmpty();
        assertThat(HutbFacultyProfile.isProfile(new HutbCorpus.Document("示例甲（公开师资）", "教务",
                List.of(), List.of(), List.of()))).isFalse();
    }

    /** 核对师资文章的安全来源和页面类型。 */
    @ParameterizedTest
    @ValueSource(strings = {"https://hutb.edu.cn/szdw/content_123", "https://example.hutb.edu.cn/jsdw/szjs/content_123.html",
            "https://example.hutb.edu.cn/szdw2/szdw3/content_123"})
    void acceptsOnlySecureFacultyArticles(String url) {
        assertThat(HutbFacultyProfile.isOfficialProfile(url)).isTrue();
    }

    /** 排除无法定位到正式师资文章的地址。 */
    @ParameterizedTest
    @ValueSource(strings = {"http://hutb.edu.cn/szdw/content_123", "https://hutb.edu.cn.example.invalid/szdw/content_123",
            "https://example.invalid@hutb.edu.cn/szdw/content_123", "https://hutb.edu.cn:8443/szdw/content_123",
            "https://hutb.edu.cn/szdw/content_123?next=https://example.invalid", "https://hutb.edu.cn/szdw/content_123#123",
            "https://hutb.edu.cn/szdw/../xw/content_123", "https://hutb.edu.cn/xygg/szdw/content_123",
            "https://hutb.edu.cn/szdw/", "https://hutb.edu.cn/szdw/faculty.html"})
    void rejectsUrlsThatDoNotIdentifyAnOfficialFacultyArticle(String url) {
        assertThat(HutbFacultyProfile.isOfficialProfile(url)).isFalse();
    }

    private static HutbCorpus.Document profile(String title, String sourceTitle, String url) {
        return new HutbCorpus.Document(title, "公开师资", List.of("示例甲老师是什么学院的？"), List.of("示例甲任教于合成学院。"),
                List.of(new HutbCorpus.Source(sourceTitle, url, "2026-01-01", "教师院系归属", "2026-01-02", "合成测试", "合成测试")));
    }
}
