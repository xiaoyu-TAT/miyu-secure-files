package com.miyu.backend.files;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 校园资料快照和阅读成员隔离于文件系统。每个入口在同一事务内复核会话和当前权限。 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED)
public class HutbKnowledgeStore {
    public static final String SCOPE = "hutb-public";
    public static final String NAME = "湖南工商大学知识库";
    private static final String CURRENT = """
            SELECT d.id AS document_id, d.source_key, d.status, v.id AS version_id, v.revision, v.digest, v.snapshot
            FROM hutb_kb_documents d JOIN hutb_kb_versions v ON v.document_id = d.id AND v.revision = d.current_revision
            """;
    private final JdbcClient db;
    private final KnowledgeAccess access;
    private final HutbCorpus corpus;

    HutbKnowledgeStore(JdbcClient db, KnowledgeAccess access, HutbCorpus corpus) {
        this.db = db;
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
        var documents = db.sql(CURRENT + " ORDER BY d.source_key").query(this::snapshot).list().stream()
                .map(this::catalogItem).toList();
        // 候选成员限于本机合成员工。不返回企业账号、邮箱和其他个人资料。
        var members = db.sql("""
                SELECT a.id, a.display_name, m.account_id IS NOT NULL AS enrolled FROM accounts a
                LEFT JOIN hutb_kb_members m ON m.account_id = a.id
                WHERE a.id IN (?, ?) AND a.status = 'ACTIVE' ORDER BY a.id
                """).params(HutbKnowledgeService.OWNER.toString(), HutbKnowledgeService.APPLICANT.toString())
                .query((row, index) -> new Member(id(row, "id"), row.getString("display_name"), row.getBoolean("enrolled"))).list();
        return new Catalog(documents, members);
    }

    public Imported importCorpus(KnowledgeWorkflow.Subject subject) {
        requireAdmin(subject);
        lockUpdates();
        int added = 0;
        int changed = 0;
        int unchanged = 0;
        // 校验完全部清单才写入。只追加版本，源改动后须重新发布，已移出的源不会恢复。
        for (var entry : corpus.read()) {
            var current = db.sql(CURRENT + " WHERE d.source_key = ?").param(entry.key()).query(this::snapshot).optional();
            if (current.isEmpty()) {
                UUID document = UUID.randomUUID();
                db.sql("INSERT INTO hutb_kb_documents (id, source_key, current_revision, status) VALUES (?, ?, 1, 'DRAFT')")
                        .params(document.toString(), entry.key()).update();
                insertVersion(document, 1, entry);
                added++;
            } else if (!current.get().digest().equals(entry.digest())) {
                var prior = current.get();
                insertVersion(prior.id(), prior.revision() + 1, entry);
                db.sql("""
                        UPDATE hutb_kb_documents SET current_revision = ?, status = IF(status = 'PUBLISHED', 'DRAFT', status)
                        WHERE id = ?
                        """).params(prior.revision() + 1, prior.id().toString()).update();
                changed++;
            } else {
                unchanged++;
            }
        }
        access.hutbAudit(subject, "HUTB_CORPUS_IMPORT", "HUTB_CORPUS_SYNCED", null, null);
        return new Imported(added, changed, unchanged);
    }

    public CatalogItem changeStatus(KnowledgeWorkflow.Subject subject, UUID document, UUID expectedVersion, boolean publish) {
        requireAdmin(subject);
        lockUpdates();
        var current = document(document).orElseThrow(HutbKnowledgeStore::notFound);
        // 管理员看到的版本被替换时拒绝旧操作，避免误发布未审阅的新版本。
        if (!current.versionId().equals(expectedVersion)) throw new FileWorkflowException(409, "HUTB_VERSION_CHANGED");
        String status = publish ? "PUBLISHED" : "REMOVED";
        if (!status.equals(current.status())) {
            db.sql("UPDATE hutb_kb_documents SET status = ? WHERE id = ?").params(status, document.toString()).update();
            access.hutbAudit(subject, "HUTB_SOURCE_STATUS", publish ? "HUTB_PUBLISHED" : "HUTB_REMOVED", document, expectedVersion);
        }
        return catalogItem(document(document).orElseThrow(HutbKnowledgeStore::notFound));
    }

    public void changeMember(KnowledgeWorkflow.Subject subject, UUID account, boolean enabled) {
        requireAdmin(subject);
        if (!account.equals(HutbKnowledgeService.OWNER) && !account.equals(HutbKnowledgeService.APPLICANT)) throw notFound();
        lockUpdates();
        if (enabled) {
            int inserted = db.sql("""
                    INSERT IGNORE INTO hutb_kb_members (account_id)
                    SELECT id FROM accounts WHERE id = ? AND status = 'ACTIVE'
                    """).param(account.toString()).update();
            if (inserted == 0 && db.sql("SELECT id FROM accounts WHERE id = ? AND status = 'ACTIVE'")
                    .param(account.toString()).query(String.class).optional().isEmpty()) throw notFound();
        } else {
            db.sql("DELETE FROM hutb_kb_members WHERE account_id = ?").param(account.toString()).update();
        }
        access.hutbAudit(subject, "HUTB_MEMBER_STATUS", enabled ? "HUTB_MEMBER_GRANTED" : "HUTB_MEMBER_REVOKED", null, null);
    }

