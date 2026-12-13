package com.miyu.backend.ai.campus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/** 验收校方机构目录的本机覆盖、回退和歧义处理。 */
class HutbOrganizationDirectoryTests {
    private static final String EXAMPLE = "示例学院\thttps://example.hutb.edu.cn/\n";

    @TempDir Path temporary;

    /** 核对唯一机构名及公开的组合名称均能正确识别。 */
    @Test
    void readsUniqueOrganizationsAndTheirPublishedCompoundNames() throws IOException {
        var directory = load(EXAMPLE + EXAMPLE + "示例事务部（学术服务中心）\thttps://example.hutb.edu.cn/office\n");

        assertThat(directory.find("示例学院官网在哪里？"))
                .hasValue(new HutbOrganizationDirectory.Entry("示例学院", "https://example.hutb.edu.cn/"));
        assertThat(directory.find("学术服务中心地址"))
                .hasValue(new HutbOrganizationDirectory.Entry("示例事务部（学术服务中心）", "https://example.hutb.edu.cn/office"));
        assertThat(directory.find("另一所学院")).isEmpty();
    }

    /** 命中多个机构或官方链接互相冲突时不推断唯一结果。 */
    @Test
    void declinesMultipleOrganizationsAndConflictingOfficialLinks() throws IOException {
        var directory = load(EXAMPLE + "样例学院\thttps://sample.hutb.edu.cn/\n"
                + "冲突学院\thttps://example.hutb.edu.cn/a\n冲突学院\thttps://sample.hutb.edu.cn/b\n");

        assertThat(directory.find("示例学院和样例学院哪个好？")).isEmpty();
        assertThat(directory.find("冲突学院简介")).isEmpty();
    }

    /** 缺少本机覆盖文件或内容无效时回退到随项目提供的目录快照。 */
    @Test
    void usesBundledSnapshotForMissingOrInvalidOverride() throws IOException {
        var bundled = new HutbOrganizationDirectory(temporary.resolve("missing.tsv"));
        var invalid = load(EXAMPLE + "伪造机构\thttps://hutb.edu.cn.example.invalid/\n");

        assertThat(bundled.find("湖工商计院官网"))
                .hasValue(new HutbOrganizationDirectory.Entry("计算机学院", "https://cee.hutb.edu.cn/"));
        assertThat(invalid.find("湖工商计院官网")).isEqualTo(bundled.find("湖工商计院官网"));
        assertThat(invalid.find("示例学院")).isEmpty();
        assertThat(bundled.find("设计院官网")).isEmpty();
    }

    private HutbOrganizationDirectory load(String contents) throws IOException {
        return new HutbOrganizationDirectory(Files.writeString(temporary.resolve("official.tsv"), contents));
    }
}
