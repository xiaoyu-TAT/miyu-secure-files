package com.miyu.backend.ai.knowledge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** 只给与内置原文完全相同的合成资料附加检索问题和允许生成的问句。 */
enum KnowledgeFixtures {
    MATERIALS("reimbursement-materials.txt", "垫付费用后领取退款要出示哪些票据？",
            "垫付费用后要准备什么凭证？", "报销需要哪些材料？"),
    TIMING("reimbursement-timing.txt", "什么时候可以受理报销？", "什么时候可以办理费用申领？");

    private final String text;
    private final String searchQuestion;
    private final String primaryQuestion;
    private final Set<String> additionalQuestions;

    KnowledgeFixtures(String filename, String searchQuestion, String primaryQuestion, String... additionalQuestions) {
        this.searchQuestion = searchQuestion;
        this.primaryQuestion = primaryQuestion;
        this.additionalQuestions = Set.of(additionalQuestions);
        try (var source = getClass().getResourceAsStream("/knowledge/" + filename)) {
            if (source == null) throw new IllegalStateException("缺少合成知识库资料");
            this.text = new String(source.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    static Optional<KnowledgeFixtures> exactMatch(String text) {
        for (var fixture : values()) {
            if (fixture.text.equals(text)) return Optional.of(fixture);
        }
        return Optional.empty();
    }

    boolean allowsQuestion(String question) {
        return primaryQuestion.equals(question) || additionalQuestions.contains(question);
    }

    /** 第一次真实联调只开放约定的一对问句和资料。资料命中其他范围时仍可以本机摘取。 */
    boolean matchesApprovedCase(String approvedCase, String question, List<String> items) {
        // 文件资源的后续修改不能自动扩大这次获准发送的短条目。
        return this == MATERIALS && "REIMBURSEMENT_MATERIALS".equals(approvedCase) && primaryQuestion.equals(question)
                && items.equals(List.of("合成申请单", "合成收据", "项目编号 ZX-42"));
    }

    String searchQuestion() { return searchQuestion; }
}
