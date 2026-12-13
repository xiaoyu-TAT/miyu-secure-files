package com.miyu.backend.ai.campus;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.miyu.backend.ai.knowledge.KnowledgeAccess;
import com.miyu.backend.ai.knowledge.KnowledgeWorkflow;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.repository.CampusKnowledgeRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 校园资料的事务服务。管理入口负责授权和版本切换，问答入口负责检索前与发布前的会话和版本复核。
 * 业务判定与审计在同一事务内完成，具体 SQL 见 CampusKnowledgeRepository。
 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED)
public class HutbKnowledgeStore {
    public static final String SCOPE = KnowledgeWorkflow.CAMPUS_SCOPE;
    public static final String NAME = "湖南工商大学知识库";
    private final CampusKnowledgeRepository repository;
    private final KnowledgeAccess access;
    private final HutbCorpus corpus;

    HutbKnowledgeStore(CampusKnowledgeRepository repository, KnowledgeAccess access, HutbCorpus corpus) {
        this.repository = repository;
        this.access = access;
        this.corpus = corpus;
    }

    public record Permissions(boolean canRead, boolean manage) {}
    public record CatalogItem(UUID id, UUID versionId, String key, int revision, String status, String title, String topic) {}
    public record Member(UUID id, String name, boolean active) {}
    public record Catalog(List<CatalogItem> documents, List<Member> members) {}
    public record Imported(int added, int changed, int unchanged) {}
    public record Detail(UUID id, UUID versionId, int revision, HutbCorpus.Document document) {}
    record Snapshot(UUID id, UUID versionId, String key, int revision, String status, String digest,
                    HutbCorpus.Document document) {}

    public Permissions permissions(KnowledgeWorkflow.Subject subject) {
        access.lockSession(subject);
        return new Permissions(member(subject), administrator(subject));
    }

    public Catalog catalog(KnowledgeWorkflow.Subject subject) {
        requireAdmin(subject);
        var documents = repository.catalog().stream().map(this::snapshot).map(this::catalogItem).toList();
        // 候选成员限于本机合成员工。不返回企业账号、邮箱和其他个人资料。
        var members = repository.candidates(HutbKnowledgeService.OWNER, HutbKnowledgeService.APPLICANT).stream()
                .map(row -> new Member(row.id(), row.name(), row.active())).toList();
        return new Catalog(documents, members);
    }

    public Imported importCorpus(KnowledgeWorkflow.Subject subject) {
        requireAdmin(subject);
        var imported = synchronize(corpus.read());
        access.hutbAudit(subject, "HUTB_CORPUS_IMPORT", "HUTB_CORPUS_SYNCED", null, null);
        return imported;
    }

    /** 在调用方事务内串行同步已完整校验的清单。网页管理与本机部署共用同一套版本和移出规则。 */
    Imported synchronize(List<HutbCorpus.ImportItem> entries) {
        repository.lockUpdates();
        int added = 0;
        int changed = 0;
        int unchanged = 0;
        // 校验完全部清单才写入。只追加版本，源改动后须重新发布，已移出的源不会恢复。
        for (var entry : entries) {
            var current = repository.findByKey(entry.key()).map(this::snapshot);
            if (current.isEmpty()) {
                UUID document = UUID.randomUUID();
                repository.insertDraft(document, entry.key());
                insertVersion(document, 1, entry);
                added++;
            } else if (!current.get().digest().equals(entry.digest())) {
                var prior = current.get();
                insertVersion(prior.id(), prior.revision() + 1, entry);
                repository.updateRevision(prior.id(), prior.revision() + 1);
                changed++;
            } else {
                unchanged++;
            }
        }
        return new Imported(added, changed, unchanged);
    }

    public CatalogItem changeStatus(KnowledgeWorkflow.Subject subject, UUID document, UUID expectedVersion, boolean publish) {
        requireAdmin(subject);
        repository.lockUpdates();
        var current = document(document).orElseThrow(HutbKnowledgeStore::notFound);
        // 管理员看到的版本被替换时拒绝旧操作，避免误发布未审阅的新版本。
        if (!current.versionId().equals(expectedVersion)) throw new FileWorkflowException(409, "HUTB_VERSION_CHANGED");
        String status = publish ? "PUBLISHED" : "REMOVED";
        if (!status.equals(current.status())) {
            repository.updateStatus(document, status);
            access.hutbAudit(subject, "HUTB_SOURCE_STATUS", publish ? "HUTB_PUBLISHED" : "HUTB_REMOVED", document, expectedVersion);
        }
        return catalogItem(document(document).orElseThrow(HutbKnowledgeStore::notFound));
    }

