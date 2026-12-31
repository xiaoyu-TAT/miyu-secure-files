package com.miyu.backend.search.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * 对照授权批次、原文词项和向量的组合。这里把授权集作为输入；数据库是否正确计算授权另做联调。
 * 所有向量是刻意构造的方向，用来验证向量排序确实生效，而不是隐式调用某个在线模型。
 */
class LocalIndexTests {
    private static final UUID A = new UUID(0, 1);
    private static final UUID B = new UUID(0, 2);
    private static final UUID C = new UUID(0, 3);

    @Test void unauthorizedDocumentsCannotAffectScoresOrCrowdOutAllowedResults() {
        try (var index = new LocalIndex()) {
            index.put(A, parts("采购合同规定延期交付的赔偿办法"), List.of(vector(0.8f, 0.6f)));
            var before = index.search(Set.of(A), "延期赔偿", vector(1, 0), 1);
            assertEquals(A, before.getFirst().generation());
            // 一份无权长文占用 80 个高分段，超过本次窗口。若先在全库取前 32 名，再过滤，A 将消失。
            var hidden = IntStream.rangeClosed(1, 80).mapToObj(i -> new Part(i, "第" + i + "段", "延期赔偿")).toList();
            index.put(B, hidden, hidden.stream().map(part -> vector(1, 0)).toList());
            assertEquals(before, index.search(Set.of(A), "延期赔偿", vector(1, 0), 1));
            assertEquals(B, index.search(Set.of(B), "延期赔偿", vector(1, 0), 1).getFirst().generation());
            assertTrue(index.search(Set.of(), "延期赔偿", vector(1, 0), 20).isEmpty());
            assertTrue(index.search(Set.of(C), "延期赔偿", vector(1, 0), 20).isEmpty());
            assertEquals(before, index.search(Set.of(A, C), "延期赔偿", vector(1, 0), 1));
            assertTrue(index.search(Set.of(A), "延期赔偿", null, 0).isEmpty());
        }
    }

    @Test void localOnlyUsesTextWhileSemanticCanRecallWithoutSharedTerms() {
        try (var index = new LocalIndex()) {
            float[] first = vector(4, 3);
            index.put(A, parts("因未按期到货而扣除部分价款"), List.of(first));
            index.put(B, parts("轮休安排"), List.of(vector(0, 1)));
            index.put(C, parts("交付清单"), List.of(vector(-1, 0)));
            first[0] = -4;
            var scope = Set.of(A, B, C);
            assertTrue(index.search(scope, "迟到代价", null, 10).isEmpty());
            var hits = index.search(scope, "迟到代价", vector(2, 0), 10);
            assertEquals(List.of(A), hits.stream().map(Hit::generation).toList());
            assertEquals("第1段", hits.getFirst().part().location());
            assertTrue(index.search(Set.of(B, C), "迟到代价", vector(1, 0), 10).isEmpty());
            assertTrue(index.search(scope, "迟到代价", new float[]{1, 0, 0}, 10).isEmpty());
            index.put(A, parts("因未按期到货而扣除部分价款"), List.of());
            assertTrue(index.search(scope, "迟到代价", vector(1, 0), 10).isEmpty());
            assertEquals(A, index.search(scope, "到货", null, 1).getFirst().generation());
        }
    }

    @Test void queryUsesSynonymsAndLiteralTermsWithoutExposingLuceneSyntax() {
        try (var index = new LocalIndex()) {
            index.put(A, parts("逾期赔偿办法", "逾期赔偿期限"), List.of());
            index.put(B, parts("采购协议约定延期交货需要支付违约金"), List.of());
            var hits = index.search(Set.of(A, B), "逾期赔偿", null, 3);
            assertEquals(List.of(A, B, A), hits.stream().map(Hit::generation).toList());
            assertEquals(2, hits.getLast().part().number());
            assertEquals(B, index.search(Set.of(B), "合同赔付", null, 3).getFirst().generation());
            assertTrue(index.search(Set.of(A, B), "*:*", null, 3).isEmpty());
            assertTrue(index.search(Set.of(A, B), "请帮我查找哪些", null, 3).isEmpty());
            assertTrue(index.search(Set.of(A), "采购", null, 3).isEmpty());
            var personal = parts("号码13800000000已录入");
            index.put(C, personal, List.of());
            var found = index.search(Set.of(C), "13800000000", null, 1);
            assertEquals(personal.getFirst(), found.getFirst().part());
            assertFalse(Redaction.maskParts(personal).getFirst().text().contains("13800000000"));
        }
    }

