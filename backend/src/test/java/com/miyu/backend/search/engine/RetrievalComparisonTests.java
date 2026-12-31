package com.miyu.backend.search.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * 固定的合成检索对照。一个文件只有一段，预先列出每题的相关文件集合。8 个手工方向分别表示
 * 交期、对账、差旅、付款、休假、值班、归档、资质。测试的是候选合并，不测模型的理解能力。
 * 第 9 题刻意使用有误的查询方向，以检验近邻能排错，避免将受控示例写成模型的准确率。
 */
class RetrievalComparisonTests {
    private static final List<Sample> SAMPLES = List.of(
            new Sample(1, "采购合同规定供应商延期交货，每日支付违约金。", axis(0)),
            new Sample(2, "到货晚于协议期限，由供方补偿买方损失。", mix(0, 1, .15f)),
            new Sample(3, "采购合同按月对账，双方确认发票。", axis(1)),
            new Sample(4, "报销差旅费时附往返车票与住宿凭证。", axis(2)),
            new Sample(5, "异地出差可凭铁路客票报账。", mix(2, 3, .18f)),
            new Sample(6, "设备验收完成后十日内付款。", axis(3)),
            new Sample(7, "员工年休假须提前三天申请。", axis(4)),
            new Sample(8, "法定节日轮值名单每周发布。", axis(5)),
            new Sample(9, "公司资料归档后保留五年。", axis(6)),
            new Sample(10, "供应商资质每年复查。", axis(7)),
            new Sample(11, "供货商未按时到货，可扣除部分货款。", mix(0, 3, .30f)),
            new Sample(12, "员工请假如需代班，提前一周申请换班。", mix(4, 5, .22f)));
    private static final List<Question> QUESTIONS = List.of(
            new Question("哪些供应商合同涉及延期赔偿", Set.of(1, 2, 11), axis(0)),
            new Question("没准时送来会付出什么代价", Set.of(1, 2, 11), mix(0, 1, .12f)),
            new Question("出差报销需要什么凭证", Set.of(4, 5), axis(2)),
            new Question("外地办事交通花费怎么核销", Set.of(4, 5), mix(2, 3, .11f)),
            new Question("设备付款期限", Set.of(6), axis(3)),
            new Question("请假要提前多久申请", Set.of(7, 12), axis(4)),
            new Question("资料保存年限", Set.of(9), axis(6)),
            new Question("采购合同发票如何对账", Set.of(3), axis(1)),
            new Question("本年度应重新审核哪些合作方", Set.of(10), mix(1, 7, .7f)));

    @Test void comparesSameReadableCorpusAndSameQuestionsWithAndWithoutVectors() {
        try (var index = new LocalIndex()) {
            Set<UUID> scope = new HashSet<>();
            for (var sample : SAMPLES) {
                UUID id = new UUID(0, sample.id());
                scope.add(id);
                index.put(id, List.of(new Part(1, "第1段", sample.content())), List.of(sample.vector()));
            }
            var local = evaluate(index, scope, false);
            var combined = evaluate(index, scope, true);
            // 不输出题面、片段、模型输入或回答。仅有合成评测的汇总分数。
            System.out.printf(Locale.ROOT, "Synthetic retrieval comparison, questions=%d%n", QUESTIONS.size());
            local.report("text");
            combined.report("controlled-hybrid");
            assertTrue(combined.recall > local.recall);
            assertTrue(combined.mrr > local.mrr);
            assertEquals(8.0 / 9, combined.p1, 1e-9);
            assertEquals(1.0, combined.recall, 1e-9);
            assertEquals(List.of(3, 10), combined.results.getLast());
        }
    }

    /** 每题分别求前 1 名精确率、前 3 名召回率、首条正确结果的倒数排名，以及二值相关性的 nDCG@3。 */
    private static Metrics evaluate(LocalIndex index, Set<UUID> scope, boolean useVector) {
        double first = 0, recall = 0, reciprocal = 0, gain = 0;
        var results = new ArrayList<List<Integer>>();
        for (Question question : QUESTIONS) {
            List<Integer> ids = index.search(scope, question.text(), useVector ? question.vector() : null, 3)
                    .stream().map(hit -> (int) hit.generation().getLeastSignificantBits()).toList();
            results.add(ids);
            int matches = 0;
            double dcg = 0, ideal = 0;
            for (int i = 0; i < 3; i++) {
                double discount = Math.log(2) / Math.log(i + 2);
                if (i < question.relevant().size()) ideal += discount;
                if (i >= ids.size() || !question.relevant().contains(ids.get(i))) continue;
                if (i == 0) first++;
                if (matches == 0) reciprocal += 1.0 / (i + 1);
                matches++;
                dcg += discount;
            }
            recall += (double) matches / question.relevant().size();
            gain += dcg / ideal;
        }
        double n = QUESTIONS.size();
        return new Metrics(first / n, recall / n, reciprocal / n, gain / n, results);
    }

    private static float[] axis(int direction) {
        float[] vector = new float[8];
        vector[direction] = 1;
        return vector;
    }

    private static float[] mix(int main, int other, float factor) {
        var vector = axis(main);
        vector[other] = factor;
        return vector;
    }

    private record Sample(int id, String content, float[] vector) {}
    private record Question(String text, Set<Integer> relevant, float[] vector) {}
    private record Metrics(double p1, double recall, double mrr, double ndcg, List<List<Integer>> results) {
        void report(String run) {
            System.out.printf(Locale.ROOT, "%s P@1=%.4f macroR@3=%.4f MRR@3=%.4f nDCG@3=%.4f%n",
                    run, p1, recall, mrr, ndcg);
        }
    }
}
