package com.miyu.backend.ai.knowledge;

import java.io.UncheckedIOException;
import java.util.List;
import java.util.UUID;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.storage.PrivateFileStorage;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/** 单轮、同步返回的知识库：授权读取、排序、输入复核、答复、发布复核。 */
@Service
@Profile("mysql")
public class KnowledgeWorkflow {
    public static final String CAMPUS_SCOPE = "hutb-public";
    public static final String TEAM_SCOPE = "campus-team";
    public static final String TEAM_NAME = "团队协作资料库";
    public record Topic(String topic, String title, String question, UUID fileId, UUID versionId) {}

    public static final String DEMO_SCOPE = "reimbursement-demo";
    public static final String DEMO_NAME = "合成报销知识库";
    private static final int MAX_QUESTION = 160;
    private final KnowledgeAccess access;
    private final LocalKnowledgeAnswer extractor;
    private final KnowledgeRetrieval retrieval;
    private final DeepSeekKnowledgeGenerator generator;

    KnowledgeWorkflow(KnowledgeAccess access, LocalKnowledgeAnswer extractor, KnowledgeRetrieval retrieval,
                      DeepSeekKnowledgeGenerator generator) {
        this.access = access;
        this.extractor = extractor;
        this.retrieval = retrieval;
        this.generator = generator;
    }

    public record Subject(RequestContext call, UUID sessionId) {}
    public record Citation(UUID fileId, UUID versionId, String title,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String publishedAt) {
        public Citation(UUID fileId, UUID versionId, String title) { this(fileId, versionId, title, null); }
    }
    public record WebCitation(String title, String url, @JsonInclude(JsonInclude.Include.NON_NULL) String publishedAt,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String snippet) {
        public WebCitation(String title, String url) { this(title, url, null, null); }
    }
    public record WebAnswer(String status, String answer, List<WebCitation> citations) {}
    public record Answer(UUID requestId, String mode, String status, String retrieval, String generation,
                         List<String> answer, List<Citation> citations,
                         @JsonInclude(JsonInclude.Include.NON_NULL) WebAnswer web) {
        /** 合成报销及纯本机答复沿用既有响应字段。 */
        public Answer(UUID requestId, String mode, String status, String retrieval, String generation,
                      List<String> answer, List<Citation> citations) {
            this(requestId, mode, status, retrieval, generation, answer, citations, null);
        }
    }

    public boolean canEnter(Subject subject, String scope) { return access.membership(subject, scope); }

    /** 面向目录的投影只含当前成员获准查看的文件与版本，不透露其他资料的标题和数量。 */
    public List<Topic> topics(Subject subject, String scope) { return access.topics(subject, scope); }

    public Answer ask(Subject subject, String scope, String question) {
        if (question == null || question.isBlank() || question.length() > MAX_QUESTION * 2
                || question.codePointCount(0, question.length()) > MAX_QUESTION) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        try {
            if (TEAM_SCOPE.equals(scope)) {
                var best = access.teamMatch(subject, scope, question);
                if (best == null) return access.insufficient(subject, scope, "KNOWLEDGE_NO_EVIDENCE");
                // 企业与校园文件都仅在本机摘取；发布事务重新检查来源版本、密级与权限。
                return access.publish(subject, scope, best.source(), best.answer(), KnowledgeRetrieval.Method.LEXICAL,
                        new DeepSeekKnowledgeGenerator.Result(DeepSeekKnowledgeGenerator.State.NOT_RUN, List.of()));
            }
            // 先读已获准正文再排序。检索组件始终看不到被剔除的源、名称和版本。
            var best = retrieval.find(question, access.readable(subject, scope));
            if (best == null) return access.insufficient(subject, scope, "KNOWLEDGE_NO_EVIDENCE");
            var source = best.candidate().source();
            if (!access.stillReadable(subject, scope, source)) {
                return access.insufficient(subject, scope, "KNOWLEDGE_SOURCE_CHANGED");
            }
            // 每轮最多将一份已复核来源交给生成器。这个阶段没有长事务，正常撤权可以先于发布提交。
            var generated = generator.generate(question, best);
            var result = generated.generated() ? generated.answer() : extractor.answer(best.passage());
            return access.publish(subject, scope, source, result, best.method(), generated);
        } catch (PrivateFileStorage.ReadFailure | DataAccessException | UncheckedIOException | IllegalStateException error) {
            // 数据源或权限判定失败时不返回部分答案。错误响应也不包含候选信息。
            try { access.unavailable(subject); }
            catch (DataAccessException auditUnavailable) { /* 审计库同样不可用时，保留原有的空结果错误。 */ }
            throw new FileWorkflowException(503, "KNOWLEDGE_UNAVAILABLE");
        } catch (FileWorkflowException error) {
            access.refused(subject, error.status() == 401 ? "KNOWLEDGE_SESSION_ENDED" : "KNOWLEDGE_SCOPE_DENIED");
            throw error;
        }
    }
}