    List<Snapshot> readable(KnowledgeWorkflow.Subject subject) {
        requireRead(subject);
        // 检索拿不到未发布资料的内容、名称和地址，也不会产生一份可跨请求复用的答案。
        return db.sql(CURRENT + " WHERE d.status = 'PUBLISHED' ORDER BY d.source_key FOR SHARE").query(this::snapshot).list();
    }

    public Detail detail(KnowledgeWorkflow.Subject subject, UUID document, UUID version) {
        requireRead(subject);
        var current = currentPublished(document, version).orElseThrow(HutbKnowledgeStore::notFound);
        access.lockSession(subject);
        return new Detail(current.id(), current.versionId(), current.revision(), current.document());
    }

    KnowledgeWorkflow.Answer answer(KnowledgeWorkflow.Subject subject, HutbKnowledgeService.Match match) {
        requireRead(subject);
        if (match == null) return empty(subject, "KNOWLEDGE_NO_EVIDENCE");
        var selected = match.snapshot();
        var current = currentPublished(selected.id(), selected.versionId());
        // 此处重新锁定发布状态和版本。换版或撤下发生在搜索期间时，答复与引用一并丢弃。
        access.lockSession(subject);
        if (current.isEmpty()) return empty(subject, "KNOWLEDGE_SOURCE_CHANGED");
        var verified = current.orElseThrow();
        access.hutbAudit(subject, "KNOWLEDGE_QUESTION", "KNOWLEDGE_ANSWERED", verified.id(), verified.versionId());
        return new KnowledgeWorkflow.Answer(subject.call().requestId(), "EXTRACTIVE", "ANSWERED", match.method().name(),
                "DISABLED", verified.document().facts(),
                List.of(new KnowledgeWorkflow.Citation(verified.id(), verified.versionId(), verified.document().title())));
    }

    private KnowledgeWorkflow.Answer empty(KnowledgeWorkflow.Subject subject, String reason) {
        access.hutbAudit(subject, "KNOWLEDGE_QUESTION", reason, null, null);
        return new KnowledgeWorkflow.Answer(subject.call().requestId(), "EXTRACTIVE", "INSUFFICIENT_EVIDENCE",
                "NONE", "NOT_RUN", List.of(), List.of());
    }

    private Optional<Snapshot> currentPublished(UUID document, UUID version) {
        return db.sql(CURRENT + " WHERE d.id = ? AND d.status = 'PUBLISHED' AND v.id = ? FOR SHARE")
                .params(document.toString(), version.toString()).query(this::snapshot).optional();
    }

    private Optional<Snapshot> document(UUID document) {
        return db.sql(CURRENT + " WHERE d.id = ?")
                .param(document.toString()).query(this::snapshot).optional();
    }

    private Snapshot snapshot(ResultSet row, int index) throws SQLException {
        return new Snapshot(id(row, "document_id"), id(row, "version_id"), row.getString("source_key"),
                row.getInt("revision"), row.getString("status"), row.getString("digest"), corpus.snapshot(row.getString("snapshot")));
    }

    private CatalogItem catalogItem(Snapshot snapshot) {
        return new CatalogItem(snapshot.id(), snapshot.versionId(), snapshot.key(), snapshot.revision(), snapshot.status(),
                snapshot.document().title(), snapshot.document().topic());
    }

    private void insertVersion(UUID document, int revision, HutbCorpus.ImportItem source) {
        db.sql("INSERT INTO hutb_kb_versions (id, document_id, revision, digest, snapshot) VALUES (?, ?, ?, ?, ?)")
                .params(UUID.randomUUID().toString(), document.toString(), revision, source.digest(), source.snapshot()).update();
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
        return db.sql("SELECT role_id FROM account_roles WHERE account_id = ? AND role_id = 'ADMIN' FOR SHARE")
                .param(subject.call().actorId().toString()).query(String.class).optional().isPresent();
    }

    private boolean member(KnowledgeWorkflow.Subject subject) {
        return db.sql("SELECT account_id FROM hutb_kb_members WHERE account_id = ? FOR SHARE")
                .param(subject.call().actorId().toString()).query(String.class).optional().isPresent();
    }

    private void lockUpdates() { db.sql("SELECT id FROM hutb_kb_control WHERE id = 1 FOR UPDATE").query(Integer.class).single(); }
    private static UUID id(ResultSet row, String field) throws SQLException { return UUID.fromString(row.getString(field)); }
    private static FileWorkflowException notFound() { return new FileWorkflowException(404, "NOT_FOUND"); }
}
