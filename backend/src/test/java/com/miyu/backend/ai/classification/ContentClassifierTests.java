package com.miyu.backend.ai.classification;

import com.miyu.backend.ai.classification.ContentClassifier.Assessment;
import com.miyu.backend.ai.classification.LocalTextClassification.Fixture;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 纯本机回归。单独核对合成样例、输入边界、规则、业务语境及二者合并。
 * 末项以同一批合成文本分别运行三个方案，标准输出只含集合、序号和枚举，
 * backend/local/classification/evaluate.py 可据此独立汇总各档指标。
 */
class ContentClassifierTests {
    private static final String TXT = "text/plain";
    private static final String PAY = "合成员工甲本月实发工资 12800 元，绩效奖金 2300 元。";
    private static final String BID = "本轮投标尚未开标，内部核定的投标底价为 362 万元。";

    private static Assessment assess(String text) {
        return ContentClassifier.assess(TXT, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void unavailable(Assessment actual, String reason) {
        assertThat(actual).isEqualTo(new Assessment("UNAVAILABLE", null, List.of(reason), null, "content-v1"));
    }

    private static void suggested(String text, String level, String... reasons) {
        var reply = assess(text);
        assertThat(reply.status()).isEqualTo("AVAILABLE");
        assertThat(reply.suggestedSecurityLevel()).isEqualTo(level);
        assertThat(reply.reasonCodes()).containsExactly(reasons);
        assertThat(reply.modelVersion()).isEqualTo("content-v1");
        assertThat(reply.confidence()).isBetween(0, 100);
    }

    /** 不把拒判视作公开。确认过长原件不会只取开头，允许范围内的末行照常分析。 */
    @Test
    void rejectsUnsupportedAndIncompleteInputsWithoutGuessingPublic() {
        unavailable(ContentClassifier.assess("application/pdf", PAY.getBytes(StandardCharsets.UTF_8)), "UNSUPPORTED_MEDIA");
        unavailable(ContentClassifier.assess(TXT, null), "INVALID_TEXT");
        unavailable(ContentClassifier.assess(TXT, new byte[0]), "INVALID_TEXT");
        unavailable(ContentClassifier.assess(TXT, new byte[] {(byte) 0xC3, 0x28}), "INVALID_TEXT");
        unavailable(assess("\ufeff \u200d\t\n"), "INVALID_TEXT");
        unavailable(assess("正文\u0000"), "INVALID_TEXT");
        unavailable(assess("只有合成测试内容"), "LOW_CONFIDENCE");
        unavailable(assess("试验金额 5000 元"), "LOW_CONFIDENCE");
        String start = "官方网站已发布年度服务价格公示。\n";
        String end = "\n" + PAY;
        String full = start + "a".repeat(65_536 - (start + end).getBytes(StandardCharsets.UTF_8).length) + end;
        suggested(full, "RESTRICTED", "PAYROLL_DETAIL");
        unavailable(assess(full + "a"), "TEXT_TOO_LARGE");
    }

    /** 规则按形状判定，不核实名字或号码归属。多次命中不重复，也不把号码带入回执。 */
    @Test
    void appliesRuleFloorWithoutReportingNumbersOrInventingScores() {
        var both = assess("证件 99000020000101000X。合成号码为１３８－００００－００００，备用 +86 138 0000 0000。");
        assertThat(both).isEqualTo(new Assessment("AVAILABLE", "CONFIDENTIAL",
                List.of("MOBILE_PATTERN", "ID_CARD_PATTERN"), null, "content-v1"));
        assertThat(assess("99\u200b000020000101000x").reasonCodes()).containsExactly("ID_CARD_PATTERN");
        assertThat(assess("13800000000").reasonCodes()).containsExactly("MOBILE_PATTERN");
        unavailable(assess("流水 7138000000006 和 89900002000010100026"), "LOW_CONFIDENCE");
        unavailable(assess("138****0000"), "LOW_CONFIDENCE");
    }

    /** 模型未加载时保留结构规则。规则没有命中时清楚说明不可用。 */
    @Test
    void keepsStructuredChecksWhenModelIsUnavailable() {
        unavailable(ContentClassifier.combine(BID, null), "MODEL_UNAVAILABLE");
        assertThat(ContentClassifier.combine("13800000000", null)).isEqualTo(
                new Assessment("AVAILABLE", "CONFIDENTIAL", List.of("MOBILE_PATTERN"), null, "content-v1"));
    }

    /** 不能只看“工资”“投标”等词。招聘薪资、发放流程和个人实发金额有不同的披露范围。 */
    @Test
    void distinguishesWagesFromRecruitmentAndWinningPricesFromSealedBids() {
        suggested("公开招聘保育员的月工资为 4200 元。", "PUBLIC", "PUBLIC_NOTICE");
        suggested("发工资通知", "INTERNAL", "INTERNAL_GUIDE");
        suggested(PAY, "RESTRICTED", "PAYROLL_DETAIL");
        suggested("桥梁工程中标价为 250 万元，招标结果公示中。", "PUBLIC", "PUBLIC_NOTICE");
        suggested("内部培训课程只介绍投标底价的审批流程。", "INTERNAL", "INTERNAL_GUIDE");
        suggested(BID, "RESTRICTED", "BID_FLOOR");
        suggested("获准项目组核对客户合同折扣和采购报价。", "CONFIDENTIAL", "BUSINESS_RECORD");
        suggested("生产主密钥和签名私钥只限安全保管人使用。", "RESTRICTED", "SECRET_CUSTODY");
    }

    /** 公开说明不能抵消规则，机密规则也不能压低其他段落的高度机密结论。 */
    @Test
    void choosesTheHighestSupportedLevelAcrossIndependentSignals() {
        String notice = "展馆周末免费开放，欢迎市民通过官网报名参观。";
        assertThat(assess(notice + "\n13800000000")).isEqualTo(
                new Assessment("AVAILABLE", "CONFIDENTIAL", List.of("MOBILE_PATTERN"), null, "content-v1"));
        suggested(notice + "\n13800000000\n" + PAY, "RESTRICTED", "MOBILE_PATTERN", "PAYROLL_DETAIL");
        suggested("证件 99000020000101000X\n" + BID, "RESTRICTED", "ID_CARD_PATTERN", "BID_FLOOR");
        suggested("说明".repeat(80) + PAY, "RESTRICTED", "PAYROLL_DETAIL");
    }

    /** 原受控接口的四份合成 TXT 仍能按原先指定密级提交，与旧子进程开关无关。 */
    @Test
    void retainsFourControlledFixtureLevels() {
        Map<Fixture, String> expected = Map.of(Fixture.PUBLIC_NOTICE, "PUBLIC", Fixture.INTERNAL_GUIDE, "INTERNAL",
                Fixture.CONFIDENTIAL_RECORD, "CONFIDENTIAL", Fixture.RESTRICTED_POLICY, "RESTRICTED");
        for (var fixture : Fixture.values()) {
            var assessment = ContentClassifier.assess(TXT, fixture.read());
            assertThat(assessment.suggestedSecurityLevel()).isEqualTo(expected.get(fixture));
            assertThat(assessment.confidence()).isBetween(0, 100);
        }
    }

    /** 场景和模板不可跨集合。训练语料的标签是语境类别，开发集和留出集的标签为独立标注的密级。 */
    private static List<String[]> data(String split, Map<String, String> groups, Set<String> templates) throws IOException {
        String suffix = split.equals("train") ? "" : "-" + split;
        String path = "/classification/content-v1" + suffix + ".tsv";
        try (var content = ContentClassifierTests.class.getResourceAsStream(path)) {
            if (content == null) throw new IOException("缺少分级合成数据");
            var rows = new String(content.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(line -> line.split("\t", -1)).toList();
            for (var row : rows) {
                assertThat(row.length).isEqualTo(4);
                assertThat(groups.computeIfAbsent(row[0], unused -> split)).isEqualTo(split);
                assertThat(templates.add(row[1])).isTrue();
                if (suffix.isEmpty()) TextLevelModel.Topic.valueOf(row[2]);
                else TextLevelModel.Level.valueOf(row[2]);
            }
            return rows;
        }
    }

    /**
     * 逐条比较真实生产入口与两个独立构件。同一份输入同时用于三组，未达阈值时保留 NONE。
     * 不在测试中用期望标签修订输出，不因结果不理想删除样本。
     */
    @Test
    void measuresRulesModelAndCombinationOnDisjointSyntheticGroups() throws IOException {
        var groups = new HashMap<String, String>();
        var templates = new HashSet<String>();
        var model = TextLevelModel.load();
        assertThat(model).isNotNull();
        assertThat(data("train", groups, templates)).hasSize(90);
        for (String split : List.of("validation", "holdout")) {
            var rows = data(split, groups, templates);
            assertThat(rows).hasSize(split.equals("validation") ? 38 : 80);
            int index = 0;
            for (var row : rows) {
                String text = ContentClassifier.normalize(row[3]);
                String rule = ContentClassifier.rules(text).isEmpty() ? "NONE" : "CONFIDENTIAL";
                var prediction = model.predict(text);
                String learned = prediction == null ? "NONE" : prediction.topic().level.name();
                var assessment = assess(row[3]);
                String combined = assessment.suggestedSecurityLevel();
                if (combined == null) unavailable(assessment, "LOW_CONFIDENCE");
                System.out.printf("MIYU_CONTENT_EVAL %s %d %s %s %s %s%n",
                        split, ++index, row[2], rule, learned, combined == null ? "NONE" : combined);
            }
        }
    }
}
