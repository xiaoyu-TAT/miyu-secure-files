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

/**
 * 团队和合成资料的单轮问答入口。由 KnowledgeController 调用，校园资料另由 HutbKnowledgeService 检索。
 * 从 ask 阅读主流程，再看 KnowledgeAccess 的权限复核和发布事务。各入口复用这里的答复与引用结构。
 */
@Service
@Profile("mysql")
public class KnowledgeWorkflow {
    public static final String CAMPUS_SCOPE = "hutb-public";
    public static final String TEAM_SCOPE = "campus-team";
    public static final String TEAM_NAME = "团队协作资料库";

    /** 目录中的一条可读资料。页面展示示例问句，打开引用时使用资料与版本两个编号。 */
    public record Topic(
            String topic, // 资料所属的业务主题
            String title, // 当前可读的文件名或校园资料标题
            String question, // 建议问法，团队资料未配置时为空串
            UUID fileId, // 团队文件或校园资料的稳定编号
            UUID versionId // 目录查询时可读的具体版本编号
    ) {}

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

    /** 一次知识库访问所需的服务端身份，由 KnowledgeController 从当前请求和会话中取得。 */
    public record Subject(
            RequestContext call, // 操作人、请求追踪号等审计上下文
            UUID sessionId // 当前登录会话编号，供检索和发布前再次验明身份
    ) {}

    /** 本地答复所引用的确切版本。用户点开引用时仍须通过服务端权限检查。 */
    public record Citation(
            UUID fileId, // 被引用的团队文件或校园资料编号
            UUID versionId, // 本次答复复核通过的版本编号
            String title, // 发布复核时读取的资料标题
            @JsonInclude(JsonInclude.Include.NON_NULL) String publishedAt // 校园来源的发布日期，各来源日期不一致或无此信息时省略
    ) {
        public Citation(UUID fileId, UUID versionId, String title) { this(fileId, versionId, title, null); }
    }

    /** 公开网页来源。网页地址由搜索结果提供，生成摘要时用本轮序号指向此对象。 */
    public record WebCitation(
            String title, // 网页标题，清洗后为空时使用主机名
            String url, // 校验并规范化后的公开网页地址
            @JsonInclude(JsonInclude.Include.NON_NULL) String publishedAt, // 搜索结果中可解析的发布时间，未知时省略
            @JsonInclude(JsonInclude.Include.NON_NULL) String snippet // 过滤并截短的网页摘录，没有可用摘录时省略
    ) {
        public WebCitation(String title, String url) { this(title, url, null, null); }
    }

    /** 独立展示的联网结果，网页引用与本地资料引用分开维护。 */
    public record WebAnswer(
            String status, // 网页搜索或摘要状态，如 FOUND 表示找到网页，ANSWERED 表示已有摘要
            String answer, // 根据公开网页生成的摘要，仅有链接或未命中时为空串
            List<WebCitation> citations // 有摘要时列出其引用的网页，仅搜索时列出可展示的结果
    ) {}

    /** 一次问答的发布结果。前端分别判断本地证据和联网结果，避免把网页摘要当作内部资料。 */
    public record Answer(
            // 本轮追踪和处理状态
            UUID requestId, // 本轮问答的请求追踪号，可关联审计事件
            String mode, // 本地答复方式，EXTRACTIVE 表示摘取原文，GENERATED 表示生成整理
            String status, // 本地资料是否足以回答，依据不足时清空本地答案和引用
            String retrieval, // 检索方式，NONE 未命中，LEXICAL 词法匹配，SEMANTIC 语义匹配
            String generation, // 模型实际运行状态，可区分未执行、关闭、回退和成功调用

            // 可交付的答案与依据
            List<String> answer, // 本地答复的各条内容，按展示顺序排列
            List<Citation> citations, // 发布时仍可查看的本地资料及版本
            @JsonInclude(JsonInclude.Include.NON_NULL) WebAnswer web // 可选的公开网页结果，纯本地答复时省略
    ) {
        /** 合成报销及纯本机答复沿用既有响应字段。 */
        public Answer(UUID requestId, String mode, String status, String retrieval, String generation,
                      List<String> answer, List<Citation> citations) {
            this(requestId, mode, status, retrieval, generation, answer, citations, null);
        }
    }

    /** 目录入口检查登录状态、功能权限和库成员资格。返回值仅供当前页面展示，提问时会重新判断。 */
    public boolean canEnter(Subject subject, String scope) { return access.membership(subject, scope); }

    /** 面向目录的投影只含当前成员获准查看的文件与版本，不透露其他资料的标题和数量。 */
    public List<Topic> topics(Subject subject, String scope) { return access.topics(subject, scope); }

    /**
     * 处理团队资料和合成报销库提问。先核对问题长度，团队资料在本机摘取，合成资料可交给受限生成器整理。
     * 无可用依据时返回空答案。会话或权限异常按业务错误拒绝，存储或数据库故障返回 503。
     */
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
            // 生成关闭、额度不足或响应无效时保留已核对的条目，生成状态供页面解释本次答复的来源。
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