    /** “查询”既能引出问题，也可能就是员工要找的关键词。只允许在本次可读的批次内找原词。 */
    @Test void literalKeywordsSurviveWhenOnlyFillersRemain() {
        try (var index = new LocalIndex()) {
            index.put(A, parts("征信查询登记表", "资料查找流程"), List.of());
            index.put(B, parts("站内搜索操作手册"), List.of());
            index.put(C, parts("交货延期赔偿标准"), List.of());
            var readable = Set.of(A, B, C);
            assertEquals(List.of(A), index.search(readable, "查询", null, 5).stream().map(Hit::generation).toList());
            assertEquals(List.of(B), index.search(readable, " 搜索？ ", null, 5).stream().map(Hit::generation).toList());
            assertEquals(2, index.search(readable, "查找", null, 5).getFirst().part().number());
            assertTrue(index.search(Set.of(B, C), "查询", null, 5).isEmpty());
            assertTrue(index.search(Set.of(), "搜索", null, 5).isEmpty());

            // 普通问句仍去掉引导词，不让操作手册或登记表挤到相关合同前面。空泛问法不做全库匹配。
            var expected = index.search(readable, "延期赔偿", null, 5);
            assertEquals(List.of(C), expected.stream().map(Hit::generation).toList());
            assertEquals(expected, index.search(readable, "请帮我查询延期赔偿", null, 5));
            assertTrue(index.search(readable, "请帮我查找哪些", null, 5).isEmpty());
        }
    }

    @Test void failedBuildKeepsPreviousGenerationAndSuccessfulReplaceClearsOldTerms() {
        try (var index = new LocalIndex()) {
            assertFalse(index.contains(A));
            index.put(A, parts("原有交期"), List.of());
            var saved = index.search(Set.of(A), "交期", null, 10);
            index.put(A, parts("原有交期"), List.of());
            assertTrue(index.contains(A));
            assertEquals(saved, index.search(Set.of(A), "交期", null, 10));
            assertThrows(IllegalArgumentException.class,
                    () -> index.put(A, List.of(new Part(2, "第2段", "不完整")), List.of()));
            assertThrows(IllegalArgumentException.class, () -> index.put(A, parts("新约定", "新交期"), List.of(vector(1, 0))));
            assertThrows(IllegalArgumentException.class,
                    () -> index.put(A, parts("新约定", "新交期"), List.of(vector(1, 0), new float[]{1, 0, 0})));
            for (var invalid : List.of(new float[0], new float[4097], vector(0, 0),
                    vector(Float.NaN, 1), vector(1, Float.POSITIVE_INFINITY))) {
                assertThrows(IllegalArgumentException.class, () -> index.put(A, parts("新约定"), List.of(invalid)));
                assertThrows(IllegalArgumentException.class, () -> index.search(Set.of(A), "交期", invalid, 5));
            }
            assertEquals(saved, index.search(Set.of(A), "交期", null, 10));
            index.put(A, parts("更新条款"), List.of());
            assertTrue(index.search(Set.of(A), "交期", null, 10).isEmpty());
            assertEquals(1, index.search(Set.of(A), "更新", null, 10).size());
            index.drop(A);
            index.drop(A);
            assertFalse(index.contains(A));
            assertTrue(index.search(Set.of(A), "更新", null, 10).isEmpty());
        }
    }

    @Test void entireBatchIsVisibleEvenDuringConcurrentReplacement() throws Exception {
        var start = new CyclicBarrier(2);
        var index = new LocalIndex();
        try (index; var workers = Executors.newFixedThreadPool(2)) {
            index.put(A, parts("甲合同正文", "甲合同附件"), List.of());
            var writer = workers.submit(() -> {
                for (int round = 0; round < 12; round++) {
                    start.await(10, TimeUnit.SECONDS);
                    String marker = round % 2 == 0 ? "乙" : "甲";
                    index.put(A, parts(marker + "合同正文", marker + "合同附件"), List.of());
                }
                return true;
            });
            for (int round = 0; round < 12; round++) {
                start.await(10, TimeUnit.SECONDS);
                var batch = index.search(Set.of(A), "合同", null, 10);
                assertEquals(2, batch.size());
                assertEquals(1, batch.stream().map(hit -> hit.part().text().substring(0, 1)).distinct().count());
            }
            assertTrue(writer.get(10, TimeUnit.SECONDS));
        }
        index.close();
        assertFalse(index.contains(A));
        assertThrows(IllegalStateException.class, () -> index.put(A, parts("合同"), List.of()));
    }

    private static List<Part> parts(String... text) {
        return IntStream.range(0, text.length)
                .mapToObj(i -> new Part(i + 1, "第" + (i + 1) + "段", text[i])).toList();
    }

    private static float[] vector(float a, float b) { return new float[]{a, b}; }
}
