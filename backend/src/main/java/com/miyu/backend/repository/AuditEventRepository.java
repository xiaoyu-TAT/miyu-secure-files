package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.ClassificationAudit;
import com.miyu.backend.pojo.dto.RequestContext;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.text;

/** 文件和权限审计只追加结构化业务字段。分级建议在持有所有者行锁时核对，避免重复关联。 */
@Repository
@Profile("mysql")
public class AuditEventRepository {

    private final JdbcClient db;

    public AuditEventRepository(JdbcClient db) {
        this.db = db;
    }

    public record PriorSuggestion(String status, String fixture, LocalDateTime expiresAt) {}

    public Optional<PriorSuggestion> priorSuggestion(UUID owner, UUID suggestionRequest) {
        return db.sql("""
                SELECT suggestion.classification_status, suggestion.classification_fixture, suggestion.expires_at
                FROM audit_events suggestion
                WHERE suggestion.actor_id = ? AND suggestion.request_id = ?
                  AND suggestion.action = 'CLASSIFICATION_SUGGESTION'
                  AND suggestion.classification_status IN ('AVAILABLE', 'UNAVAILABLE')
                  AND NOT EXISTS (SELECT 1 FROM audit_events accepted
                      WHERE accepted.classification_request_id = suggestion.request_id)
                """).params(owner.toString(), suggestionRequest.toString()).query((row, index) ->
                        new PriorSuggestion(row.getString("classification_status"), row.getString("classification_fixture"),
                                row.getObject("expires_at", LocalDateTime.class))).optional();
    }

    public void append(RequestContext call, String action, String outcome, UUID file, UUID subject, UUID request,
                       UUID grant, String reason, ClassificationAudit classification, LocalDateTime occurredAt) {
        // 审计只记录结构化业务关联。文件正文、自由文本和凭证永远不作为参数传入。
        String category = action.startsWith("FILE_") || action.startsWith("CLASSIFICATION_") ? "FILE" : "PERMISSION";
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, target_id, subject_id,
                    access_request_id, acl_id, reason_code, source_ip, permissions, expires_at, occurred_at,
                    classification_status, confirmed_security_level, classification_request_id, classification_fixture)
                SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, COALESCE(a.permissions,
                    CASE WHEN r.id IS NULL THEN JSON_ARRAY() WHEN r.requested_view AND r.requested_download THEN JSON_ARRAY('VIEW', 'DOWNLOAD')
                        WHEN r.requested_download THEN JSON_ARRAY('DOWNLOAD') ELSE JSON_ARRAY('VIEW') END),
                    COALESCE(?, a.expires_at), ?, ?, ?, ?, ?
                FROM (SELECT ? AS acl_id, ? AS access_request_id) related
                LEFT JOIN file_acl a ON a.id = related.acl_id
                LEFT JOIN access_requests r ON r.id = related.access_request_id
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), category, action, outcome,
                        call.actorId().toString(), text(file), text(subject), text(request), text(grant), reason,
                        call.sourceIp(), classification == null ? null : classification.expiresAt(),
                        occurredAt, classification == null ? null : classification.status(),
                        classification == null ? null : classification.confirmedLevel(),
                        classification == null ? null : text(classification.suggestionRequest()),
                        classification == null || classification.fixture() == null ? null : classification.fixture().name(),
                        text(grant), text(request)).update();
    }
}
