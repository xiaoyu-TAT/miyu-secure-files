package com.miyu.backend.ai.knowledge;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.springframework.stereotype.Component;

/** 在已过权限与版本校验的短条目上运行本轮检索。返回一份来源，避免将若干仅相关的资料混为答案。 */
@Component
public class KnowledgeRetrieval {
    /** NONE 用于无依据答复，LEXICAL 依靠字词重合，SEMANTIC 依靠本机句向量。 */
    public enum Method { NONE, LEXICAL, SEMANTIC }

    /** 交给问答流程的单份匹配结果，保留来源用于下一步权限复核。 */
    record Match(
            KnowledgeAccess.Candidate candidate, // 已获准读取的源文件及其文本
            LocalKnowledgeAnswer.Passage passage, // 从该文本提取的主题与可答条目
            Method method // 实际选中该条目的检索方式
    ) {}

    /** 在同一种检索方式下比较候选，词法分和语义分分开使用。 */
    private record Scored(
            Match match, // 参与本轮排名的条目
            double score // 词法命中数或通过原文阈值的意图相似度
    ) {}
    // 用单位向量点积实测标定，当前系统句向量的常见底分较高，不能直接套用框架距离的阈值。
    private static final double QUESTION_MIN = 0.9872;
    private static final double PASSAGE_MIN = 0.9488;
    private static final double MIN_LEAD = 0.005;
    private final LocalKnowledgeAnswer lexical;
    private final AppleKnowledgeEmbedding embedding;

    KnowledgeRetrieval(LocalKnowledgeAnswer lexical, AppleKnowledgeEmbedding embedding) {
        this.lexical = lexical;
        this.embedding = embedding;
    }

    /** 先解析可读条目并尝试语义检索。模型不可用或把握不足时按主题词重合数排序，均未达标则返回 null。 */
    Match find(String question, List<KnowledgeAccess.Candidate> candidates) {
        var passages = candidates.stream().flatMap(candidate -> lexical.passage(candidate.text())
                .map(passage -> new Match(candidate, passage, Method.LEXICAL)).stream()).toList();
        if (!passages.isEmpty()) {
            var semantic = semantic(question, passages);
            if (semantic != null) return semantic;
        }
        var terms = lexical.terms(question);
        return passages.stream().map(match -> new Scored(match, lexical.score(terms, match.passage())))
                .filter(scored -> scored.score() > 0).max(Comparator.comparingDouble(Scored::score))
                .map(Scored::match).orElse(null);
    }

    /** 仅内置原文参与语义比较。第一个向量对应用户问题，后续每两项依次表示条目原文和样例问题。 */
    private Match semantic(String question, List<Match> passages) {
        // 原短条目和对应检索问题分别计算向量。没有通过读取校验的资料不会进入这里，也不参与相似度比较。
        var inputs = new ArrayList<>(List.of(question));
        var scoped = new ArrayList<Match>();
        for (var match : passages) {
            KnowledgeFixtures.exactMatch(match.candidate().text()).ifPresent(fixture -> {
                inputs.add(match.passage().embeddingText());
                inputs.add(fixture.searchQuestion());
                scoped.add(match);
            });
        }
        if (scoped.isEmpty()) return null;
        var result = embedding.vectors(inputs);
        if (result.isEmpty()) return null;
        var vectors = result.orElseThrow();
        var scores = new ArrayList<Scored>();
        for (int i = 0; i < scoped.size(); i++) {
            double evidence = cosine(vectors[0], vectors[1 + i * 2]);
            double intent = cosine(vectors[0], vectors[2 + i * 2]);
            scores.add(new Scored(scoped.get(i), evidence >= PASSAGE_MIN ? intent : 0));
        }
        scores.sort(Comparator.comparingDouble(Scored::score).reversed());
        var best = scores.getFirst();
        // 两份合成制度主题相近，同时要求原条目相关且匹配领先；阈值只为当前演示语料校验过。
        if (best.score() < QUESTION_MIN || scores.size() > 1 && best.score() - scores.get(1).score() < MIN_LEAD) {
            return null;
        }
        return new Match(best.match().candidate(), best.match().passage(), Method.SEMANTIC);
    }

    /** 调用方传入维度相同且已归一化的句向量，返回相似度供合成资料检索和校园重排共用。 */
    public static double cosine(double[] left, double[] right) {
        // 进程返回后已经归一化，单位向量点积就是余弦相似度。
        double score = 0;
        for (int i = 0; i < left.length; i++) score += left[i] * right[i];
        return score;
    }
}
