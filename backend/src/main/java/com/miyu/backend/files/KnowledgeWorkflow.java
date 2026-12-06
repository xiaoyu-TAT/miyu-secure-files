package com.miyu.backend.files;

import java.io.UncheckedIOException;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/** 单轮、同步返回的知识库：授权读取、排序、输入复核、答复、发布复核。 */
@Service
@Profile("mysql")
public class KnowledgeWorkflow {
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

    public record Subject(FileWorkflow.Call call, UUID sessionId) {}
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

    public Answer ask(Subject subject, String scope, String question) {
        if (question == null || question.isBlank() || question.length() > MAX_QUESTION * 2
                || question.codePointCount(0, question.length()) > MAX_QUESTION) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        try {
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
        } catch (FileWorkflowException error) {
            access.refused(subject, error.status() == 401 ? "KNOWLEDGE_SESSION_ENDED" : "KNOWLEDGE_SCOPE_DENIED");
            throw error;
        } catch (DataAccessException | UncheckedIOException | IllegalStateException error) {
            // 数据源或权限判定失败时不返回部分答案。错误响应也不包含候选信息。
            try { access.unavailable(subject); }
            catch (DataAccessException auditUnavailable) { /* 审计库同样不可用时，保留原有的空结果错误。 */ }
            throw new FileWorkflowException(503, "KNOWLEDGE_UNAVAILABLE");
        }
    }
}
