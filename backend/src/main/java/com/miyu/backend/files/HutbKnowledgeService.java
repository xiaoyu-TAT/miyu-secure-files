package com.miyu.backend.files;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 只用已经授权的校园公开资料做本机匹配。此服务不依赖任何联网生成组件。 */
@Service
@Profile("mysql")
public class HutbKnowledgeService {
    static final UUID OWNER = UUID.fromString("00000000-0000-4000-8000-000000000011");
    static final UUID APPLICANT = UUID.fromString("00000000-0000-4000-8000-000000000012");
    private static final double SEMANTIC_MIN = 0.9890;
    private static final double SEMANTIC_GAP = 0.006;
    private final HutbKnowledgeStore store;
    private final LocalKnowledgeAnswer words;
    private final AppleKnowledgeEmbedding embedding;

    HutbKnowledgeService(HutbKnowledgeStore store, LocalKnowledgeAnswer words, AppleKnowledgeEmbedding embedding) {
        this.store = store;
        this.words = words;
        this.embedding = embedding;
    }

    private record Ranked(HutbKnowledgeStore.Snapshot snapshot, String question, double score) {}
    record Match(HutbKnowledgeStore.Snapshot snapshot, KnowledgeRetrieval.Method method) {}

    public KnowledgeWorkflow.Answer ask(KnowledgeWorkflow.Subject subject, String question) {
        if (question == null || question.isBlank() || question.length() > 320
                || question.codePointCount(0, question.length()) > 160) throw new FileWorkflowException(400, "INVALID_INPUT");
        var ranked = rank(question, store.readable(subject));
        // 读权限复核与检索分属不同事务，避免在等待本机编码时阻塞下架、换版和成员撤权。
        var match = semantic(question, ranked);
        if (match == null && !ranked.isEmpty()) match = new Match(ranked.getFirst().snapshot(), KnowledgeRetrieval.Method.LEXICAL);
        return store.answer(subject, match);
    }

    private List<Ranked> rank(String question, List<HutbKnowledgeStore.Snapshot> snapshots) {
        var query = words.terms(question.replace("湖南工商大学", "").replace("湖工商", ""));
        return snapshots.stream()
                .map(snapshot -> snapshot.document().questions().stream().map(alias -> {
                    var terms = words.terms(alias);
                    var overlap = new HashSet<>(terms);
                    overlap.retainAll(query);
                    double score = overlap.size() < 2 ? 0 : 2.0 * overlap.size() / (terms.size() + query.size());
                    return new Ranked(snapshot, alias, score);
                }).max(Comparator.comparingDouble(Ranked::score)).orElseThrow())
                .filter(result -> result.score() >= 0.26)
                .sorted(Comparator.comparingDouble(Ranked::score).reversed())
                .limit(4).toList();
    }

    private Match semantic(String question, List<Ranked> ranked) {
        if (ranked.isEmpty()) return null;
        var input = new ArrayList<String>();
        input.add(question);
        ranked.forEach(hit -> input.add(hit.question()));
        var result = embedding.vectors(input);
        if (result.isEmpty()) return null;
        double[][] vectors = result.orElseThrow();
        int best = -1;
        double bestScore = -1;
        double runnerUp = -1;
        for (int i = 0; i < ranked.size(); i++) {
            double score = KnowledgeRetrieval.cosine(vectors[0], vectors[i + 1]);
            if (score > bestScore) {
                runnerUp = bestScore;
                bestScore = score;
                best = i;
            } else {
                runnerUp = Math.max(runnerUp, score);
            }
        }
        // 向量同样需要词法线索初筛，防止仅靠近似表达引用无关的校园规章。
        return bestScore >= SEMANTIC_MIN && bestScore - runnerUp >= SEMANTIC_GAP
                ? new Match(ranked.get(best).snapshot(), KnowledgeRetrieval.Method.SEMANTIC) : null;
    }
}
