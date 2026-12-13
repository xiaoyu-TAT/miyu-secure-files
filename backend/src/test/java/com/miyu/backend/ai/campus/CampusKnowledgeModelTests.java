package com.miyu.backend.ai.campus;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证模型输出只允许指向本轮事实条目，事实文本和最终引用由调用方组装。 */
class CampusKnowledgeModelTests {
    private final JsonMapper json = JsonMapper.builder().build();

    /** 问题已指定校区或地址时，排除与该限制不符的候选事实。 */
    @Test
    void explicitAddressesAndCampusesNarrowTheFactChoices() {
        var facts = List.of("合成南校区位于示例路123号。", "合成北校区位于示例路27号。");

        assertThat(CampusKnowledgeModel.eligibleFacts("示例路 27 号是哪个校区？", facts)).containsExactly(2);
        assertThat(CampusKnowledgeModel.eligibleFacts("南校区在哪？", facts)).containsExactly(1);
        assertThat(CampusKnowledgeModel.eligibleFacts("南校区和北校区分别在哪？", facts)).containsExactly(1, 2);
        assertThat(CampusKnowledgeModel.eligibleFacts("有哪些校区？", facts)).containsExactly(1, 2);
    }

    /** 位置问题未指定校区时，不能只留下任意一个校区。 */
    @Test
    void aGeneralLocationQuestionKeepsAvailableCampusOptions() {
        var facts = List.of("南校区示例大厅可以打印。", "北校区示例楼可以打印。");

        assertThat(CampusKnowledgeModel.retainCampusOptions("证明去哪办？", facts, List.of(1, 2), List.of(2)))
                .containsExactly(2, 1);
        assertThat(CampusKnowledgeModel.retainCampusOptions("北校区的证明去哪办？", facts, List.of(2), List.of(2)))
                .containsExactly(2);
    }

    /** 多个有效事实编号按模型给出的次序还原。 */
    @Test
    void validSelectionPreservesTheModelOrder() {
        var selection = CampusKnowledgeModel.parseSelection(json, bytes("\n[3, 1]\n"), 3);

        assertThat(selection.state()).isEqualTo("LOCAL_MODEL");
        assertThat(selection.indices()).containsExactly(3, 1);
    }

    /** 空选择表示当前材料不足，避免自动使用第一条事实。 */
    @Test
    void emptySelectionIsAnExplicitInsufficiencyResult() {
        var selection = CampusKnowledgeModel.parseSelection(json, bytes("[]"), 3);

        assertThat(selection.state()).isEqualTo("LOCAL_MODEL");
        assertThat(selection.indices()).isEmpty();
    }

    /** 拒绝本轮未提供的事实编号，避免跨问题引用。 */
    @Test
    void rejectsAnIndexAbsentFromThisTurn() {
        var selection = CampusKnowledgeModel.parseSelection(json, bytes("[2]"), 1);

        assertThat(selection.state()).isEqualTo("FALLBACK");
        assertThat(selection.indices()).isEmpty();
    }

    /** 检查输出结构和数量上限，排除越界编号或自由文本。 */
    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{}", "[1, 1]", "[-1]", "[0]", "[6]", "[1.5]", "[\"1\"]",
            "[4294967297]", "[1, 2, 3, 4]", "[1][2]", "[1] 附加答案"})
    void rejectsAnythingOutsideTheBoundedIdArray(String output) {
        var selection = CampusKnowledgeModel.parseSelection(json, bytes(output), 5);

        assertThat(selection.state()).isEqualTo("FALLBACK");
        assertThat(selection.indices()).isEmpty();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
