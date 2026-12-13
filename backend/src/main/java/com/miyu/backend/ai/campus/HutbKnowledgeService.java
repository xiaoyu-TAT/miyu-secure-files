package com.miyu.backend.ai.campus;

import java.util.Comparator;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.function.Function;

import com.miyu.backend.ai.knowledge.AppleKnowledgeEmbedding;
import com.miyu.backend.ai.knowledge.KnowledgeRetrieval;
import com.miyu.backend.ai.knowledge.KnowledgeWorkflow;
import com.miyu.backend.ai.knowledge.LocalKnowledgeAnswer;
import com.miyu.backend.exception.FileWorkflowException;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 校园问答提供独立的已授权知识库和 DeepSeek 公开网页结果。 */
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
    private final CampusKnowledgeModel model;
    private final CampusDeepSeekSearch webSearch;
    private final HutbOrganizationDirectory organizationDirectory;

    HutbKnowledgeService(HutbKnowledgeStore store, LocalKnowledgeAnswer words, AppleKnowledgeEmbedding embedding,
                         CampusKnowledgeModel model, CampusDeepSeekSearch webSearch, HutbOrganizationDirectory organizationDirectory) {
        this.store = store;
        this.words = words;
        this.embedding = embedding;
        this.model = model;
        this.webSearch = webSearch;
        this.organizationDirectory = organizationDirectory;
    }

    private record Ranked(HutbKnowledgeStore.Snapshot snapshot, double score) {}
    record Match(HutbKnowledgeStore.Snapshot snapshot, KnowledgeRetrieval.Method method) {}

    public KnowledgeWorkflow.Answer ask(KnowledgeWorkflow.Subject subject, String question) {
        return ask(subject, question, false);
    }

    /** 页面先拿本地结果。既有调用者仍可从同一入口同步取得联网补充。 */
    public KnowledgeWorkflow.Answer ask(KnowledgeWorkflow.Subject subject, String question, boolean localOnly) {
        var match = localMatch(subject, question);
        CampusKnowledgeModel.Selection selection = null;
        if (match != null && model.enabled()) {
            // 推理前复核后立即结束读事务。模型运行时管理员仍能正常撤权、移出和换版。
            selection = store.generationEvidence(subject, match)
                    .map(document -> model.select(question, document.title(), document.facts())).orElse(null);
        }
        var web = localOnly ? null : webAnswer(subject, question, match, webSearch::search);
        return store.answer(subject, match, selection, web);
    }

    public KnowledgeWorkflow.WebAnswer findWeb(KnowledgeWorkflow.Subject subject, String question) {
        return webStage(subject, question, webSearch::find);
    }

    public KnowledgeWorkflow.WebAnswer summarizeWeb(KnowledgeWorkflow.Subject subject, String question) {
        return webStage(subject, question, webSearch::summarize);
    }

    private KnowledgeWorkflow.WebAnswer webStage(KnowledgeWorkflow.Subject subject, String question,
                                                 Function<CampusSearchTerms.Query, KnowledgeWorkflow.WebAnswer> operation) {
        var match = localMatch(subject, question);
        return store.publishWeb(subject, match, webAnswer(subject, question, match, operation));
    }

    private KnowledgeWorkflow.WebAnswer webAnswer(KnowledgeWorkflow.Subject subject, String question, Match match,
                                                  Function<CampusSearchTerms.Query, KnowledgeWorkflow.WebAnswer> operation) {
        // 权限和当前版本决定请求能否发出。查询内容独立从用户提交的文本生成。
        if (!store.canSearchWeb(subject, match)) return null;
        var query = CampusSearchTerms.from(question, organizationDirectory);
        return query.isPresent() ? operation.apply(query.orElseThrow()) : new KnowledgeWorkflow.WebAnswer("SKIPPED", "", List.of());
    }

    private Match localMatch(KnowledgeWorkflow.Subject subject, String question) {
        if (question == null || question.isBlank() || question.length() > 320
                || question.codePointCount(0, question.length()) > 160) throw new FileWorkflowException(400, "INVALID_INPUT");
        var ranked = rank(question, store.readable(subject));
        // 读权限复核与检索分属不同事务，避免在等待本机编码时阻塞下架、换版和成员撤权。
        var match = semantic(question, ranked);
        // 句向量不可用且词法得分并列时，没有足够依据在两份资料之间任选其一。
        if (match == null && (ranked.size() == 1 || ranked.size() > 1 && ranked.get(0).score() > ranked.get(1).score())) {
            match = new Match(ranked.getFirst().snapshot(), KnowledgeRetrieval.Method.LEXICAL);
        }
        return match;
    }

    private List<Ranked> rank(String question, List<HutbKnowledgeStore.Snapshot> snapshots) {
        var query = HutbQuestionMatcher.query(question);
        if (!query.searchable()) return List.of();
        var ordered = snapshots.stream()
                .map(snapshot -> new Ranked(snapshot, HutbQuestionMatcher.score(query, snapshot.document())))
                .filter(result -> result.score() > 0)
                .sorted(Comparator.comparingDouble(Ranked::score).reversed())
                .limit(4).toList();
        if (ordered.isEmpty()) return ordered;
        // 语义重排只比较接近的高相关候选，防止把明确的问法或地址换成次要资料。
        double best = ordered.getFirst().score();
        return ordered.stream().filter(hit -> best == 1 ? hit.score() == 1 : best - hit.score() <= 0.12).toList();
    }

    private String closestAlias(String question, List<String> aliases) {
        var query = words.terms(question);
        return aliases.stream().max(Comparator.comparingDouble(alias -> {
            var terms = words.terms(alias);
            long shared = terms.stream().filter(query::contains).count();
            return 2.0 * shared / (terms.size() + query.size() + 1);
        })).orElseThrow();
    }

    private Match semantic(String question, List<Ranked> ranked) {
        if (ranked.isEmpty()) return null;
        var input = new ArrayList<String>();
        input.add(question);
        ranked.forEach(hit -> input.add(closestAlias(question, hit.snapshot().document().questions())));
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
