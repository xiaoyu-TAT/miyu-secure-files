package com.miyu.backend.files;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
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
class KnowledgeAccess {
    private final JdbcClient db;
    private final FileWorkflow files;
    private final Clock clock;
    private final TeamKnowledgeDocuments team;

    KnowledgeAccess(JdbcClient db, FileWorkflow files, ObjectProvider<Clock> clocks, TeamKnowledgeDocuments team) {
        this.db = db;
        this.files = files;
        this.team = team;
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    record Source(UUID fileId, UUID versionId, String approvedLevel) {}
    record Candidate(Source source, String text) {}

    public boolean membership(KnowledgeWorkflow.Subject subject, String scope) {
        lockSession(subject);
        // 团队答案引用普通私有文件，同时需要知识库准入、文件功能和成员身份。
        List<String> permissions = RolePermissions.permissions(db, subject.call().actorId());
        return permissions.contains("USE_KNOWLEDGE") && permissions.contains("MANAGE_FILES")
                && lockMembership(subject.call().actorId(), scope);
    }

    public List<Candidate> readable(KnowledgeWorkflow.Subject subject, String scope) {
        requireScope(subject, scope);
        var enrolled = db.sql("""
                SELECT file_id, version_id, approved_level FROM knowledge_demo_sources
                WHERE scope_id = ? ORDER BY file_id FOR SHARE
                """).param(scope).query((row, index) -> new Source(UUID.fromString(row.getString("file_id")),
                        UUID.fromString(row.getString("version_id")), row.getString("approved_level"))).list();
        var candidates = new ArrayList<Candidate>();
        for (var source : enrolled) {
            // 只有当前可读的登记版本才返回给检索组件。未授权文件的名称、正文与编号留在授权事务内。
            files.knowledgeText(subject.call().actorId(), source.fileId(), source.versionId(), source.approvedLevel(), true)
                    .ifPresent(readable -> candidates.add(new Candidate(source, readable.text())));
        }
        return List.copyOf(candidates);
    }

    /** 一次查询按当前账号、直接 VIEW、有效期、当前版本及密级筛选。目录和检索使用同一集合。 */
    private List<TeamKnowledgeDocuments.Entry> teamEntries(KnowledgeWorkflow.Subject subject, String scope) {
        requireScope(subject, scope);
        String actor = subject.call().actorId().toString();
        return db.sql("""
                SELECT f.id, f.name, v.id AS version_id, s.approved_level, s.topic_name, s.example_question,
                       v.storage_key, v.cipher_nonce, v.sha256, v.size_bytes
                FROM knowledge_demo_sources s
                JOIN file_entries f ON f.id=s.file_id AND f.current_version_id=s.version_id
                                   AND f.security_level=s.approved_level AND f.state='ACTIVE' AND f.kind='FILE'
                JOIN file_versions v ON v.id=s.version_id AND v.file_id=f.id AND v.integrity_status='VERIFIED'
                WHERE s.scope_id=? AND v.cipher_nonce IS NOT NULL
                  AND (f.owner_id=? OR EXISTS (
                      SELECT 1 FROM file_acl a WHERE a.file_id=f.id AND a.subject_id=?
                        AND a.revoked_at IS NULL AND a.expires_at>?
                        AND JSON_CONTAINS(a.permissions, JSON_QUOTE('VIEW'))))
                ORDER BY s.topic_name,f.name,f.id
                """).params(scope, actor, actor, now()).query((row, i) -> {
                    var source = new Source(UUID.fromString(row.getString("id")), UUID.fromString(row.getString("version_id")),
                            row.getString("approved_level"));
                    var object = new PrivateFileStorage.Stored(UUID.fromString(row.getString("storage_key")),
                            row.getBytes("cipher_nonce"), row.getBytes("sha256"), row.getLong("size_bytes"));
                    return new TeamKnowledgeDocuments.Entry(source, row.getString("name"), row.getString("topic_name"),
                            row.getString("example_question"), object);
                }).list();
    }

    public List<KnowledgeWorkflow.Topic> topics(KnowledgeWorkflow.Subject subject, String scope) {
        return teamEntries(subject, scope).stream().map(entry -> new KnowledgeWorkflow.Topic(
                entry.category() == null ? KnowledgeWorkflow.DEMO_NAME : entry.category(), entry.title(),
                entry.example() == null ? "" : entry.example(), entry.source().fileId(), entry.source().versionId())).toList();
    }

    public TeamKnowledgeDocuments.Match teamMatch(KnowledgeWorkflow.Subject subject, String scope, String question) {
        return team.find(question, teamEntries(subject, scope));
    }

    public boolean stillReadable(KnowledgeWorkflow.Subject subject, String scope, Source source) {
        requireScope(subject, scope);
        return verified(subject, scope, source).isPresent();
    }

    public KnowledgeWorkflow.Answer publish(KnowledgeWorkflow.Subject subject, String scope, Source source, List<String> answer,
            KnowledgeRetrieval.Method retrieval, DeepSeekKnowledgeGenerator.Result generated) {
        requireScope(subject, scope);
        Optional<FileWorkflow.FileInfo> current = verified(subject, scope, source);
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

    public KnowledgeWorkflow.Answer insufficient(KnowledgeWorkflow.Subject subject, String scope, String reason) {
        requireScope(subject, scope);
        return noEvidence(subject, scope, reason);
    }

    public void refused(KnowledgeWorkflow.Subject subject, String reason) {
        // 拒绝记录没有客户端提供的范围、候选文件、问题和答案。
        audit(subject, null, "DENIED", reason, null);
    }

    public void unavailable(KnowledgeWorkflow.Subject subject) {
        audit(subject, null, "FAILURE", "KNOWLEDGE_UNAVAILABLE", null);
    }

    private KnowledgeWorkflow.Answer noEvidence(KnowledgeWorkflow.Subject subject, String scope, String reason) {
        audit(subject, scope, "SUCCESS", reason, null);
        // 发布失败时连检索命中和模型运行状态也不暴露，避免通过模式字段反推失权来源。
        return new KnowledgeWorkflow.Answer(subject.call().requestId(), "EXTRACTIVE", "INSUFFICIENT_EVIDENCE",
                "NONE", "NOT_RUN", List.of(), List.of());
    }

    private Optional<FileWorkflow.FileInfo> verified(KnowledgeWorkflow.Subject subject, String scope, Source source) {
        boolean enrolled = db.sql("""
                SELECT file_id FROM knowledge_demo_sources
                WHERE scope_id = ? AND file_id = ? AND version_id = ? AND approved_level = ? FOR SHARE
                """).params(scope, source.fileId().toString(), source.versionId().toString(), source.approvedLevel())
                .query(String.class).optional().isPresent();
        if (!enrolled) return Optional.empty();
        if (KnowledgeWorkflow.TEAM_SCOPE.equals(scope)) {
            return files.verifyTeamSource(subject.call().actorId(), source.fileId(), source.versionId(), source.approvedLevel());
        }
        return files.knowledgeText(subject.call().actorId(), source.fileId(), source.versionId(), source.approvedLevel(), false)
                .map(FileWorkflow.KnowledgeText::file);
    }

    private void requireScope(KnowledgeWorkflow.Subject subject, String scope) {
        if (!membership(subject, scope)) throw new FileWorkflowException(404, "NOT_FOUND");
    }

    public void lockSession(KnowledgeWorkflow.Subject subject) {
        String actor = subject.call().actorId().toString();
        // 先账号后会话，与密码修改的锁顺序一致。登出和账号状态变化在每个阶段重新判断。
        boolean active = db.sql("""
                SELECT id FROM accounts WHERE id = ? AND status = 'ACTIVE' AND NOT must_change_password FOR SHARE
                """).param(actor).query(String.class).optional().isPresent();
        if (!active) throw new FileWorkflowException(401, "UNAUTHENTICATED");
        db.sql("""
                SELECT id FROM account_sessions
                WHERE id = ? AND account_id = ? AND revoked_at IS NULL AND expires_at > ? FOR SHARE
                """).params(subject.sessionId().toString(), actor, now()).query(String.class).optional()
                .orElseThrow(() -> new FileWorkflowException(401, "UNAUTHENTICATED"));
    }

    private boolean lockMembership(UUID actor, String scope) {
        return db.sql("""
                SELECT account_id FROM knowledge_demo_members WHERE scope_id = ? AND account_id = ? FOR SHARE
                """).params(scope, actor.toString()).query(String.class).optional().isPresent();
    }

    private void audit(KnowledgeWorkflow.Subject subject, String scope, String outcome, String reason, Source source) {
        audit(subject, scope, "KNOWLEDGE_QUESTION", outcome, reason,
                source == null ? null : source.fileId(), source == null ? null : source.versionId());
    }

    /** 校园资料只记录库范围、操作和获准的版本编号，不保存问题、来源 URL 或摘取正文。 */
    public void hutbAudit(KnowledgeWorkflow.Subject subject, String action, String reason, UUID document, UUID version) {
        audit(subject, HutbKnowledgeStore.SCOPE, action, "SUCCESS", reason, document, version);
    }

    private void audit(KnowledgeWorkflow.Subject subject, String scope, String action, String outcome, String reason,
                       UUID document, UUID version) {
        var call = subject.call();
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, reason_code, source_ip,
                    permissions, occurred_at, knowledge_scope, knowledge_sources)
                VALUES (?, ?, 'KNOWLEDGE', ?, ?, ?, ?, ?, JSON_ARRAY(), ?, ?,
                    CASE WHEN ? IS NULL THEN JSON_ARRAY() ELSE JSON_ARRAY(JSON_OBJECT('fileId', ?, 'versionId', ?)) END)
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), action, outcome, call.actorId().toString(),
                        reason, call.sourceIp(), now(), scope, document == null ? null : document.toString(),
                        document == null ? null : document.toString(), version == null ? null : version.toString()).update();
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
}
