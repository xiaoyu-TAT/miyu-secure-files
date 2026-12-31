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

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();
    private final JdbcClient db;
    private final DownloadMonitor downloads;

    public AuditEventRepository(JdbcClient db, DownloadMonitor downloads) {
        this.db = db;
        this.downloads = downloads;
    }

    /** 记录生成结果或拒绝。只写维度名称和实际条数，绝不保存搜索条件的值及导出内容。 */
    public void appendExport(RequestContext call, Integer count, java.util.List<String> filters, String reason,
                             LocalDateTime now) {
        db.sql("""
                INSERT INTO audit_events (id,request_id,category,action,outcome,risk,actor_id,reason_code,
                    source_ip,permissions,occurred_at,export_rows,export_filters)
                VALUES (?,?,'ADMIN','AUDIT_EXPORT',?,'MEDIUM',?,?,?,JSON_ARRAY(),?,?,?)
                """).params(UUID.randomUUID().toString(), call.requestId().toString(),
                        reason == null ? "SUCCESS" : "DENIED", call.actorId().toString(), reason, call.sourceIp(),
                        now, count, JSON.writeValueAsString(filters)).update();
    }

    /** 从该上传者尚未使用的分级建议审计中取出的信息。 */
    public record PriorSuggestion(
            String status,           // 调用建议服务时的可用状态
            String fixture,          // 本机模型使用的内置样本编号，固定演示场景为空
            LocalDateTime expiresAt  // 样本建议的引用截止时间，固定演示场景可为空
    ) {}

    /** 按上传者和请求追踪号查找可关联的建议，已关联成功上传的建议不得再次使用。 */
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

    /**
     * 追加文件或权限事件。call 标识操作者和请求来源，subject 表示受影响账号，request 指业务申请单。
     * 优先记录实际 ACL 的权限，无授权时回读原申请的动作。即使没有关联记录，也要保留这条审计事件。
     */
    public void append(RequestContext call, String action, String outcome, UUID file, UUID subject, UUID request,
                       UUID grant, String reason, ClassificationAudit classification, LocalDateTime occurredAt) {
        append(call, action, outcome, file, subject, request, grant, reason, classification, occurredAt, null, null, null);
    }

    /** 成功交付另附实际查看依据，与下载授权同时写入单条事件。不得根据现在的 ACL 倒推历史。 */
    public void append(RequestContext call, String action, String outcome, UUID file, UUID subject, UUID request,
                       UUID grant, String reason, ClassificationAudit classification, LocalDateTime occurredAt,
                       UUID version, Integer page, com.miyu.backend.pojo.entity.Grant view) {
        // 审计只记录结构化业务关联。文件正文、自由文本和凭证永远不作为参数传入。
        String category = action.startsWith("FILE_") || action.startsWith("CLASSIFICATION_") ? "FILE" : "PERMISSION";
        var sample = DownloadMonitor.tracks(action,outcome) ? downloads.observe(call,file,version) : null;
        // 以传入的编号构造一行，再左联授权和申请。这样没有申请单的上传或访问拒绝也能写入审计。
        db.sql("""
                INSERT INTO audit_events (id, request_id, category, action, outcome, actor_id, target_id, subject_id,
                    access_request_id, acl_id, reason_code, source_ip, permissions, expires_at, occurred_at,
                    classification_status, confirmed_security_level, classification_request_id, classification_fixture,
                    version_id, preview_page, view_acl_id, view_request_id, download_level)
                SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, COALESCE(a.permissions,
                    CASE WHEN r.id IS NULL THEN JSON_ARRAY() WHEN r.requested_view AND r.requested_download THEN JSON_ARRAY('VIEW', 'DOWNLOAD')
                        WHEN r.requested_download THEN JSON_ARRAY('DOWNLOAD') ELSE JSON_ARRAY('VIEW') END),
                    COALESCE(?, a.expires_at), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                FROM (SELECT ? AS acl_id, ? AS access_request_id) related
                LEFT JOIN file_acl a ON a.id = related.acl_id
                LEFT JOIN access_requests r ON r.id = related.access_request_id
                """).params(UUID.randomUUID().toString(), call.requestId().toString(), category, action, outcome,
                        text(call.actorId()), text(file), text(subject), text(request), text(grant), reason,
                        call.sourceIp(), classification == null ? null : classification.expiresAt(),
                        sample == null ? occurredAt : sample.at(), classification == null ? null : classification.status(),
                        classification == null ? null : classification.confirmedLevel(),
                        classification == null ? null : text(classification.suggestionRequest()),
                        classification == null || classification.fixture() == null ? null : classification.fixture().name(),
                        text(version), page, view == null ? null : text(view.id()), view == null ? null : text(view.request()),
                        sample == null ? null : sample.level(), text(grant), text(request)).update();
    }
}