    public void changeMember(KnowledgeWorkflow.Subject subject, UUID account, boolean enabled) {
        requireAdmin(subject);
        if (!account.equals(HutbKnowledgeService.OWNER) && !account.equals(HutbKnowledgeService.APPLICANT)) throw notFound();
        repository.lockUpdates();
        if (enabled) {
            int inserted = repository.addActiveMember(account);
            if (inserted == 0 && !repository.activeAccount(account)) throw notFound();
        } else {
            repository.removeMember(account);
        }
        access.hutbAudit(subject, "HUTB_MEMBER_STATUS", enabled ? "HUTB_MEMBER_GRANTED" : "HUTB_MEMBER_REVOKED", null, null);
    }

    List<Snapshot> readable(KnowledgeWorkflow.Subject subject) {
        requireRead(subject);
        // 检索拿不到未发布资料的内容、名称和地址，也不会产生一份可跨请求复用的答案。
        return repository.published().stream().map(this::snapshot).toList();
    }

    /** 复用已发布版本的成员读取事务。每条示例问题来自对应版本已核对的校园语料。 */
    public List<KnowledgeWorkflow.Topic> topics(KnowledgeWorkflow.Subject subject) {
        return readable(subject).stream().map(row -> new KnowledgeWorkflow.Topic(row.document().topic(),
                row.document().title(), row.document().questions().getFirst(), row.id(), row.versionId())).toList();
    }

    public Detail detail(KnowledgeWorkflow.Subject subject, UUID document, UUID version) {
        requireRead(subject);
        var current = currentPublished(document, version).orElseThrow(HutbKnowledgeStore::notFound);
        access.lockSession(subject);
        return new Detail(current.id(), current.versionId(), current.revision(), current.document());
    }

    /** 推理前读取同一当前已发布版本，调用方只向模型提供标题和事实。 */
    Optional<HutbCorpus.Document> generationEvidence(KnowledgeWorkflow.Subject subject, HutbKnowledgeService.Match match) {
        requireRead(subject);
        var selected = match.snapshot();
        return currentPublished(selected.id(), selected.versionId()).map(Snapshot::document);
    }

    /** 外部请求前重新检查会话、成员及本地命中的版本，释放锁后才等待联网结果。 */
    boolean canSearchWeb(KnowledgeWorkflow.Subject subject, HutbKnowledgeService.Match match) {
        requireRead(subject);
        if (match == null) return true;
        var selected = match.snapshot();
        return currentPublished(selected.id(), selected.versionId()).isPresent();
    }

    /** 已取得的公开网页和摘要发布前仍复核当前成员与所选本地版本，审计只保留结果码。 */
    KnowledgeWorkflow.WebAnswer publishWeb(KnowledgeWorkflow.Subject subject, HutbKnowledgeService.Match match,
                                           KnowledgeWorkflow.WebAnswer web) {
        boolean current = canSearchWeb(subject, match);
        if (!current || web == null) web = new KnowledgeWorkflow.WebAnswer("UNAVAILABLE", "", List.of());
        String reason = switch (web.status()) {
            case "FOUND" -> "HUTB_WEB_FOUND";
            case "ANSWERED" -> "HUTB_WEB_ANSWERED";
            case "SKIPPED" -> "HUTB_WEB_SKIPPED";
            case "NO_OFFICIAL_SOURCE" -> "HUTB_WEB_NO_SOURCE";
            default -> "HUTB_WEB_UNAVAILABLE";
        };
        var source = current && match != null ? match.snapshot() : null;
        access.hutbAudit(subject, "KNOWLEDGE_QUESTION", reason, source == null ? null : source.id(),
                source == null ? null : source.versionId());
        return web;
    }

