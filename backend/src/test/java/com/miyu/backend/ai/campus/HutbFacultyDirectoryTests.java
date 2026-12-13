package com.miyu.backend.ai.campus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/** 只用合成姓名和校方路径样式验收公开师资索引。 */
class HutbFacultyDirectoryTests {
    private static final String PROFILE = "https://example.hutb.edu.cn/szdw/jsml/content_12345";
    private static final String ENTRY = "示例甲\t示例学院\t" + PROFILE + "\n";
    @TempDir Path temporary;

    /** 仅在归属问题中找到唯一匹配时使用师资索引。 */
    @Test
    void recognizesOnlyAUniqueNameForAffiliationQuestions() throws IOException {
        var directory = directory(ENTRY + ENTRY);

        assertThat(directory.find("示例甲在哪个学院任教？"))
                .hasValue(new HutbFacultyDirectory.Entry("示例甲", "示例学院", PROFILE));
        assertThat(directory.find("示例乙在哪个学院任教？")).isEmpty();
        assertThat(directory.find("示例甲的手机号是什么？")).isEmpty();
    }

    /** 同名对应不同主页时放弃自动选择，避免把两人混为一人。 */
    @Test
    void refusesANameWithDistinctPublicProfiles() throws IOException {
        var directory = directory(ENTRY + "示例甲\t另一学院\thttps://sample.hutb.edu.cn/szdw/content_23456\n");

        assertThat(directory.find("示例甲是哪个学院的老师？")).isEmpty();
    }

    /** 没有可核验的校方主页时跳过该行。 */
    @Test
    void ignoresRowsWithoutAnOfficialFacultyProfile() throws IOException {
        var directory = directory("示例甲\t示例学院\thttps://example.invalid/szdw/content_12345\n"
                + "示例甲\t示例学院\thttps://example.hutb.edu.cn/xw/content_12345\n"
                + "示例甲\t示例资料\t" + PROFILE + "\n"
                + "示例甲\t示例学院\t" + PROFILE + "\t额外字段\n");

        assertThat(directory.find("示例甲老师是什么学院的？")).isEmpty();
    }

    /** 索引不存在或超出读取上限时，仍能安全处理问题。 */
    @Test
    void toleratesMissingOrOversizedIndex() throws IOException {
        var index = temporary.resolve("official.tsv");
        var directory = new HutbFacultyDirectory(index);
        assertThat(directory.find("示例甲老师是什么学院的？")).isEmpty();

        Files.writeString(index, ENTRY + " ".repeat(256 * 1024));
        assertThat(directory.find("示例甲老师是什么学院的？")).isEmpty();
    }

    private HutbFacultyDirectory directory(String content) throws IOException {
        var index = temporary.resolve("official.tsv");
        Files.writeString(index, content);
        return new HutbFacultyDirectory(index);
    }
}
