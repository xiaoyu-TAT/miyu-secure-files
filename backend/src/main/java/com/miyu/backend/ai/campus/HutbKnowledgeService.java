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

/**
 * 校园问答入口。HutbKnowledgeController 调用 ask 查询已授权资料，另可分两次请求公开网页和摘要。
 * 从 localMatch 阅读本地检索，单独请求网页时再看 webStage。两条路径均由 HutbKnowledgeStore 复核后发布。
 */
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

    /** 本地资料先按问句与事实的词法匹配度排序。 */
    private record Ranked(
            HutbKnowledgeStore.Snapshot snapshot, // 当前成员可以读取的已发布版本
            double score // 词法相关度，零分资料在语义重排前剔除
    ) {}

    /** 检索选中的唯一来源，交给事务服务再次检查。 */
    record Match(
            HutbKnowledgeStore.Snapshot snapshot, // 命中时的版本快照，供后续校验该版本仍已发布
            KnowledgeRetrieval.Method method // 实际决定结果的词法匹配或语义重排
    ) {}

    /** 同步入口，默认允许请求公开网页补充。仅查本地时由三参数入口明确指定。 */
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

    /** 工作台单独请求网页结果，先返回可引用的网页列表，无需等待摘要生成。 */
    public KnowledgeWorkflow.WebAnswer findWeb(KnowledgeWorkflow.Subject subject, String question) {
        return webStage(subject, question, webSearch::find);
    }

    /** 使用相同问题查找已缓存的网页摘录并整理摘要。缓存失效时返回不可用，不自动重新搜索。 */
    public KnowledgeWorkflow.WebAnswer summarizeWeb(KnowledgeWorkflow.Subject subject, String question) {
        return webStage(subject, question, webSearch::summarize);
    }

    /** 每次异步分段请求都从当前问题重新匹配本地资料，发出请求前与返回结果前分别检查权限和版本。 */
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

    /** 问题为空或超过 160 个 Unicode 码点时返回 400。只对可读资料排名，语义与词法都无法选出唯一结果时返回 null。 */
    private Match localMatch(KnowledgeWorkflow.Subject subject, String question) {
        if (question == null || question.isBlank() || question.length() > 320
                || question.codePointCount(0, question.length()) > 160) throw new FileWorkflowException(400, "INVALID_INPUT");
        var ranked = rank(question, store.readable(subject));
        // 先结束权限复核的读取事务，再做语义排序，避免在等待本机编码时阻塞下架、换版和成员撤权。
        var match = semantic(question, ranked);
        // 句向量不可用且词法得分并列时，没有足够依据在两份资料之间任选其一。
        if (match == null && (ranked.size() == 1 || ranked.size() > 1 && ranked.get(0).score() > ranked.get(1).score())) {
            match = new Match(ranked.getFirst().snapshot(), KnowledgeRetrieval.Method.LEXICAL);
        }
        return match;
    }

    /** 在已发布快照中取至多四个有效候选，最高分为精确问法时只保留同样精确的匹配。 */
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

    /** 按双方片段总量归一化重合分数，每份资料只选得分最高的示例问法参与向量比较。 */
    private String closestAlias(String question, List<String> aliases) {
        var query = words.terms(question);
        return aliases.stream().max(Comparator.comparingDouble(alias -> {
            var terms = words.terms(alias);
            long shared = terms.stream().filter(query::contains).count();
            return 2.0 * shared / (terms.size() + query.size() + 1);
        })).orElseThrow();
    }

    /** 比较用户问题与各候选代表问法的句向量。最高相似度或领先幅度不足时交回词法判断。 */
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
