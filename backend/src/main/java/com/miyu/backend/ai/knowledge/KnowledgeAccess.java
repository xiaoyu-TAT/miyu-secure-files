package com.miyu.backend.ai.knowledge;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.vo.FileInfo;
import com.miyu.backend.pojo.vo.KnowledgeText;
import com.miyu.backend.repository.KnowledgeRepository;
import com.miyu.backend.repository.KnowledgeRepository.Entry;
import com.miyu.backend.repository.KnowledgeRepository.Source;
import com.miyu.backend.service.FileService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 分别在读取、答复前、发布时使用短事务复核会话和范围。答复阶段不占用事务，
 * 因此正常撤权可以在答复生成时提交，发布事务能看见已提交的状态。
 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED)
public class KnowledgeAccess {
    private final KnowledgeRepository repository;
    private final FileService files;
    private final Clock clock;
    private final TeamKnowledgeDocuments team;

    KnowledgeAccess(KnowledgeRepository repository, FileService files,
                    ObjectProvider<Clock> clocks, TeamKnowledgeDocuments team) {
        this.repository = repository;
        this.files = files;
        this.team = team;
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    /** 本轮检索可使用的一份合成资料。只在权限检查通过后创建。 */
    record Candidate(
            Source source, // 登记的文件、版本与核准密级，生成前和发布时据此复核
            String text // 该版本解密后的可读文本，仅用于本轮检索
    ) {}

    /** 先确认会话有效，再检查功能和成员资格。无准入权限返回 false，未登录抛出 401。 */
    public boolean membership(KnowledgeWorkflow.Subject subject, String scope) {
        lockSession(subject);
        // 团队答案引用普通私有文件，同时需要知识库准入、文件功能和成员身份。
        List<String> permissions = repository.permissions(subject.call().actorId());
        return permissions.contains("USE_KNOWLEDGE") && permissions.contains("MANAGE_FILES")
                && repository.lockMembership(subject.call().actorId(), scope);
    }

    /** 从指定库锁定登记版本，逐份交给文件服务核对并读取。失权或版本不符的条目不参与排序。 */
    public List<Candidate> readable(KnowledgeWorkflow.Subject subject, String scope) {
        requireScope(subject, scope);
        var enrolled = repository.lockSources(scope);
        var candidates = new ArrayList<Candidate>();
        for (var source : enrolled) {
            // 只有当前可读的登记版本才返回给检索组件。未授权文件的名称、正文与编号留在授权事务内。
            files.knowledgeText(subject.call().actorId(), source.fileId(), source.versionId(), source.approvedLevel(), true)
                    .ifPresent(readable -> candidates.add(new Candidate(source, readable.text())));
        }
        return List.copyOf(candidates);
    }

    /** 一次查询按当前账号、直接 VIEW、有效期、当前版本及密级筛选。目录和检索使用同一集合。 */
    private List<Entry> teamEntries(KnowledgeWorkflow.Subject subject, String scope) {
        requireScope(subject, scope);
        return repository.teamEntries(subject.call().actorId(), scope, now());
    }

    /** 把本轮获准的条目转为目录卡片。缺少示例问题时返回空串，存储定位信息留在服务端。 */
    public List<KnowledgeWorkflow.Topic> topics(KnowledgeWorkflow.Subject subject, String scope) {
        return teamEntries(subject, scope).stream().map(entry -> new KnowledgeWorkflow.Topic(
                entry.category() == null ? KnowledgeWorkflow.DEMO_NAME : entry.category(), entry.title(),
                entry.example() == null ? "" : entry.example(), entry.source().fileId(), entry.source().versionId())).toList();
    }

    /** 将团队问题和刚筛选出的可读版本一起交给本机摘取器。无匹配或并列导致来源歧义时返回 null。 */
    public TeamKnowledgeDocuments.Match teamMatch(KnowledgeWorkflow.Subject subject, String scope, String question) {
        return team.find(question, teamEntries(subject, scope));
    }

    /** 生成前再次验证命中来源，防止检索期间文件撤权或换版后仍把旧内容交给生成器。 */
    public boolean stillReadable(KnowledgeWorkflow.Subject subject, String scope, Source source) {
        requireScope(subject, scope);
        return verified(subject, scope, source).isPresent();
    }

    /**
     * KnowledgeWorkflow 完成摘取或生成后调用。此时答复还未发出，必须用原文件、版本和密级重新核对。
     * 复核通过才返回答案和引用。来源失效则只返回依据不足，会话或库权限失效则拒绝整个请求。
     */
    public KnowledgeWorkflow.Answer publish(KnowledgeWorkflow.Subject subject, String scope, Source source, List<String> answer,
            KnowledgeRetrieval.Method retrieval, DeepSeekKnowledgeGenerator.Result generated) {
        requireScope(subject, scope);
        Optional<FileInfo> current = verified(subject, scope, source);
        // 等待文件锁期间可能经过会话截止时间。已持有账号及会话锁，再按当前时间检查一次。
        lockSession(subject);
        if (current.isEmpty()) return noEvidence(subject, scope, "KNOWLEDGE_SOURCE_CHANGED");
        var reference = current.orElseThrow();
        // 最后一次判定与审计在同一事务内，引用使用当前确认的名称，只在这个出口产生。
        audit(subject, scope, "SUCCESS", "KNOWLEDGE_ANSWERED", source);
        return new KnowledgeWorkflow.Answer(subject.call().requestId(), generated.generated() ? "GENERATED" : "EXTRACTIVE",
                "ANSWERED", retrieval.name(), generated.state().name(), List.copyOf(answer),
                List.of(new KnowledgeWorkflow.Citation(reference.id(), reference.versionId(), reference.name())));
    }

    /** 未命中也要复查成员资格，只有仍能进入该库的用户才可收到“依据不足”的结果。 */
    public KnowledgeWorkflow.Answer insufficient(KnowledgeWorkflow.Subject subject, String scope, String reason) {
        requireScope(subject, scope);
        return noEvidence(subject, scope, reason);
    }

    /** 会话或范围校验拒绝后由问答入口调用，独立记录拒绝原因。 */
    public void refused(KnowledgeWorkflow.Subject subject, String reason) {
        // 拒绝记录没有客户端提供的范围、候选文件、问题和答案。
        audit(subject, null, "DENIED", reason, null);
    }

    /** 读取或检索过程中发生系统异常时追加失败审计，不把故障误记成用户越权。 */
    public void unavailable(KnowledgeWorkflow.Subject subject) {
        audit(subject, null, "FAILURE", "KNOWLEDGE_UNAVAILABLE", null);
    }

    private KnowledgeWorkflow.Answer noEvidence(KnowledgeWorkflow.Subject subject, String scope, String reason) {
        audit(subject, scope, "SUCCESS", reason, null);
        // 发布失败时连检索命中和模型运行状态也不暴露，避免通过模式字段反推失权来源。
        return new KnowledgeWorkflow.Answer(subject.call().requestId(), "EXTRACTIVE", "INSUFFICIENT_EVIDENCE",
                "NONE", "NOT_RUN", List.of(), List.of());
    }

    /** 先锁定登记记录，再检查实际文件版本。团队文件由文件服务按对应格式复核，合成样例只取文件信息。 */
    private Optional<FileInfo> verified(KnowledgeWorkflow.Subject subject, String scope, Source source) {
        if (!repository.lockSource(scope, source)) return Optional.empty();
        if (KnowledgeWorkflow.TEAM_SCOPE.equals(scope)) {
            return files.verifyTeamSource(subject.call().actorId(), source.fileId(), source.versionId(), source.approvedLevel());
        }
        return files.knowledgeText(subject.call().actorId(), source.fileId(), source.versionId(), source.approvedLevel(), false)
                .map(KnowledgeText::file);
    }

    /** 受限的知识库对非成员统一返回 404，避免通过错误内容推断该库是否存在。 */
    private void requireScope(KnowledgeWorkflow.Subject subject, String scope) {
        if (!membership(subject, scope)) throw new FileWorkflowException(404, "NOT_FOUND");
    }

    /** 团队和校园库共用的身份复核。账号停用、会话已过期或已退出时终止本次操作并返回 401。 */
    public void lockSession(KnowledgeWorkflow.Subject subject) {
        UUID actor = subject.call().actorId();
        // 先账号后会话，与密码修改的锁顺序一致。登出和账号状态变化在每个阶段重新判断。
        if (!repository.lockActiveAccount(actor) || !repository.lockSession(actor, subject.sessionId(), now())) {
            throw new FileWorkflowException(401, "UNAUTHENTICATED");
        }
    }

    private void audit(KnowledgeWorkflow.Subject subject, String scope, String outcome, String reason, Source source) {
        audit(subject, scope, "KNOWLEDGE_QUESTION", outcome, reason,
                source == null ? null : source.fileId(), source == null ? null : source.versionId());
    }

    /** 校园资料只记录库范围、操作和获准的版本编号，不保存问题、来源 URL 或摘取正文。 */
    public void hutbAudit(KnowledgeWorkflow.Subject subject, String action, String reason, UUID document, UUID version) {
        audit(subject, KnowledgeWorkflow.CAMPUS_SCOPE, action, "SUCCESS", reason, document, version);
    }

    /** 成员关系与资料版本分开记录，方便按参与账号追溯范围调整。 */
    public void hutbMemberAudit(KnowledgeWorkflow.Subject subject, UUID member, boolean enabled) {
        repository.auditMembership(subject.call(), KnowledgeWorkflow.CAMPUS_SCOPE, member, enabled, now());
    }

    private void audit(KnowledgeWorkflow.Subject subject, String scope, String action, String outcome, String reason,
                       UUID document, UUID version) {
        repository.audit(subject.call(), scope, action, outcome, reason, document, version, now());
    }

    /** 从注入的时钟读取 UTC 时间，使资料授权的到期判定与测试时钟一致。 */
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
}