    KnowledgeWorkflow.Answer answer(KnowledgeWorkflow.Subject subject, HutbKnowledgeService.Match match,
                                    CampusKnowledgeModel.Selection selection, KnowledgeWorkflow.WebAnswer web) {
        requireRead(subject);
        if (match == null) {
            String reason = web == null ? "KNOWLEDGE_NO_EVIDENCE" : switch (web.status()) {
                case "ANSWERED" -> "HUTB_WEB_ANSWERED";
                case "FOUND" -> "HUTB_WEB_FOUND";
                default -> "KNOWLEDGE_NO_EVIDENCE";
            };
            return empty(subject, reason, web);
        }
        var selected = match.snapshot();
        var current = currentPublished(selected.id(), selected.versionId());
        // 此处重新锁定发布状态和版本。换版或撤下发生在搜索期间时，答复与引用一并丢弃。
        access.lockSession(subject);
        if (current.isEmpty()) return empty(subject, "KNOWLEDGE_SOURCE_CHANGED", null);
        var verified = current.orElseThrow();
        var facts = verified.document().facts();
        String generation = selection == null ? "DISABLED" : selection.state();
        if (selection != null && !selection.indices().isEmpty()) {
            // 从复核后的原句选择条目。模型输出和本机回退都使用同一资料版本。
            facts = selection.indices().stream().map(index -> verified.document().facts().get(index - 1)).toList();
        }
        access.hutbAudit(subject, "KNOWLEDGE_QUESTION", "KNOWLEDGE_ANSWERED", verified.id(), verified.versionId());
        var dates = verified.document().sources().stream().map(HutbCorpus.Source::published).distinct().toList();
        var citation = new KnowledgeWorkflow.Citation(verified.id(), verified.versionId(), verified.document().title(),
                dates.size() == 1 ? dates.getFirst() : null);
        return new KnowledgeWorkflow.Answer(subject.call().requestId(), "EXTRACTIVE", "ANSWERED", match.method().name(),
                generation, facts, List.of(citation), web);
    }

    private KnowledgeWorkflow.Answer empty(KnowledgeWorkflow.Subject subject, String reason, KnowledgeWorkflow.WebAnswer web) {
        access.hutbAudit(subject, "KNOWLEDGE_QUESTION", reason, null, null);
        return new KnowledgeWorkflow.Answer(subject.call().requestId(), "EXTRACTIVE", "INSUFFICIENT_EVIDENCE",
                "NONE", "NOT_RUN", List.of(), List.of(), web);
    }

    private Optional<Snapshot> currentPublished(UUID document, UUID version) {
        return repository.currentPublished(document, version).map(this::snapshot);
    }

    private Optional<Snapshot> document(UUID document) {
        return repository.document(document).map(this::snapshot);
    }

    /** 校验和解析在原业务事务内完成。损坏的资料会中止当前操作，避免被当作可信来源。 */
    private Snapshot snapshot(CampusKnowledgeRepository.Version row) {
        return new Snapshot(row.id(), row.versionId(), row.key(), row.revision(), row.status(), row.digest(),
                corpus.snapshot(row.snapshot()));
    }

    private CatalogItem catalogItem(Snapshot snapshot) {
        return new CatalogItem(snapshot.id(), snapshot.versionId(), snapshot.key(), snapshot.revision(), snapshot.status(),
                snapshot.document().title(), snapshot.document().topic());
    }

    private void insertVersion(UUID document, int revision, HutbCorpus.ImportItem source) {
        repository.insertVersion(document, revision, source.digest(), source.snapshot());
    }

    private void requireAdmin(KnowledgeWorkflow.Subject subject) {
        access.lockSession(subject);
        if (!administrator(subject)) throw new FileWorkflowException(403, "FORBIDDEN");
    }

    private void requireRead(KnowledgeWorkflow.Subject subject) {
        access.lockSession(subject);
        if (!member(subject)) throw notFound();
    }

    private boolean administrator(KnowledgeWorkflow.Subject subject) {
        return repository.hasPermission(subject.call().actorId(), "MANAGE_KNOWLEDGE");
    }

    private boolean member(KnowledgeWorkflow.Subject subject) {
        return repository.hasPermission(subject.call().actorId(), "USE_KNOWLEDGE")
                && repository.lockMember(subject.call().actorId());
    }

    private static FileWorkflowException notFound() { return new FileWorkflowException(404, "NOT_FOUND"); }
}
