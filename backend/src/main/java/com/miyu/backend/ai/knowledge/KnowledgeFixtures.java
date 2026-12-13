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

    // 四项依次表示完整原文、检索用参考问法、首选生成问法和附加测试问法，分别用于候选核对和调用准入。
    private final String text;
    private final String searchQuestion;
    private final String primaryQuestion;
    private final Set<String> additionalQuestions;

    /** 初始化时读取内置资源。缺失或读取失败直接报告部署异常，避免把空文本当作已批准资料。 */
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

    /** 逐字核对正文。用户文件即使与演示资料同名，也只有原文完全相同时才匹配。 */
    static Optional<KnowledgeFixtures> exactMatch(String text) {
        for (var fixture : values()) {
            if (fixture.text.equals(text)) return Optional.of(fixture);
        }
        return Optional.empty();
    }

    /** 未指定批准场景的回环测试使用这份问句集合，真实调用另由 matchesApprovedCase 严格限定。 */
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
